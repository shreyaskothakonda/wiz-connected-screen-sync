package com.shreyas.wizsync.tv

import android.app.Application
import com.shreyas.wizsync.tv.store.PrefsStore
import com.shreyas.wizsync.tv.store.Settings
import com.shreyas.wizsync.tv.store.TuyaSeed
import org.json.JSONArray
import com.shreyas.wizsync.tv.wiz.WizClient

/** Process-wide singletons: one [Settings] and one [WizClient] shared by the UI and the sync service. */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        settings = Settings(PrefsStore(this))
        wiz = WizClient()
        seedBulbs()
    }

    /** Debug builds may carry firetv/seed/bulbs.json (git-ignored, never in a release): bulbs with their keys. */
    private fun seedBulbs() {
        val text = try {
            assets.open("bulbs.json").bufferedReader().use { it.readText() }
        } catch (e: Exception) {
            return // no seed file in this build
        }
        try {
            val a = JSONArray(text)
            settings.seedTuya((0 until a.length()).map { i ->
                val o = a.getJSONObject(i)
                TuyaSeed(o.getString("devId"), o.getString("ip"), o.optString("key"), o.optString("name"), o.optString("version", "3.5"))
            })
        } catch (e: Exception) {
            android.util.Log.w("WizSync", "seed/bulbs.json is not valid: ${e.message}")
        }
    }

    companion object {
        lateinit var settings: Settings
        lateinit var wiz: WizClient
    }
}
