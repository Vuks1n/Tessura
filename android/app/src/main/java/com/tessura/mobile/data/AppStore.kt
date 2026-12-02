package com.tessura.mobile.data

import android.content.Context
import com.tessura.mobile.engine.QueueConfig
import com.tessura.mobile.engine.TransportMode
import com.tessura.mobile.transfer.PcPairingConfig
import org.json.JSONArray
import org.json.JSONObject

/** Kinds of notification the user can switch on or off. */
enum class NotifyKind(val label: String, val hint: String) {
    DOWNLOADED("A download finishes", ""),
    ON_PC("A file lands on the PC", ""),
    NEEDS_YOU("Something needs me", "Expired link, password, lost PC, PC full")
}

/**
 * Small things remembered between launches: paired PCs, queues, the batch id of a transfer in
 * progress (so it resumes instead of restarting), and preferences.
 */
class AppStore(context: Context) {
    private val prefs = context.getSharedPreferences("tessura", Context.MODE_PRIVATE)

    /** This phone's own id, made once: how a PC tells its phones apart. */
    val deviceId: String
        get() = prefs.getString("device_id", null)
            ?: java.util.UUID.randomUUID().toString().also { prefs.edit().putString("device_id", it).apply() }

    // --- PCs -----------------------------------------------------------------
    fun loadPcs(): List<PcPairingConfig> {
        val arr = JSONArray(prefs.getString("pcs", "[]"))
        return (0 until arr.length()).map { arr.getJSONObject(it) }.map {
            PcPairingConfig(
                host = it.getString("host"),
                port = it.optInt("port", 54820),
                pcName = it.optString("pc_name", "PC"),
                token = it.optString("token", ""),
                transport = TransportMode.LAN
            )
        }
    }

    fun savePcs(pcs: List<PcPairingConfig>) {
        val arr = JSONArray()
        pcs.filter { it.transport == TransportMode.LAN }.forEach { arr.put(it.toJson()) }
        prefs.edit().putString("pcs", arr.toString()).apply()
    }

    var defaultPcId: String
        get() = prefs.getString("default_pc", PcPairingConfig.USB_ID) ?: PcPairingConfig.USB_ID
        set(v) = prefs.edit().putString("default_pc", v).apply()

    // --- queues ----------------------------------------------------------------
    /** Always starts with the main queue, even on a fresh install. */
    fun loadQueues(): List<QueueConfig> {
        val arr = JSONArray(prefs.getString("queues", "[]"))
        val saved = (0 until arr.length()).map { arr.getJSONObject(it) }.map { o ->
            val days = o.optJSONArray("days")
            QueueConfig(
                id = o.getString("id"),
                name = o.optString("name", "Queue"),
                maxAtOnce = o.optInt("max", 2).coerceIn(1, 8),
                sendWhenDone = o.optBoolean("send", true),
                scheduled = o.optBoolean("scheduled", false),
                days = if (days == null) setOf(1, 2, 3, 4, 5, 6, 7) else (0 until days.length()).map { days.getInt(it) }.toSet(),
                startMin = o.optInt("start", 150),
                stopMin = o.optInt("stop", 450),
                wifiOnly = o.optBoolean("wifi", false),
                chargingOnly = o.optBoolean("charging", false)
            )
        }
        val main = saved.firstOrNull { it.id == QueueConfig.MAIN_ID } ?: QueueConfig.Main
        return listOf(main) + saved.filter { it.id != QueueConfig.MAIN_ID }
    }

    fun saveQueues(queues: List<QueueConfig>) {
        val arr = JSONArray()
        for (q in queues) {
            arr.put(
                JSONObject()
                    .put("id", q.id).put("name", q.name).put("max", q.maxAtOnce).put("send", q.sendWhenDone)
                    .put("scheduled", q.scheduled).put("days", JSONArray(q.days.sorted()))
                    .put("start", q.startMin).put("stop", q.stopMin)
                    .put("wifi", q.wifiOnly).put("charging", q.chargingOnly)
            )
        }
        prefs.edit().putString("queues", arr.toString()).apply()
    }

    // --- per-download maps: transfer in progress, and what the PC already confirmed ---
    private fun map(name: String): MutableMap<String, String> {
        val obj = JSONObject(prefs.getString(name, "{}") ?: "{}")
        return obj.keys().asSequence().associateWith { obj.getString(it) }.toMutableMap()
    }

    private fun put(name: String, key: String, value: String?) {
        val m = map(name)
        if (value == null) m.remove(key) else m[key] = value
        prefs.edit().putString(name, JSONObject(m as Map<*, *>).toString()).apply()
    }

    fun batchId(key: String): String? = map("batch")[key]
    fun setBatchId(key: String, id: String?) = put("batch", key, id)

    /** Downloads the PC has confirmed, with the PC's name ("on DESKTOP-VUK"). */
    fun onPc(): Map<String, String> = map("on_pc")
    fun setOnPc(key: String, pcName: String?) = put("on_pc", key, pcName)

    // --- preferences ------------------------------------------------------------
    var moveByDefault: Boolean
        get() = prefs.getBoolean("move", true)
        set(v) = prefs.edit().putBoolean("move", v).apply()
    var autoExtract: Boolean
        get() = prefs.getBoolean("auto_extract", true)
        set(v) = prefs.edit().putBoolean("auto_extract", v).apply()
    var connections: Int
        get() = prefs.getInt("connections", 8)
        set(v) = prefs.edit().putInt("connections", v.coerceIn(1, 16)).apply()
    /** Megabytes per second for each new download; 0 = no limit. */
    var speedLimitMb: Int
        get() = prefs.getInt("speed_limit_mb", 0)
        set(v) = prefs.edit().putInt("speed_limit_mb", v.coerceAtLeast(0)).apply()
    var wifiOnly: Boolean
        get() = prefs.getBoolean("wifi_only", false)
        set(v) = prefs.edit().putBoolean("wifi_only", v).apply()
    /** Look on GitHub for a newer Tessura at start, and say so when there is one. */
    var updateCheck: Boolean
        get() = prefs.getBoolean("update_check", true)
        set(v) = prefs.edit().putBoolean("update_check", v).apply()
    var updateCheckedAt: Long
        get() = prefs.getLong("update_checked_at", 0L)
        set(v) = prefs.edit().putLong("update_checked_at", v).apply()
    var sounds: Boolean
        get() = prefs.getBoolean("sounds", false)
        set(v) = prefs.edit().putBoolean("sounds", v).apply()

    fun notifyEnabled(kind: NotifyKind): Boolean = prefs.getBoolean("notify_${kind.name}", true)
    fun setNotifyKind(kind: NotifyKind, on: Boolean) = prefs.edit().putBoolean("notify_${kind.name}", on).apply()
}
