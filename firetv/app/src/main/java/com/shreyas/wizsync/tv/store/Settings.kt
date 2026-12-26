package com.shreyas.wizsync.tv.store

import com.shreyas.wizsync.tv.sync.BlackAction
import com.shreyas.wizsync.tv.sync.Intensity
import com.shreyas.wizsync.tv.sync.Preset
import com.shreyas.wizsync.tv.sync.Presets
import com.shreyas.wizsync.tv.sync.StopAction
import com.shreyas.wizsync.tv.sync.Tuning
import com.shreyas.wizsync.tv.sync.VideoFix
import com.shreyas.wizsync.tv.sync.Zone
import com.shreyas.wizsync.tv.wiz.Discovered
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

enum class BulbType(val id: String) {
    WIZ("wiz"), TUYA("tuya");

    companion object {
        fun byId(id: String?): BulbType = entries.firstOrNull { it.id == id } ?: WIZ
    }
}

/**
 * A bulb the user has discovered. [enabled] controls whether it takes part in sync.
 * [mac] is the bulb's identity: the MAC for WiZ, the Tuya device ID for Wipro/Tuya bulbs.
 * [group] is a free-form room name ("" = no group). Tuya bulbs also need their [tuyaKey] (the local key from
 * the Tuya cloud) and protocol [tuyaVersion].
 */
data class Bulb(
    val mac: String,
    val ip: String,
    val name: String,
    val enabled: Boolean,
    val zone: Zone = Zone.FULL,
    val group: String = "",
    val type: BulbType = BulbType.WIZ,
    val tuyaKey: String = "",
    val tuyaVersion: String = "3.3",
) {
    /** A Tuya bulb without its local key cannot be controlled yet. */
    val needsKey: Boolean get() = type == BulbType.TUYA && tuyaKey.isBlank()

    override fun toString(): String = "Bulb($name, $type, $ip)" // never print the local key
}

/** A Tuya/Wipro device found by its UDP broadcast. */
data class TuyaFound(val ip: String, val devId: String, val version: String)

/**
 * User settings: the bulbs, the selected preset, per-preset brightness, intensity, advanced tuning and the
 * stop / black-picture / wake behaviour.
 * Everything is held in memory, loaded once from [store] on construction, and written back
 * as one JSON document under [KEY] after every mutation.
 *
 * Thread safety: all methods are thread-safe (synchronised on this instance). `bulbs` and
 * `enabledBulbs()` return immutable snapshots that are not affected by later mutations.
 */
class Settings(private val store: KeyValueStore) {
    private var bulbState: List<Bulb> = emptyList()
    private var selectedPreset: String = DEFAULT_PRESET
    private val brightnessByPreset = mutableMapOf<String, Int>()
    private var intensityState: Intensity = Intensity.DEFAULT
    private var tuningState: Tuning = Tuning()
    private var stopActionState: StopAction = StopAction.DEFAULT
    private var blackActionState: BlackAction = BlackAction.DEFAULT
    private var startOnWakeState = false
    private var videoFixState: VideoFix = VideoFix.DEFAULT
    private var probeFingerprint = ""
    private var probeSwaps = false

    /**
     * Wall-clock time (ms) at which the running sync should stop, or 0 for no sleep timer. Not persisted: a timer
     * belongs to one viewing session.
     */
    @Volatile var sleepAtMs: Long = 0L

    init {
        load()
    }

    /** Immutable snapshot of all known bulbs, in insertion order. */
    @get:Synchronized
    val bulbs: List<Bulb> get() = bulbState

    @get:Synchronized
    val presetId: String get() = selectedPreset

    @get:Synchronized
    val intensity: Intensity get() = intensityState

    @get:Synchronized
    val tuning: Tuning get() = tuningState

    @get:Synchronized
    val stopAction: StopAction get() = stopActionState

    @get:Synchronized
    val blackAction: BlackAction get() = blackActionState

    @get:Synchronized
    val startOnWake: Boolean get() = startOnWakeState

    @get:Synchronized
    val videoFix: VideoFix get() = videoFixState

