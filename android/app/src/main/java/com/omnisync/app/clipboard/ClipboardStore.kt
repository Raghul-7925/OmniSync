package com.omnisync.app.clipboard

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import com.omnisync.app.protocol.OmniPacket
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

data class ClipEntry(
    val text: String,
    val source: String,
    val timestampMs: Long = System.currentTimeMillis()
)

object ClipboardStore {
    private const val PREFS_NAME = "omnisync_clip_logs"
    private const val KEY_LOGS = "logs_json"
    private const val MAX_LOGS = 50

    @Volatile
    private var lastHash: String = ""

    @Volatile
    private var lastTriggerAtMs: Long = 0L

    @Volatile
    private var appContext: Context? = null

    private val _history = MutableStateFlow<List<ClipEntry>>(emptyList())
    val history: StateFlow<List<ClipEntry>> = _history.asStateFlow()

    var onOutgoingClip: ((text: String, hash: String) -> Unit)? = null

    fun init(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_LOGS, null) ?: return
        runCatching {
            val arr = JSONArray(raw)
            val list = ArrayList<ClipEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val t = obj.optString("text", "")
                if (t.isNotEmpty()) {
                    list.add(
                        ClipEntry(
                            text = t,
                            source = obj.optString("source", "Synced"),
                            timestampMs = obj.optLong("ts", System.currentTimeMillis())
                        )
                    )
                }
            }
            _history.value = list
        }
    }

    fun applyRemote(context: Context, text: String, hash: String, fromName: String) {
        init(context)
        if (text.isEmpty() || hash == lastHash) return
        lastHash = hash
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("OmniSync", text))
        prependHistory(context, ClipEntry(text, "From $fromName"))
    }

    fun canReadClipInBackground(context: Context): Boolean {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = cm.primaryClip ?: return false
        return clip.itemCount > 0 && !clip.getItemAt(0).coerceToText(context).isNullOrEmpty()
    }

    fun tryReadAndSend(context: Context, sourceLabel: String): Boolean {
        init(context)
        val settingsPrefs = context.getSharedPreferences("omnisync_peers", Context.MODE_PRIVATE)
        val isManual = sourceLabel == "Manual" || sourceLabel == "Text Popup"
        if (!isManual && !settingsPrefs.getBoolean("auto_sync_clipboard", true)) {
            return false
        }

        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = cm.primaryClip ?: return false
        if (clip.itemCount == 0) return false
        val text = clip.getItemAt(0).coerceToText(context)?.toString() ?: return false
        if (text.isEmpty()) return false

        val hash = OmniPacket.sha256(text)
        if (!isManual && hash == lastHash) return false

        val now = System.currentTimeMillis()
        if (isManual && now - lastTriggerAtMs < 200L && hash == lastHash) return false
        lastTriggerAtMs = now
        lastHash = hash

        prependHistory(context, ClipEntry(text, "Sent ($sourceLabel)"))
        onOutgoingClip?.invoke(text, hash)
        return true
    }

    fun sendExplicit(context: Context, text: String, sourceLabel: String) {
        init(context)
        if (text.isEmpty()) return
        val hash = OmniPacket.sha256(text)
        lastHash = hash
        prependHistory(context, ClipEntry(text, "Sent ($sourceLabel)"))
        onOutgoingClip?.invoke(text, hash)
    }

    fun copyFromHistory(context: Context, text: String) {
        init(context)
        val hash = OmniPacket.sha256(text)
        lastHash = hash
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("OmniSync", text))
    }

    fun clearHistory(context: Context) {
        init(context)
        _history.value = emptyList()
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().remove(KEY_LOGS).apply()
    }

    private fun prependHistory(context: Context, entry: ClipEntry) {
        val updated = (listOf(entry) + _history.value).take(MAX_LOGS)
        _history.value = updated
        val arr = JSONArray()
        for (item in updated) {
            arr.put(JSONObject().apply {
                put("text", item.text)
                put("source", item.source)
                put("ts", item.timestampMs)
            })
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_LOGS, arr.toString()).apply()
    }
}
