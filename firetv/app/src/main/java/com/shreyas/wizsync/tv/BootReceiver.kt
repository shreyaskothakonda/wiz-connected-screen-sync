package com.shreyas.wizsync.tv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.shreyas.wizsync.tv.ui.MainActivity

/** After a reboot, reopens the app to resume syncing when "Start again when the TV wakes" is on. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!App.settings.startOnWake || App.settings.enabledBulbs().isEmpty()) return
        context.startActivity(MainActivity.autostartIntent(context))
    }
}