    /** The video-capture self-test result for this Fire OS build ([fingerprint]), or null when it has not run on it. */
    @Synchronized
    fun videoSwapFor(fingerprint: String): Boolean? = if (probeFingerprint == fingerprint && fingerprint.isNotEmpty()) probeSwaps else null

    @Synchronized
    fun setVideoSwap(fingerprint: String, swaps: Boolean) { probeFingerprint = fingerprint; probeSwaps = swaps; save() }

    @Synchronized
    fun setVideoFix(value: VideoFix) { videoFixState = value; save() }

    /** The selected preset with intensity and then the advanced overrides applied: what the engine runs. */
    @Synchronized
    fun effectivePreset(): Preset = tuningState.apply(intensityState.apply(Presets.byId(selectedPreset)))

    @Synchronized
    fun setIntensity(value: Intensity) { intensityState = value; save() }

    @Synchronized
    fun setTuning(value: Tuning) { tuningState = value; save() }

    @Synchronized
    fun setStopAction(value: StopAction) { stopActionState = value; save() }

    @Synchronized
    fun setBlackAction(value: BlackAction) { blackActionState = value; save() }

    @Synchronized
    fun setStartOnWake(value: Boolean) { startOnWakeState = value; save() }

    /** Puts intensity, tuning and the stop / black / wake behaviour back to their defaults. Bulbs and brightness stay. */
    @Synchronized
    fun resetAdvanced() {
        intensityState = Intensity.DEFAULT
        tuningState = Tuning()
        stopActionState = StopAction.DEFAULT
        blackActionState = BlackAction.DEFAULT
        startOnWakeState = false
        videoFixState = VideoFix.DEFAULT
        save()
    }

    @Synchronized
    fun brightnessFor(presetId: String): Int =
        brightnessByPreset[presetId] ?: Presets.byId(presetId).defaultBrightness

    @Synchronized
    fun setBrightness(presetId: String, value: Int) {
        Presets.byId(presetId)
        brightnessByPreset[presetId] = value.coerceIn(MIN_BRIGHTNESS, MAX_BRIGHTNESS)
        save()
    }

    @Synchronized
    fun setPreset(id: String) {
        Presets.byId(id)
        selectedPreset = id
        save()
    }

    /** Adds unknown bulbs (enabled, default name) and refreshes the IP of known ones. Never removes. */
    @Synchronized
    fun upsertFromDiscovery(found: List<Discovered>) {
        val updated = bulbState.toMutableList()
        for (d in found) {
            val idx = updated.indexOfFirst { it.type == BulbType.WIZ && it.mac.equals(d.mac, ignoreCase = true) }
            if (idx >= 0) {
                updated[idx] = updated[idx].copy(ip = d.ip)
            } else {
                updated += Bulb(d.mac, d.ip, defaultName(d.mac), enabled = true)
            }
        }
        bulbState = updated
        save()
    }

    /**
     * Adds unknown Tuya devices (unticked until their local key is entered) and refreshes the IP and protocol version
     * of known ones. Never removes.
     */
    @Synchronized
    fun upsertTuya(found: List<TuyaFound>) {
        val updated = bulbState.toMutableList()
        for (d in found) {
            val idx = updated.indexOfFirst { it.type == BulbType.TUYA && it.mac == d.devId }
            if (idx >= 0) {
                // an announcement can't change the protocol of a bulb that already has its key (no downgrades)
                val cur = updated[idx]
                updated[idx] = cur.copy(ip = d.ip, tuyaVersion = if (cur.tuyaKey.isEmpty()) d.version else cur.tuyaVersion)
            } else {
                updated += Bulb(
                    d.devId, d.ip, "Wipro " + d.devId.takeLast(4).uppercase(), enabled = false,
                    type = BulbType.TUYA, tuyaVersion = d.version,
                )
            }
        }
        bulbState = updated
        save()
    }

