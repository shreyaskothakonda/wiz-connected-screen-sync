package com.shreyas.wizsync.tv.tuya

import com.shreyas.wizsync.tv.store.Bulb
import com.shreyas.wizsync.tv.sync.BulbCommand
import java.util.concurrent.ConcurrentHashMap

/** Keeps one [TuyaDevice] per Tuya bulb and forwards commands to it. Never blocks the sync loop. */
class TuyaSink {
    private val devices = ConcurrentHashMap<String, TuyaDevice>()
    @Volatile private var fast = false

    /** Instant: shorter gap between commands to each bulb (see [com.shreyas.wizsync.tv.sync.InstantTuning]); other presets keep the default. */
    fun setFast(on: Boolean) { fast = on; devices.values.forEach { it.fast = on } }

    private fun device(b: Bulb): TuyaDevice? {
        if (b.needsKey) return null
        val key = b.tuyaKey.toByteArray(Charsets.UTF_8)
        if (key.size != 16) return null // Tuya local keys are 16 characters
        val d = devices[b.mac]
        if (d != null && d.version == b.tuyaVersion) {
            if (d.ip != b.ip) d.ip = b.ip // re-found at a new address: reconnects there on the next failure
            return d
        }
        d?.close()
        return TuyaDevice(b.mac, b.ip, key, b.tuyaVersion).also { it.fast = fast; devices[b.mac] = it }
    }

    fun send(b: Bulb, cmd: BulbCommand) {
        val d = device(b) ?: return
        if (cmd.isWhite) d.white(cmd.kelvin, cmd.dimming) else d.colour(cmd.r, cmd.g, cmd.b, cmd.dimming)
    }

    fun setState(b: Bulb, on: Boolean) {
        device(b)?.power(on)
    }

    fun healthy(b: Bulb): Boolean = device(b)?.healthy ?: false

    fun error(b: Bulb): String? = devices[b.mac]?.error

    fun shutdown() {
        devices.values.forEach { it.close() }
        devices.clear()
    }
}
