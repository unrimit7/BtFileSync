package com.btfilesync.app.protocol

import org.json.JSONObject
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

object BtFsConstants {
    val SERVICE_UUID: UUID = UUID.fromString("7E570001-B7F5-4A11-9D3E-1A2B3C4D5E6F")
    const val SERVICE_NAME = "BtFileSync"
    const val APP_VERSION = "1.0.8"
    const val PROTOCOL_VERSION = 1
    const val RECOMMENDED_CHUNK_SIZE = 64 * 1024
    const val MAX_PAYLOAD_LENGTH = 1024 * 1024
}

enum class BtFsMessageType(val code: Byte) {
    HELLO(0x01),
    HELLO_ACK(0x02),
    LIST_REQ(0x10),
    LIST_RES(0x11),
    MKDIR_REQ(0x12),
    DELETE_REQ(0x13),
    RENAME_REQ(0x14),
    OP_RES(0x1F),
    PUT_INIT(0x20),
    PUT_ACK(0x21),
    DATA_CHUNK(0x22),
    PUT_FINISH(0x23),
    VERIFY_RES(0x24),
    GET_REQ(0x30),
    GET_META(0x31),
    CANCEL(0x40),
    PING(0x50),
    PONG(0x51),
    WIFI_OFFER(0x60),
    WIFI_READY(0x61);

    companion object {
        fun fromCode(code: Byte): BtFsMessageType =
            entries.firstOrNull { it.code == code }
                ?: throw IllegalArgumentException("Unknown BT-FS message type: 0x${code.toInt().and(0xFF).toString(16)}")
    }
}

data class BtFsFrame(
    val type: BtFsMessageType,
    val reqId: Long,
    val headerJson: String = "{}",
    val payload: ByteArray = ByteArray(0),
    val flags: Byte = 0,
    val version: Byte = BtFsConstants.PROTOCOL_VERSION.toByte()
) {
    fun header(): JSONObject = if (headerJson.isBlank()) JSONObject() else JSONObject(headerJson)

    fun toBytes(): ByteArray {
        val headerBytes = headerJson.toByteArray(Charsets.UTF_8)
        require(headerBytes.size <= 65535) { "Header length exceeds 65535" }
        require(payload.size <= BtFsConstants.MAX_PAYLOAD_LENGTH) { "Payload exceeds max" }

        val buf = ByteBuffer.allocate(15 + headerBytes.size + payload.size).order(ByteOrder.BIG_ENDIAN)
        buf.put('B'.code.toByte())
        buf.put('F'.code.toByte())
        buf.put(version)
        buf.put(type.code)
        buf.put(flags)
        buf.putInt(reqId.toInt())
        buf.putShort(headerBytes.size.toShort())
        buf.putInt(payload.size)
        buf.put(headerBytes)
        buf.put(payload)
        return buf.array()
    }

    companion object {
        fun read(input: InputStream): BtFsFrame? {
            val prefix = ByteArray(15)
            val n = readExact(input, prefix)
            if (n == 0) return null
            if (prefix[0] != 'B'.code.toByte() || prefix[1] != 'F'.code.toByte()) {
                throw IllegalStateException("Invalid BT-FS magic bytes")
            }

            val bb = ByteBuffer.wrap(prefix).order(ByteOrder.BIG_ENDIAN)
            bb.position(2)
            val version = bb.get()
            val type = BtFsMessageType.fromCode(bb.get())
            val flags = bb.get()
            val reqId = bb.getInt().toLong() and 0xFFFFFFFFL
            val headerLen = bb.getShort().toInt() and 0xFFFF
            val payloadLen = bb.getInt()

            if (payloadLen < 0 || payloadLen > BtFsConstants.MAX_PAYLOAD_LENGTH) {
                throw IllegalStateException("Invalid payload length: $payloadLen")
            }

            val headerBytes = ByteArray(headerLen)
            if (headerLen > 0 && readExact(input, headerBytes) != headerLen) {
                throw EOFException("Unexpected EOF in header")
            }

            val payload = ByteArray(payloadLen)
            if (payloadLen > 0 && readExact(input, payload) != payloadLen) {
                throw EOFException("Unexpected EOF in payload")
            }

            val json = if (headerBytes.isNotEmpty()) String(headerBytes, Charsets.UTF_8) else "{}"
            return BtFsFrame(type, reqId, json, payload, flags, version)
        }

        private fun readExact(input: InputStream, buf: ByteArray): Int {
            var total = 0
            while (total < buf.size) {
                val r = input.read(buf, total, buf.size - total)
                if (r <= 0) {
                    if (total == 0) return 0
                    throw EOFException("Expected ${buf.size} bytes, got $total")
                }
                total += r
            }
            return total
        }
    }
}

fun OutputStream.writeFrame(frame: BtFsFrame) {
    write(frame.toBytes())
    flush()
}