    /**
     * Adds Tuya bulbs from a local seed file (see firetv/seed/README.md) and fills in a missing key. A key already
     * saved on the TV is left alone, so a key entered by hand wins over the seed.
     */
    @Synchronized
    fun seedTuya(entries: List<TuyaSeed>) {
        upsertTuya(entries.filter { e -> bulbState.none { it.type == BulbType.TUYA && it.mac == e.devId } }
            .map { TuyaFound(it.ip, it.devId, it.version) })
        for (e in entries) {
            val cur = bulbState.firstOrNull { it.type == BulbType.TUYA && it.mac == e.devId } ?: continue
            if (cur.tuyaKey.isEmpty() && e.key.isNotBlank()) {
                setTuyaKey(cur.mac, e.key)
                mutateBulb(cur.mac) { it.copy(tuyaVersion = e.version) }
            }
            if (e.name.isNotBlank() && cur.name.startsWith("Wipro ")) rename(cur.mac, e.name)
        }
    }

    /** Stores a Tuya bulb's local key and ticks the bulb. */
    @Synchronized
    fun setTuyaKey(id: String, key: String) = mutateBulb(id) { it.copy(tuyaKey = key.trim(), enabled = true) }

    @Synchronized
    fun setZone(mac: String, zone: Zone) = mutateBulb(mac) { it.copy(zone = zone) }

    @Synchronized
    fun setGroup(mac: String, group: String) = mutateBulb(mac) { it.copy(group = group.trim()) }

    /** Group names in first-use order. */
    @Synchronized
    fun groups(): List<String> = bulbState.map { it.group }.filter { it.isNotEmpty() }.distinct()

    /** Ticks every bulb in [group], or unticks them all when they are all ticked already. */
    @Synchronized
    fun toggleGroup(group: String) {
        val members = bulbState.filter { it.group == group }
        if (members.isEmpty()) return
        val target = !members.all { it.enabled }
        bulbState = bulbState.map { if (it.group == group && !it.needsKey) it.copy(enabled = target) else it }
        save()
    }

    @Synchronized
    fun setEnabled(mac: String, enabled: Boolean) = mutateBulb(mac) { it.copy(enabled = enabled) }

    @Synchronized
    fun rename(mac: String, name: String) = mutateBulb(mac) { it.copy(name = name) }

    @Synchronized
    fun updateIp(mac: String, ip: String) = mutateBulb(mac) { it.copy(ip = ip) }

    @Synchronized
    fun remove(mac: String) {
        val before = bulbState.size
        bulbState = bulbState.filterNot { it.mac.equals(mac, ignoreCase = true) }
        if (bulbState.size != before) save()
    }

    /** Ticked bulbs that can be driven (a Tuya bulb without a key is skipped). */
    @Synchronized
    fun enabledBulbs(): List<Bulb> = bulbState.filter { it.enabled && !it.needsKey }

    private fun mutateBulb(mac: String, transform: (Bulb) -> Bulb) {
        val idx = bulbState.indexOfFirst { it.mac.equals(mac, ignoreCase = true) }
        if (idx < 0) return
        bulbState = bulbState.toMutableList().also { it[idx] = transform(it[idx]) }
        save()
    }

    private fun save() {
        store.put(KEY, toJson().toString())
    }

    private fun toJson(): JSONObject {
        val brightness = JSONObject()
        brightnessByPreset.forEach { (id, value) -> brightness.put(id, value) }
        val bulbArray = JSONArray()
        bulbState.forEach { b ->
            val o = JSONObject()
                .put("mac", b.mac)
                .put("ip", b.ip)
                .put("name", b.name)
                .put("enabled", b.enabled)
                .put("zone", b.zone.id)
                .put("group", b.group)
                .put("type", b.type.id)
            if (b.type == BulbType.TUYA) o.put("tuyaKey", b.tuyaKey).put("tuyaVersion", b.tuyaVersion)
            bulbArray.put(o)
        }
        val t = tuningState
        val tuning = JSONObject()
        t.smoothing?.let { tuning.put("smoothing", it.toDouble()) }
        t.saturation?.let { tuning.put("saturation", it.toDouble()) }
        t.leadMs?.let { tuning.put("leadMs", it) }
        t.rate?.let { tuning.put("rate", it.toDouble()) }
        return JSONObject()
            .put("preset", selectedPreset)
            .put("brightness", brightness)
            .put("bulbs", bulbArray)
            .put("intensity", intensityState.id)
            .put("tuning", tuning)
            .put("stopAction", stopActionState.id)
            .put("blackAction", blackActionState.id)
            .put("startOnWake", startOnWakeState)
            .put("videoFix", videoFixState.id)
            .put("probeFingerprint", probeFingerprint)
            .put("probeSwaps", probeSwaps)
    }

