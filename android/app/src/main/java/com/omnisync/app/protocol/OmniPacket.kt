package com.omnisync.app.protocol

import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest

object OmniPacket {
    const val UDP_DISCOVERY_PORT = 45120
    const val TCP_DATA_PORT = 45121
    const val BT_SERVICE_UUID = "8a4e3f20-6b1c-4d9a-9e2f-7c3b5a1d0e99"
    const val BT_SERVICE_NAME = "OmniSync"
    private const val MAX_FRAME_BYTES = 8 * 1024 * 1024

    fun sha256(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun writeFrame(out: OutputStream, json: JSONObject) {
        val payload = json.toString().toByteArray(Charsets.UTF_8)
        val header = ByteBuffer.allocate(4).putInt(payload.size).array()
        synchronized(out) {
            out.write(header)
            out.write(payload)
            out.flush()
        }
    }

    fun readFrame(input: InputStream): JSONObject? {
        val dis = DataInputStream(input)
        val len = try {
            dis.readInt()
        } catch (_: EOFException) {
            return null
        }
        if (len <= 0 || len > MAX_FRAME_BYTES) {
            throw IllegalStateException("Invalid frame length: $len")
        }
        val buf = ByteArray(len)
        dis.readFully(buf)
        return JSONObject(String(buf, Charsets.UTF_8))
    }

    fun hello(deviceId: String, deviceName: String, group: String = "default"): JSONObject = JSONObject().apply {
        put("type", "hello")
        put("device_id", deviceId)
        put("device_name", deviceName)
        put("platform", "android")
        put("group", group)
        put("protocol", 1)
    }

    fun clip(text: String, hash: String, originId: String, group: String = "default"): JSONObject = JSONObject().apply {
        put("type", "clip")
        put("hash", hash)
        put("text", text)
        put("origin", originId)
        put("group", group)
        put("ts", System.currentTimeMillis())
    }

    fun mouseMove(dx: Int, dy: Int): JSONObject = JSONObject().apply {
        put("type", "mouse_move")
        put("dx", dx)
        put("dy", dy)
    }

    fun mouseBtn(button: String, action: String): JSONObject = JSONObject().apply {
        put("type", "mouse_btn")
        put("button", button)
        put("action", action)
    }

    fun mouseScroll(dx: Int, dy: Int): JSONObject = JSONObject().apply {
        put("type", "mouse_scroll")
        put("dx", dx)
        put("dy", dy)
    }

    fun keyText(text: String): JSONObject = JSONObject().apply {
        put("type", "key_text")
        put("text", text)
    }

    fun keyEvent(key: String, action: String = "tap"): JSONObject = JSONObject().apply {
        put("type", "key_event")
        put("key", key)
        put("action", action)
    }

    fun keyCombo(vararg keys: String): JSONObject = JSONObject().apply {
        put("type", "key_combo")
        put("keys", JSONArray(keys.toList()))
    }
}
