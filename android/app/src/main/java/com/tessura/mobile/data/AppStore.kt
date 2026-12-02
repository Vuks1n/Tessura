package com.tessura.mobile.data

import android.content.Context
import com.tessura.mobile.engine.TransportMode
import com.tessura.mobile.transfer.PcPairingConfig
import org.json.JSONArray
import org.json.JSONObject

/** Kinds of notification the user can switch on or off. `true` = on by default. */
enum class NotifyKind(val label: String, val hint: String, val default: Boolean) {
    DONE("Transfer finished", "A game is on the PC", true),
    FAILED("A part failed", "Checksum error or failed download", true),
    NEEDS_YOU("Needs you", "Expired link or archive password", true),
    PC_LOST("PC disconnected", "The PC dropped mid-transfer", true),
    PART("Each part sent", "One per part; can get chatty", false)
}

/**
 * Small things remembered between launches: paired PCs, which PC each game goes to, the batch
 * id of a transfer in progress (so it resumes instead of restarting), and preferences.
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

    // --- per-game maps: destination PC and active batch id ------------------------
    private fun map(name: String): MutableMap<String, String> {
        val obj = JSONObject(prefs.getString(name, "{}") ?: "{}")
        return obj.keys().asSequence().associateWith { obj.getString(it) }.toMutableMap()
    }

    private fun put(name: String, key: String, value: String?) {
        val m = map(name)
        if (value == null) m.remove(key) else m[key] = value
        prefs.edit().putString(name, JSONObject(m as Map<*, *>).toString()).apply()
    }

    fun groupPcs(): Map<String, String> = map("group_pc")
    fun setGroupPc(groupKey: String, pcId: String?) = put("group_pc", groupKey, pcId)
    fun batchId(groupKey: String): String? = map("batch").get(groupKey)
    fun setBatchId(groupKey: String, id: String?) = put("batch", groupKey, id)
    /** Games the PC has confirmed (kept so a Copy-mode game does not ask to be sent again). */
    fun doneGroups(): Set<String> = map("done").keys
    fun setDone(groupKey: String, done: Boolean) = put("done", groupKey, if (done) "1" else null)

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
    var notifyOn: Boolean
        get() = prefs.getBoolean("notify_on", true)
        set(v) = prefs.edit().putBoolean("notify_on", v).apply()

    fun notifyEnabled(kind: NotifyKind): Boolean = notifyOn && prefs.getBoolean("notify_${kind.name}", kind.default)
    fun notifyKind(kind: NotifyKind): Boolean = prefs.getBoolean("notify_${kind.name}", kind.default)
    fun setNotifyKind(kind: NotifyKind, on: Boolean) = prefs.edit().putBoolean("notify_${kind.name}", on).apply()
}
