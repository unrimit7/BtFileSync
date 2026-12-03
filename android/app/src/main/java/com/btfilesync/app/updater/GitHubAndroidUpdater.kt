package com.btfilesync.app.updater

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.btfilesync.app.protocol.BtFsConstants
import com.btfilesync.app.transport.BtFsSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class AndroidUpdateInfo(
    val hasUpdate: Boolean,
    val currentVersion: String,
    val latestVersion: String,
    val downloadUrl: String,
    val sha256: String,
    val releaseNotes: String
)

object GitHubAndroidUpdater {
    suspend fun checkUpdate(latestJsonUrl: String): AndroidUpdateInfo = withContext(Dispatchers.IO) {
        val conn = (URL(latestJsonUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15000
            readTimeout = 15000
            setRequestProperty("User-Agent", "BtFileSync-Android/${BtFsConstants.APP_VERSION}")
        }
        val text = conn.inputStream.bufferedReader().use { it.readText() }
        val json = JSONObject(text)
        val androidObj = json.optJSONObject("android")
            ?: return@withContext AndroidUpdateInfo(false, BtFsConstants.APP_VERSION, BtFsConstants.APP_VERSION, "", "", json.optString("releaseNotes"))

        val latestVer = androidObj.optString("version", BtFsConstants.APP_VERSION)
        val hasUpdate = compareVersions(latestVer, BtFsConstants.APP_VERSION) > 0
        AndroidUpdateInfo(
            hasUpdate = hasUpdate,
            currentVersion = BtFsConstants.APP_VERSION,
            latestVersion = latestVer,
            downloadUrl = androidObj.optString("url", ""),
            sha256 = androidObj.optString("sha256", ""),
            releaseNotes = json.optString("releaseNotes", "")
        )
    }

    suspend fun downloadAndLaunchInstaller(context: Context, info: AndroidUpdateInfo, onProgress: (Float) -> Unit) =
        withContext(Dispatchers.IO) {
            val dir = File(context.cacheDir, "updates").apply { mkdirs() }
            val apkFile = File(dir, "BtFileSync-${info.latestVersion}.apk")

            val conn = (URL(info.downloadUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20000
                readTimeout = 60000
            }
            val total = conn.contentLengthLong.coerceAtLeast(1L)
            var downloaded = 0L
            conn.inputStream.use { input ->
                FileOutputStream(apkFile).use { out ->
                    val buf = ByteArray(65536)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        downloaded += n
                        onProgress((downloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f))
                    }
                }
            }

            if (info.sha256.isNotBlank()) {
                val actual = BtFsSession.sha256Hex(apkFile)
                if (!actual.equals(info.sha256.trim(), ignoreCase = true)) {
                    apkFile.delete()
                    throw IllegalStateException("APK SHA-256 mismatch")
                }
            }

            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apkFile)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            withContext(Dispatchers.Main) {
                context.startActivity(intent)
            }
        }

    fun compareVersions(a: String, b: String): Int {
        val pa = a.trimStart('v', 'V').split('.').map { it.toIntOrNull() ?: 0 }
        val pb = b.trimStart('v', 'V').split('.').map { it.toIntOrNull() ?: 0 }
        val max = maxOf(pa.size, pb.size)
        for (i in 0 until max) {
            val va = pa.getOrElse(i) { 0 }
            val vb = pb.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        return 0
    }
}
