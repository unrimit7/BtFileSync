package com.btfilesync.app.transport

import android.os.Build
import com.btfilesync.app.protocol.BtFsConstants
import com.btfilesync.app.protocol.BtFsFrame
import com.btfilesync.app.protocol.BtFsMessageType
import com.btfilesync.app.protocol.writeFrame
import com.btfilesync.app.security.RootEntry
import com.btfilesync.app.security.SandboxPathResolver
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.*
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

data class FileEntryDto(val name: String, val path: String, val isDir: Boolean, val size: Long, val modifiedUtc: String)

data class RemoteHandshakeInfo(val deviceName: String, val os: String, val appVersion: String, val roots: List<RootEntry>)

data class TransferProgress(
    val transferId: String,
    val fileName: String,
    val isUpload: Boolean,
    val bytesTransferred: Long,
    val totalBytes: Long,
    val bytesPerSecond: Double
)

class BtFsSession(
    private val input: InputStream,
    private val output: OutputStream,
    private val localSandbox: SandboxPathResolver,
    private val localDeviceName: String
) : Closeable {

    var onProgress: ((TransferProgress) -> Unit)? = null
    var onDisconnected: ((String) -> Unit)? = null
    var onRemoteDirectoryChanged: (() -> Unit)? = null
    var onWifiOffer: (suspend (ssid: String, passphrase: String, token: String) -> Pair<String, Int>)? = null
    var remoteInfo: RemoteHandshakeInfo? = null
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeMutex = Mutex()
    private val nextReqId = AtomicLong(1)
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<BtFsFrame>>()
    private val incoming = ConcurrentHashMap<String, IncomingTransfer>()
    private val getCompletions = ConcurrentHashMap<String, CompletableDeferred<JSONObject>>()

    private class IncomingTransfer(
        val transferId: String,
        val finalFile: File,
        val tempFile: File,
        val stream: FileOutputStream,
        @Volatile var totalBytes: Long,
        var receivedBytes: Long = 0L,
        val startedMs: Long = System.currentTimeMillis()
    )

    init {
        scope.launch { readLoop() }
    }

    suspend fun handshake(): RemoteHandshakeInfo {
        val header = JSONObject().apply {
            put("deviceName", localDeviceName)
            put("os", "android")
            put("appVersion", BtFsConstants.APP_VERSION)
            put("protocolVersion", BtFsConstants.PROTOCOL_VERSION)
            put("maxChunkSize", BtFsConstants.RECOMMENDED_CHUNK_SIZE)
        }
        val resp = sendRequest(BtFsMessageType.HELLO, header)
        val obj = resp.header()
        val rootsJson = obj.optJSONArray("roots") ?: JSONArray()
        val roots = (0 until rootsJson.length()).map { i ->
            val r = rootsJson.getJSONObject(i)
            RootEntry(r.optString("id"), r.optString("name"), r.optString("path"))
        }
        val info = RemoteHandshakeInfo(
            obj.optString("deviceName", "Remote"),
            obj.optString("os", "unknown"),
            obj.optString("appVersion", "1.0.0"),
            roots
        )
        remoteInfo = info
        return info
    }

    suspend fun listRemote(path: String): Pair<String, List<FileEntryDto>> {
        val resp = sendRequest(BtFsMessageType.LIST_REQ, JSONObject().put("path", path))
        val obj = resp.header()
        if (!obj.optBoolean("ok", true)) {
            throw IOException(obj.optString("error", "List failed"))
        }
        val arr = obj.optJSONArray("entries") ?: JSONArray()
        val list = (0 until arr.length()).map { i ->
            val e = arr.getJSONObject(i)
            FileEntryDto(
                e.getString("name"),
                e.getString("path"),
                e.getBoolean("isDir"),
                e.optLong("size", 0L),
                e.optString("modifiedUtc", "")
            )
        }
        return obj.optString("path", path) to list
    }

    suspend fun mkdirRemote(path: String) {
        val resp = sendRequest(BtFsMessageType.MKDIR_REQ, JSONObject().put("path", path))
        val obj = resp.header()
        if (!obj.optBoolean("ok", false)) throw IOException(obj.optString("error", "mkdir failed"))
    }

    suspend fun deleteRemote(path: String) {
        val resp = sendRequest(BtFsMessageType.DELETE_REQ, JSONObject().put("path", path))
        val obj = resp.header()
        if (!obj.optBoolean("ok", false)) throw IOException(obj.optString("error", "delete failed"))
    }

    suspend fun renameRemote(path: String, newName: String) {
        val resp = sendRequest(BtFsMessageType.RENAME_REQ, JSONObject().put("path", path).put("newName", newName))
        val obj = resp.header()
        if (!obj.optBoolean("ok", false)) throw IOException(obj.optString("error", "rename failed"))
    }

    suspend fun uploadFile(localFile: File, remoteDestPath: String, overwrite: String = "rename", deleteOnSuccess: Boolean = false) {
        val safe = localSandbox.resolveAllowedPath(localFile.absolutePath)
        val sha = sha256Hex(safe)
        val transferId = UUID.randomUUID().toString().replace("-", "")

        val ackResp = sendRequest(
            BtFsMessageType.PUT_INIT,
            JSONObject()
                .put("transferId", transferId)
                .put("destPath", remoteDestPath)
                .put("fileSize", safe.length())
                .put("sha256", sha)
                .put("overwrite", overwrite)
        )
        val ack = ackResp.header()
        if (!ack.optBoolean("accepted", false)) {
            throw IOException(ack.optString("error", "Remote rejected upload"))
        }

        val chunkSize = BtFsConstants.RECOMMENDED_CHUNK_SIZE
        val buf = ByteArray(chunkSize)
        var offset = 0L
        val started = System.currentTimeMillis()

        try {
            FileInputStream(safe).use { fis ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = fis.read(buf)
                    if (n <= 0) break
                    val payload = if (n == buf.size) buf.copyOf() else buf.copyOf(n)
                    sendOneWay(
                        BtFsMessageType.DATA_CHUNK,
                        JSONObject().put("transferId", transferId).put("offset", offset),
                        payload
                    )
                    offset += n
                    val elapsedSec = ((System.currentTimeMillis() - started).coerceAtLeast(1L)) / 1000.0
                    onProgress?.invoke(TransferProgress(transferId, safe.name, true, offset, safe.length(), offset / elapsedSec))
                }
            }
        } catch (t: Throwable) {
            runCatching { sendOneWay(BtFsMessageType.CANCEL, JSONObject().put("transferId", transferId).put("reason", t.message ?: "cancelled")) }
            throw t
        }

        val verifyResp = sendRequest(BtFsMessageType.PUT_FINISH, JSONObject().put("transferId", transferId).put("sha256", sha))
        val verify = verifyResp.header()
        if (!verify.optBoolean("ok", false)) {
            throw IOException(verify.optString("error", "SHA-256 verification failed"))
        }
        if (deleteOnSuccess) {
            safe.delete()
        }
    }

    suspend fun downloadFile(
        remotePath: String,
        localDestFile: File,
        overwrite: String = "rename",
        deleteRemoteOnSuccess: Boolean = false,
        allowArbitraryLocalDest: Boolean = false
    ): File {
        val safeDest = if (allowArbitraryLocalDest) localDestFile else localSandbox.resolveAllowedPath(localDestFile.absolutePath)
        val transferId = UUID.randomUUID().toString().replace("-", "")

        val finalFile = SandboxPathResolver.resolveConflictFile(safeDest, overwrite)
        finalFile.parentFile?.mkdirs()
        val tempFile = File(finalFile.absolutePath + ".btpart")
        val inc = IncomingTransfer(transferId, finalFile, tempFile, FileOutputStream(tempFile), 0L)
        incoming[transferId] = inc

        val waiter = CompletableDeferred<JSONObject>()
        getCompletions[transferId] = waiter

        try {
            // Chunks can arrive right behind GET_META, so the transfer is registered before asking for it.
            val metaResp = sendRequest(BtFsMessageType.GET_REQ, JSONObject().put("transferId", transferId).put("remotePath", remotePath))
            val meta = metaResp.header()
            if (!meta.optBoolean("ok", false)) {
                throw IOException(meta.optString("error", "Remote get failed"))
            }
            inc.totalBytes = meta.optLong("fileSize", 0L)
            val verify = waiter.await()
            if (!verify.optBoolean("ok", false)) {
                throw IOException(verify.optString("error", "Download hash verification failed"))
            }
            if (deleteRemoteOnSuccess) {
                deleteRemote(remotePath)
            }
            return finalFile
        } catch (t: Throwable) {
            getCompletions.remove(transferId)
            incoming.remove(transferId)?.let {
                runCatching { it.stream.close() }
                tempFile.delete()
            }
            runCatching { sendOneWay(BtFsMessageType.CANCEL, JSONObject().put("transferId", transferId).put("reason", "cancelled")) }
            throw t
        }
    }

    private suspend fun sendRequest(type: BtFsMessageType, header: JSONObject): BtFsFrame {
        val reqId = nextReqId.getAndIncrement()
        val deferred = CompletableDeferred<BtFsFrame>()
        pending[reqId] = deferred
        try {
            writeFrameSafe(BtFsFrame(type, reqId, header.toString()))
            return deferred.await()
        } catch (t: Throwable) {
            pending.remove(reqId)
            throw t
        }
    }

    private suspend fun sendOneWay(type: BtFsMessageType, header: JSONObject, payload: ByteArray = ByteArray(0)) {
        val reqId = nextReqId.getAndIncrement()
        writeFrameSafe(BtFsFrame(type, reqId, header.toString(), payload))
    }

    private suspend fun sendReply(reqId: Long, type: BtFsMessageType, header: JSONObject, flags: Byte = 0) {
        writeFrameSafe(BtFsFrame(type, reqId, header.toString(), ByteArray(0), flags))
    }

    private suspend fun writeFrameSafe(frame: BtFsFrame) = writeMutex.withLock {
        output.writeFrame(frame)
    }

    private suspend fun readLoop() {
        var reason = "Connection closed"
        try {
            while (scope.isActive) {
                val frame = BtFsFrame.read(input) ?: break
                if (isResponseType(frame.type)) {
                    pending.remove(frame.reqId)?.complete(frame)
                    continue
                }
                handleIncomingRequest(frame)
            }
        } catch (t: Throwable) {
            reason = t.message ?: "Disconnected"
        } finally {
            cleanupAll(reason)
            onDisconnected?.invoke(reason)
        }
    }

    private fun isResponseType(type: BtFsMessageType): Boolean = when (type) {
        BtFsMessageType.HELLO_ACK,
        BtFsMessageType.LIST_RES,
        BtFsMessageType.OP_RES,
        BtFsMessageType.PUT_ACK,
        BtFsMessageType.VERIFY_RES,
        BtFsMessageType.GET_META,
        BtFsMessageType.PONG,
        BtFsMessageType.WIFI_READY -> true
        else -> false
    }

    private suspend fun handleIncomingRequest(frame: BtFsFrame) {
        when (frame.type) {
            BtFsMessageType.HELLO -> {
                val rootsJson = JSONArray()
                localSandbox.roots.forEach { r ->
                    rootsJson.put(JSONObject().put("id", r.id).put("name", r.name).put("path", r.path))
                }
                val ack = JSONObject()
                    .put("deviceName", localDeviceName)
                    .put("os", "android")
                    .put("appVersion", BtFsConstants.APP_VERSION)
                    .put("protocolVersion", BtFsConstants.PROTOCOL_VERSION)
                    .put("roots", rootsJson)
                    .put("wifiDirect", Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                sendReply(frame.reqId, BtFsMessageType.HELLO_ACK, ack)
            }
            BtFsMessageType.PING -> sendReply(frame.reqId, BtFsMessageType.PONG, frame.header())
            BtFsMessageType.LIST_REQ -> handleListReq(frame)
            BtFsMessageType.MKDIR_REQ -> handleMkdirReq(frame)
            BtFsMessageType.DELETE_REQ -> handleDeleteReq(frame)
            BtFsMessageType.RENAME_REQ -> handleRenameReq(frame)
            BtFsMessageType.PUT_INIT -> handlePutInit(frame)
            BtFsMessageType.DATA_CHUNK -> handleDataChunk(frame)
            BtFsMessageType.PUT_FINISH -> handlePutFinish(frame)
            BtFsMessageType.GET_REQ -> handleGetReq(frame)
            BtFsMessageType.CANCEL -> handleCancel(frame)
            BtFsMessageType.WIFI_OFFER -> scope.launch { handleWifiOffer(frame) }
            else -> Unit
        }
    }

    private suspend fun handleListReq(frame: BtFsFrame) {
        val reqPath = frame.header().optString("path", "")
        try {
            val targetPath = reqPath.ifBlank { localSandbox.roots.first().path }
            val dir = localSandbox.resolveAllowedPath(targetPath)
            if (!dir.exists() || !dir.isDirectory) {
                sendReply(frame.reqId, BtFsMessageType.LIST_RES, JSONObject().put("path", targetPath).put("ok", false).put("error", "Directory not found").put("entries", JSONArray()), 1)
                return
            }
            val arr = JSONArray()
            val files = dir.listFiles()?.sortedWith(compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase() }) ?: emptyList()
            for (f in files) {
                arr.put(
                    JSONObject()
                        .put("name", f.name)
                        .put("path", f.canonicalPath)
                        .put("isDir", f.isDirectory)
                        .put("size", if (f.isDirectory) 0L else f.length())
                        .put("modifiedUtc", Instant.ofEpochMilli(f.lastModified()).toString())
                )
            }
            sendReply(frame.reqId, BtFsMessageType.LIST_RES, JSONObject().put("path", dir.canonicalPath).put("ok", true).put("entries", arr))
        } catch (t: Throwable) {
            sendReply(frame.reqId, BtFsMessageType.LIST_RES, JSONObject().put("path", reqPath).put("ok", false).put("error", t.message ?: "error").put("entries", JSONArray()), 1)
        }
    }

    private suspend fun handleMkdirReq(frame: BtFsFrame) {
        try {
            val dir = localSandbox.resolveAllowedPath(frame.header().getString("path"))
            val ok = dir.exists() || dir.mkdirs()
            if (ok) onRemoteDirectoryChanged?.invoke()
            sendReply(frame.reqId, BtFsMessageType.OP_RES, JSONObject().put("ok", ok))
        } catch (t: Throwable) {
            sendReply(frame.reqId, BtFsMessageType.OP_RES, JSONObject().put("ok", false).put("error", t.message), 1)
        }
    }

    private suspend fun handleDeleteReq(frame: BtFsFrame) {
        try {
            val target = localSandbox.resolveAllowedPath(frame.header().getString("path"))
            if (localSandbox.roots.any { it.path == target.canonicalPath }) {
                throw SecurityException("Cannot delete shared root")
            }
            val ok = target.deleteRecursively()
            if (ok) onRemoteDirectoryChanged?.invoke()
            sendReply(frame.reqId, BtFsMessageType.OP_RES, JSONObject().put("ok", ok))
        } catch (t: Throwable) {
            sendReply(frame.reqId, BtFsMessageType.OP_RES, JSONObject().put("ok", false).put("error", t.message), 1)
        }
    }

    private suspend fun handleRenameReq(frame: BtFsFrame) {
        try {
            val h = frame.header()
            val target = localSandbox.resolveAllowedPath(h.getString("path"))
            val clean = SandboxPathResolver.validateSingleName(h.getString("newName"))
            val dest = localSandbox.resolveAllowedPath(File(target.parentFile, clean).absolutePath)
            val ok = if (target.canonicalPath == dest.canonicalPath) {
                true
            } else {
                target.renameTo(dest)
            }
            if (!ok) throw IOException("이름 변경에 실패했습니다 (이미 존재하는 이름일 수 있습니다).")
            onRemoteDirectoryChanged?.invoke()
            sendReply(frame.reqId, BtFsMessageType.OP_RES, JSONObject().put("ok", true))
        } catch (t: Throwable) {
            sendReply(frame.reqId, BtFsMessageType.OP_RES, JSONObject().put("ok", false).put("error", t.message), 1)
        }
    }

    private suspend fun handlePutInit(frame: BtFsFrame) {
        try {
            val h = frame.header()
            val transferId = h.getString("transferId")
            val dest = localSandbox.resolveAllowedPath(h.getString("destPath"))
            val finalFile = SandboxPathResolver.resolveConflictFile(dest, h.optString("overwrite", "rename"))
            finalFile.parentFile?.mkdirs()
            val tempFile = File(finalFile.absolutePath + ".btpart")
            incoming[transferId] = IncomingTransfer(transferId, finalFile, tempFile, FileOutputStream(tempFile), h.optLong("fileSize", 0L))
            sendReply(frame.reqId, BtFsMessageType.PUT_ACK, JSONObject().put("transferId", transferId).put("accepted", true).put("finalPath", finalFile.canonicalPath))
        } catch (t: Throwable) {
            sendReply(frame.reqId, BtFsMessageType.PUT_ACK, JSONObject().put("transferId", "").put("accepted", false).put("finalPath", "").put("error", t.message), 1)
        }
    }

    private fun handleDataChunk(frame: BtFsFrame) {
        val transferId = frame.header().optString("transferId", "")
        val inc = incoming[transferId] ?: return
        inc.stream.write(frame.payload)
        inc.receivedBytes += frame.payload.size
        val elapsedSec = ((System.currentTimeMillis() - inc.startedMs).coerceAtLeast(1L)) / 1000.0
        onProgress?.invoke(TransferProgress(transferId, inc.finalFile.name, false, inc.receivedBytes, inc.totalBytes, inc.receivedBytes / elapsedSec))
    }

    private suspend fun handlePutFinish(frame: BtFsFrame) {
        val h = frame.header()
        val transferId = h.optString("transferId", "")
        val expectedSha = h.optString("sha256", "")
        val inc = incoming.remove(transferId)
        if (inc == null) {
            val err = JSONObject().put("transferId", transferId).put("ok", false).put("actualSha256", "").put("finalPath", "").put("error", "Unknown transfer")
            sendReply(frame.reqId, BtFsMessageType.VERIFY_RES, err, 1)
            return
        }

        try {
            inc.stream.flush()
            inc.stream.close()
            val actual = sha256Hex(inc.tempFile)
            if (!actual.equals(expectedSha, ignoreCase = true)) {
                inc.tempFile.delete()
                val fail = JSONObject().put("transferId", transferId).put("ok", false).put("actualSha256", actual).put("finalPath", inc.finalFile.canonicalPath).put("error", "SHA-256 mismatch")
                getCompletions.remove(transferId)?.complete(fail)
                sendReply(frame.reqId, BtFsMessageType.VERIFY_RES, fail, 1)
                return
            }

            if (inc.finalFile.exists()) inc.finalFile.delete()
            if (!inc.tempFile.renameTo(inc.finalFile)) {
                inc.tempFile.copyTo(inc.finalFile, overwrite = true)
                inc.tempFile.delete()
            }
            onRemoteDirectoryChanged?.invoke()
            val okObj = JSONObject().put("transferId", transferId).put("ok", true).put("actualSha256", actual).put("finalPath", inc.finalFile.canonicalPath)
            getCompletions.remove(transferId)?.complete(okObj)
            sendReply(frame.reqId, BtFsMessageType.VERIFY_RES, okObj)
        } catch (t: Throwable) {
            runCatching { inc.stream.close() }
            inc.tempFile.delete()
            val err = JSONObject().put("transferId", transferId).put("ok", false).put("actualSha256", "").put("finalPath", inc.finalFile.canonicalPath).put("error", t.message)
            getCompletions.remove(transferId)?.complete(err)
            sendReply(frame.reqId, BtFsMessageType.VERIFY_RES, err, 1)
        }
    }

    private suspend fun handleGetReq(frame: BtFsFrame) {
        val h = frame.header()
        val transferId = h.optString("transferId", "")
        val remotePath = h.optString("remotePath", "")
        val safe: File
        val sha: String
        try {
            safe = localSandbox.resolveAllowedPath(remotePath)
            if (!safe.exists() || !safe.isFile) throw FileNotFoundException("Not found: $remotePath")
            sha = sha256Hex(safe)
            sendReply(
                frame.reqId,
                BtFsMessageType.GET_META,
                JSONObject().put("transferId", transferId).put("fileName", safe.name).put("fileSize", safe.length()).put("sha256", sha).put("ok", true)
            )
        } catch (t: Throwable) {
            sendReply(
                frame.reqId,
                BtFsMessageType.GET_META,
                JSONObject().put("transferId", transferId).put("fileName", "").put("fileSize", 0L).put("sha256", "").put("ok", false).put("error", t.message),
                1
            )
            return
        }

        scope.launch {
            val buf = ByteArray(BtFsConstants.RECOMMENDED_CHUNK_SIZE)
            var offset = 0L
            try {
                FileInputStream(safe).use { fis ->
                    while (isActive) {
                        val n = fis.read(buf)
                        if (n <= 0) break
                        val chunk = if (n == buf.size) buf.copyOf() else buf.copyOf(n)
                        sendOneWay(BtFsMessageType.DATA_CHUNK, JSONObject().put("transferId", transferId).put("offset", offset), chunk)
                        offset += n
                    }
                }
                sendRequest(BtFsMessageType.PUT_FINISH, JSONObject().put("transferId", transferId).put("sha256", sha))
            } catch (_: Throwable) {
                runCatching { sendOneWay(BtFsMessageType.CANCEL, JSONObject().put("transferId", transferId).put("reason", "Stream aborted")) }
            }
        }
    }

    private suspend fun handleWifiOffer(frame: BtFsFrame) {
        val reply = JSONObject()
        try {
            val h = frame.header()
            val join = onWifiOffer ?: throw IOException("Wi-Fi 고속 전송을 사용할 수 없습니다.")
            val (host, port) = join(h.getString("ssid"), h.getString("passphrase"), h.getString("token"))
            reply.put("ok", true).put("host", host).put("port", port)
        } catch (t: Throwable) {
            reply.put("ok", false).put("error", t.message ?: "Wi-Fi 연결 실패")
        }
        sendReply(frame.reqId, BtFsMessageType.WIFI_READY, reply)
    }

    private fun handleCancel(frame: BtFsFrame) {
        val transferId = frame.header().optString("transferId", "")
        incoming.remove(transferId)?.let {
            runCatching { it.stream.close() }
            it.tempFile.delete()
        }
        getCompletions.remove(transferId)?.cancel()
    }

    private fun cleanupAll(reason: String) {
        pending.values.forEach { it.completeExceptionally(IOException(reason)) }
        pending.clear()
        incoming.values.forEach {
            runCatching { it.stream.close() }
            it.tempFile.delete()
        }
        incoming.clear()
        getCompletions.values.forEach { it.completeExceptionally(IOException(reason)) }
        getCompletions.clear()
    }

    override fun close() {
        scope.cancel()
        runCatching { input.close() }
        runCatching { output.close() }
    }

    companion object {
        fun sha256Hex(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { fis ->
                val buf = ByteArray(65536)
                while (true) {
                    val n = fis.read(buf)
                    if (n <= 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
