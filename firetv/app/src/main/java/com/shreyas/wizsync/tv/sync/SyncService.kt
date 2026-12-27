package com.shreyas.wizsync.tv.sync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import com.shreyas.wizsync.tv.App
import com.shreyas.wizsync.tv.R
import com.shreyas.wizsync.tv.store.BulbType
import com.shreyas.wizsync.tv.tuya.TuyaDiscovery
import com.shreyas.wizsync.tv.tuya.TuyaSink
import com.shreyas.wizsync.tv.ui.MainActivity
import com.shreyas.wizsync.tv.wiz.BulbRefinder
import com.shreyas.wizsync.tv.wiz.Discovered
import com.shreyas.wizsync.tv.wiz.WizSink
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/** Foreground service that owns the projection, frame source and [SyncEngine] while syncing. */
class SyncService : Service() {

    /** Everything that lives for one Start..Stop; the service may run several in a row. */
    private class Session(val projection: MediaProjection) {
        @Volatile var source: ProjectionFrameSource? = null
        @Volatile var sink: BulbRouter? = null
        @Volatile var engine: SyncEngine? = null
        @Volatile var loopThread: Thread? = null
        @Volatile var stopping = false
        @Volatile var receiverRegistered = false
        @Volatile var debugRx: android.content.BroadcastReceiver? = null
        val shuttingDown = AtomicBoolean(false)
        val released = AtomicBoolean(false)
    }

    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<(SyncState) -> Unit>()

    @Volatile private var session: Session? = null

