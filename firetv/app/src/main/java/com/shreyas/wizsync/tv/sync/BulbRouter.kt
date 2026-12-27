package com.shreyas.wizsync.tv.sync

import com.shreyas.wizsync.tv.store.BulbType
import com.shreyas.wizsync.tv.store.Settings
import com.shreyas.wizsync.tv.tuya.TuyaSink
import com.shreyas.wizsync.tv.wiz.WizSink

/** The engine addresses bulbs by IP; this sends each IP to the WiZ or the Tuya client, by the bulb's type. */
class BulbRouter(private val settings: Settings, private val wiz: WizSink, private val tuya: TuyaSink) : BulbSink {
    private fun tuyaBulb(ip: String) = settings.bulbs.firstOrNull { it.ip == ip && it.type == BulbType.TUYA }

    override fun send(ip: String, cmd: BulbCommand) {
        val t = tuyaBulb(ip)
        if (t != null) tuya.send(t, BulbResponse.TUYA.drive(cmd)) else wiz.send(ip, BulbResponse.WIZ.drive(cmd))
    }

    override fun setState(ip: String, on: Boolean) {
        val t = tuyaBulb(ip)
        if (t != null) tuya.setState(t, on) else wiz.setState(ip, on)
    }

    override fun ping(ip: String): Boolean {
        val t = tuyaBulb(ip)
        return if (t != null) tuya.healthy(t) else wiz.ping(ip)
    }

    override fun setFast(fast: Boolean) = tuya.setFast(fast)

    fun shutdown() {
        wiz.shutdown()
        tuya.shutdown()
    }
}