    private fun load() {
        val raw = store.get(KEY) ?: return
        val root = try {
            JSONObject(raw)
        } catch (e: JSONException) {
            return
        }

        root.optString("preset", "").takeIf { id -> Presets.ALL.any { it.id == id } }
            ?.let { selectedPreset = it }

        // Keep only integer brightness values for known presets, clamped to the valid range.
        // Anything else (strings, decimals, nulls) is skipped so the preset default applies.
        root.optJSONObject("brightness")?.let { b ->
            b.keys().forEach { key ->
                val value = b.opt(key)
                if (Presets.ALL.any { it.id == key } && value is Int) {
                    brightnessByPreset[key] = value.coerceIn(MIN_BRIGHTNESS, MAX_BRIGHTNESS)
                }
            }
        }

        root.optJSONArray("bulbs")?.let { arr ->
            val loaded = mutableListOf<Bulb>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val mac = o.optString("mac", "")
                if (mac.isEmpty()) continue
                // Drop duplicates by MAC (case-insensitive), keeping the first occurrence.
                if (loaded.any { it.mac.equals(mac, ignoreCase = true) }) continue
                // A missing, blank or JSON-null name falls back to the default name.
                val rawName = if (o.isNull("name")) "" else o.optString("name", "")
                loaded += Bulb(
                    mac = mac,
                    ip = o.optString("ip", ""),
                    name = rawName.ifBlank { defaultName(mac) },
                    enabled = o.optBoolean("enabled", true),
                    zone = Zone.byId(o.optString("zone", "")),
                    group = o.optString("group", "").trim(),
                    type = BulbType.byId(o.optString("type", "")),
                    tuyaKey = o.optString("tuyaKey", ""),
                    tuyaVersion = o.optString("tuyaVersion", "3.3").ifBlank { "3.3" },
                )
            }
            bulbState = loaded
        }

        intensityState = Intensity.byId(root.optString("intensity", ""))
        stopActionState = StopAction.byId(root.optString("stopAction", ""))
        blackActionState = BlackAction.byId(root.optString("blackAction", ""))
        startOnWakeState = root.optBoolean("startOnWake", false)
        videoFixState = VideoFix.byId(root.optString("videoFix", ""))
        probeFingerprint = root.optString("probeFingerprint", "")
        probeSwaps = root.optBoolean("probeSwaps", false)
        root.optJSONObject("tuning")?.let { t ->
            // only values offered by the settings screen are accepted, so a corrupt file cannot set wild values
            fun f(key: String, options: List<Float?>) = t.optDouble(key).takeIf { !it.isNaN() }?.toFloat()
                ?.takeIf { it in options }
            fun i(key: String, options: List<Int?>) = if (t.has(key)) t.optInt(key).takeIf { it in options } else null
            tuningState = Tuning(
                smoothing = f("smoothing", Tuning.SMOOTHING),
                saturation = f("saturation", Tuning.SATURATION),
                leadMs = i("leadMs", Tuning.LEAD_MS),
                rate = f("rate", Tuning.RATE),
            )
        }
    }

    companion object {
        const val KEY = "settings"
        const val DEFAULT_PRESET = "instant"
        const val MIN_BRIGHTNESS = 10
        const val MAX_BRIGHTNESS = 100

        /** Default display name for a bulb, e.g. "WiZ 3F2A" for MAC "a8bb50003f2a". */
        fun defaultName(mac: String): String = "WiZ " + mac.takeLast(4).uppercase()
    }
}

/** One bulb from the local seed file. */
data class TuyaSeed(val devId: String, val ip: String, val key: String, val name: String = "", val version: String = "3.5")