    /** True between the screen going off and coming back on when "Start on wake" is set. */
    @Volatile private var waitingForWake = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "projection stopped by system")
            session?.let { s -> shutDown(s) { it.applyResting() } }
        }
    }

    private val screenOff = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            Log.i(TAG, "screen off")
            val s = session ?: return
            if (App.settings.startOnWake) waitForWake()
            shutDown(s) { it.applyOff() }
        }
    }

    /** Registered only while [waitingForWake]: reopens the app, which asks for capture again and resumes syncing. */
    private val screenOn = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!waitingForWake) return
            Log.i(TAG, "screen on: resuming")
            stopWaiting()
            startActivity(MainActivity.autostartIntent(this@SyncService))
            if (session == null) leave()
        }
    }

    private fun waitForWake() {
        if (waitingForWake) return
        waitingForWake = true
        registerReceiver(screenOn, IntentFilter(Intent.ACTION_SCREEN_ON))
        startForeground(NOTIFICATION_ID, buildNotification(getString(R.string.notification_waiting)))
    }

    private fun stopWaiting() {
        if (!waitingForWake) return
        waitingForWake = false
        try { unregisterReceiver(screenOn) } catch (_: IllegalArgumentException) {}
    }

    inner class LocalBinder : Binder() {
        val engine: SyncEngine? get() = session?.takeIf { !it.released.get() }?.engine

        fun addListener(l: (SyncState) -> Unit) {
            listeners.add(l)
            l(engine?.state ?: SyncState.Ready)
        }

        fun removeListener(l: (SyncState) -> Unit) {
            listeners.remove(l)
        }
    }

    override fun onBind(intent: Intent?): IBinder = LocalBinder()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, buildNotification())
        when (intent?.action) {
            ACTION_START -> handleStart(intent)
            ACTION_STOP -> {
                Log.i(TAG, "stop requested")
                stopWaiting()
                val s = session
                if (s != null) shutDown(s, null) else leave()
            }
            else -> if (session == null && !waitingForWake) leave()
        }
        return START_NOT_STICKY
    }

    @Suppress("DEPRECATION") // stopForeground(Boolean) is deprecated only on API 33+
    private fun leave() {
        stopForeground(true)
        stopSelf()
    }

    private fun handleStart(intent: Intent) {
        val existing = session
        if (existing != null) {
            Log.w(TAG, "start ignored: session already " +
                if (existing.shuttingDown.get()) "shutting down" else "running")
            return
        }
        stopWaiting()
        var s: Session? = null
        try {
            val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
            @Suppress("DEPRECATION")
            val data: Intent = intent.getParcelableExtra(EXTRA_DATA) ?: error("no projection data")
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mp = mpm.getMediaProjection(resultCode, data) ?: error("getMediaProjection returned null")
            val cur = Session(mp)
            s = cur
            session = cur
            val debugBuild = applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
            val capFile = java.io.File(filesDir, "capture")
            val cap = if (debugBuild && capFile.exists()) CaptureConfig.parse(capFile.readText(), CaptureConfig(96, 54)) else CaptureConfig(96, 54)
            if (cap != CaptureConfig(96, 54)) Log.i(TAG, "capture $cap")
            val src = ProjectionFrameSource(mp, projectionCallback, capture = cap)
            cur.source = src
            val snk = BulbRouter(App.settings, WizSink(App.wiz), TuyaSink())
            cur.sink = snk
            val refinder = BulbRefinder(App.settings, ::discoverWithLock) { mac, from, to ->
                Log.i(TAG, "bulb $mac moved $from -> $to")
            }
            val audio = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            val eng = SyncEngine(
                src, snk, App.settings, refind = refinder::request,
                videoGate = VideoSwapGate { audio.isMusicActive },
                deviceSwaps = { App.settings.videoSwapFor(android.os.Build.FINGERPRINT) ?: VideoProbe.knownToSwap(android.os.Build.MODEL) },
            )
            eng.onState = { st -> main.post { listeners.forEach { it(st) } } }
            val debuggable = applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
            if (debuggable && java.io.File(filesDir, "trace").exists()) {
                eng.trace = Trace({ Log.i(TAG, it) }, filesDir)
                val lt: (String) -> Unit = { Log.i(TAG, it) }
                App.wiz.trace = lt
                com.shreyas.wizsync.tv.tuya.TuyaDevice.trace = lt
                eng.tuningFile = java.io.File(filesDir, "instant")
            }
            if (debuggable) {
                // debug builds only: drive one bulb directly for calibration (adb shell am broadcast -a ...DEBUG_SEND
                // --es ip 1.2.3.4 --es cmd "r,g,b,dim[,kelvin]" | "release")
                val rx = object : android.content.BroadcastReceiver() {
                    override fun onReceive(c: Context, i: Intent) {
                        val ip = i.getStringExtra("ip") ?: return
                        if (App.settings.bulbs.none { it.ip == ip }) return // only this setup's own bulbs
                        val cmd = i.getStringExtra("cmd") ?: return
                        if (cmd == "release") { eng.muted.remove(ip); Log.i(TAG, "debug release $ip"); return }
                        val v = cmd.split(",").mapNotNull { it.trim().toIntOrNull() }
                        if (v.size < 4) return
                        eng.muted.add(ip)
                        Thread { try { snk.send(ip, BulbCommand(v[0], v[1], v[2], v[3], v.getOrElse(4) { 0 })) } catch (e: Exception) { Log.w(TAG, "debug send", e) } }.start()
                        Log.i(TAG, "debug send $ip $cmd")
                    }
                }
                // only senders holding DUMP (the adb shell) get through, not other apps
                registerReceiver(rx, IntentFilter("com.shreyas.wizsync.tv.DEBUG_SEND"), android.Manifest.permission.DUMP, null)
                cur.debugRx = rx
            }
            cur.engine = eng
            registerReceiver(screenOff, IntentFilter(Intent.ACTION_SCREEN_OFF))
            cur.receiverRegistered = true
            cur.loopThread = Thread({
                Log.i(TAG, "loop started")
                try {
                    eng.runLoop { cur.stopping || sleepTimerDue() }
                } finally {
                    Log.i(TAG, "loop stopped")
                    // the sleep timer ended the loop by itself: release the session like Stop would
                    if (!cur.stopping) {
                        App.settings.sleepAtMs = 0L
                        shutDown(cur, null)
                    }
                }
            }, "wizsync-loop").also { it.start() }
        } catch (e: Exception) {
            Log.e(TAG, "failed to start sync", e)
            s?.let { release(it) }
            val msg = e.message ?: e.javaClass.simpleName
            listeners.forEach { it(SyncState.Error(msg)) }
            leave()
        }
    }

    /**
     * Single exit path for [s]: on a background thread run [before] (if any), signal the loop to stop (its exit
     * rests the bulbs unless [before] latched them off), join it, release everything and stop the service.
     */
    private fun shutDown(s: Session, before: ((SyncEngine) -> Unit)?) {
        if (!s.shuttingDown.compareAndSet(false, true)) return
        App.settings.sleepAtMs = 0L // a sleep timer belongs to one sync session
        Thread({
            try {
                s.engine?.let { e -> before?.invoke(e) }
                s.stopping = true
                s.loopThread?.join()
            } catch (e: Exception) {
                Log.w(TAG, "shutdown", e)
            } finally {
                release(s)
                main.post { if (session == null && !waitingForWake) leave() }
            }
        }, "wizsync-shutdown").start()
    }

    /** Releases every resource of [s] exactly once; safe from any thread. */
    private fun release(s: Session) {
        if (!s.released.compareAndSet(false, true)) return
        s.stopping = true
        if (s.receiverRegistered) {
            s.receiverRegistered = false
            try { unregisterReceiver(screenOff) } catch (_: IllegalArgumentException) {}
        }
        s.debugRx?.let { try { unregisterReceiver(it) } catch (_: IllegalArgumentException) {} }
        try { s.source?.close() } catch (e: Exception) { Log.w(TAG, "source.close", e) }
        try { s.projection.stop() } catch (e: Exception) { Log.w(TAG, "projection.stop", e) }
        s.sink?.shutdown()
        if (session === s) session = null
    }

    /** One discovery broadcast, holding the Wi-Fi multicast lock for its duration (as Find bulbs does). */
    private fun discoverWithLock(): List<Discovered> {
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lock = wifi.createMulticastLock("wizsync-refind")
        try {
            lock.acquire()
            // Tuya bulbs are matched by device ID the same way WiZ bulbs are matched by MAC
            if (App.settings.bulbs.none { it.type == BulbType.TUYA }) return App.wiz.discover()
            var tuya = emptyList<Discovered>()
            val t = Thread { tuya = TuyaDiscovery.listen().map { Discovered(it.ip, it.devId) } }.also { it.start() }
            val wiz = App.wiz.discover()
            t.join()
            return wiz + tuya
        } finally {
            if (lock.isHeld) lock.release()
        }
    }

    private fun sleepTimerDue(): Boolean {
        val at = App.settings.sleepAtMs
        return at > 0 && System.currentTimeMillis() >= at
    }

    override fun onDestroy() {
        stopWaiting()
        session?.let { it.stopping = true; release(it) }
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun buildNotification(text: String = getString(R.string.notification_syncing)): Notification {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, getString(R.string.notification_channel_name), NotificationManager.IMPORTANCE_LOW)
            )
            return Notification.Builder(this, CHANNEL_ID)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_notification)
                .build()
        }
        @Suppress("DEPRECATION")
        return Notification.Builder(this)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_notification)
            .build()
    }

    companion object {
        const val ACTION_START = "com.shreyas.wizsync.tv.START"
        const val ACTION_STOP = "com.shreyas.wizsync.tv.STOP"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_DATA = "data"
        private const val CHANNEL_ID = "wizsync"
        private const val NOTIFICATION_ID = 1
        private const val TAG = "WIZSYNC"

        fun start(ctx: Context, resultCode: Int, data: Intent) {
            val i = Intent(ctx, SyncService::class.java).setAction(ACTION_START)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_DATA, data)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, SyncService::class.java).setAction(ACTION_STOP))
        }
    }
}
