package com.shreyas.wizsync.tv.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.widget.TextView
import com.shreyas.wizsync.tv.tuya.TuyaDiscovery
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import com.shreyas.wizsync.tv.App
import com.shreyas.wizsync.tv.R
import com.shreyas.wizsync.tv.databinding.ActivityMainBinding
import com.shreyas.wizsync.tv.store.Bulb
import com.shreyas.wizsync.tv.sync.Presets
import com.shreyas.wizsync.tv.sync.SyncService
import com.shreyas.wizsync.tv.sync.SyncState
import com.shreyas.wizsync.tv.wiz.Discovered

class MainActivity : AppCompatActivity() {

    private lateinit var ui: ActivityMainBinding
    private val vm = MainViewModel(App.settings)
    private val adapter = BulbAdapter(
        onToggle = { b ->
            App.settings.setEnabled(b.mac, b.enabled)
            notice = null
            render()
        },
        onMenu = { b -> menu.show(b) },
    )
    private val menu = BulbMenuDialog(this, App.settings, { binder?.engine }, { refreshBulbs() })
    private val settingsDialog = SettingsDialog(this, App.settings) { renderPreset() }

    /** Set when the app was opened to resume syncing (TV woke up, or boot): start as soon as possible. */
    private var autostart = false
    private val main = Handler(Looper.getMainLooper())

    private var binder: SyncService.LocalBinder? = null
    private var state: SyncState = SyncState.Ready
    private var notice: String? = null
    private var discovering = false
    private var unhealthyIps: Set<String> = emptySet()
    private var shownBulbs: List<Bulb> = emptyList()

    private val running: Boolean get() = state is SyncState.Syncing || state is SyncState.PausedNoPicture

    private var probing = false

    private val listener: (SyncState) -> Unit = { s ->
        if (s != state) notice = null
        state = s
        render()
        if (s is SyncState.Syncing) maybeProbeVideo()
    }

    /** Runs the video-capture self-test once per Fire OS build, the first time sync is running with the app open. */
    private fun maybeProbeVideo() {
        val fp = android.os.Build.FINGERPRINT
        if (probing || App.settings.videoSwapFor(fp) != null || App.settings.videoFix != com.shreyas.wizsync.tv.sync.VideoFix.AUTO) return
        val engine = binder?.engine ?: return
        probing = true
        VideoProbeDialog.run(this, { engine.source.latest() }) { result ->
            if (result != null) App.settings.setVideoSwap(fp, result)
            android.util.Log.i("WIZSYNC", "video probe: ${result ?: "unclear"}")
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val b = service as SyncService.LocalBinder
            binder = b
            b.addListener(listener)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            binder = null
            listener(SyncState.Ready)
        }
    }

    /** Once a second while visible: refresh the warning badges (unhealthy bulbs change independently of state events). */
    private val poll = object : Runnable {
        override fun run() {
            val unhealthy = binder?.engine?.unhealthy?.toSet() ?: emptySet()
            // the sync service corrects a bulb's address by itself when it moves; show the corrected list
            if (App.settings.bulbs != shownBulbs) refreshBulbs()
            adapter.setUnhealthy(unhealthy)
            if (unhealthy != unhealthyIps) {
                unhealthyIps = unhealthy
            }
            render() // also counts the sleep timer down
            main.postDelayed(this, POLL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ui = ActivityMainBinding.inflate(layoutInflater)
        setContentView(ui.root)

        ui.bulbList.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        ui.bulbList.itemAnimator = null
        ui.bulbList.adapter = adapter

        buildPresetChips()
        ui.findBulbs.setOnClickListener { findBulbs() }
        ui.intensity.setOnClickListener {
            App.settings.setIntensity(App.settings.intensity.next())
            renderPreset()
        }
        ui.sleepTimer.setOnClickListener { cycleSleepTimer() }
        ui.settings.setOnClickListener { settingsDialog.show() }
        ui.startStop.setOnClickListener { onStartStop() }
        ui.brightnessRow.setOnKeyListener { _, keyCode, event ->
            // Only fires while the row has focus, so LEFT/RIGHT elsewhere keep moving focus.
            val delta = when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> -1
                KeyEvent.KEYCODE_DPAD_RIGHT -> 1
                else -> 0
            }
            if (delta != 0 && event.action == KeyEvent.ACTION_DOWN) {
                vm.adjustBrightness(delta)
                renderPreset()
            }
            delta != 0
        }

        refreshBulbs()
        renderPreset()
        render()
        ui.root.post { focusDefault() }
        handleAutostart(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleAutostart(intent)
    }

    private fun handleAutostart(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_AUTOSTART, false) != true) return
        intent.removeExtra(EXTRA_AUTOSTART)
        autostart = true
        // give the service a moment to bind so a sync that is somehow still running is not started twice
        main.postDelayed({ if (!running && vm.canStart) onStartStop() else autostart = false }, AUTOSTART_DELAY_MS)
    }

    override fun onStart() {
        super.onStart()
        bindService(Intent(this, SyncService::class.java), connection, Context.BIND_AUTO_CREATE)
        main.postDelayed(poll, POLL_MS)
    }

    override fun onStop() {
        main.removeCallbacks(poll)
        binder?.removeListener(listener)
        binder = null
        unbindService(connection)
        state = SyncState.Ready
        render()
        super.onStop()
    }

    // ---- rendering --------------------------------------------------------------------------------------

    private fun render() {
        ui.status.text = notice ?: unresponsiveText() ?: needsKeyText() ?: (vm.statusText(state) + sleepSuffix())
        ui.sleepTimer.text = sleepMinutesLeft()?.let { getString(R.string.sleep_format, it) } ?: getString(R.string.sleep_off)
        ui.startStop.text = vm.startLabel(state)
        val startEnabled = vm.canStart || running
        ui.startStop.isEnabled = startEnabled
        ui.startStop.alpha = if (startEnabled) 1f else DIMMED
        if (!startEnabled && ui.startStop.hasFocus()) ui.findBulbs.requestFocus()
        val color = (state as? SyncState.Syncing)?.color
        val argb = if (color != null) {
            0xFF000000.toInt() or (color.r shl 16) or (color.g shl 8) or color.b
        } else {
            ContextCompat.getColor(this, R.color.wiz_border)
        }
        (ui.swatch.background.mutate() as GradientDrawable).setColor(argb)
    }

    /** Minutes left on the sleep timer (rounded up), or null when it is off. */
    private fun sleepMinutesLeft(): Int? {
        val at = App.settings.sleepAtMs
        if (at <= 0) return null
        val left = at - System.currentTimeMillis()
        if (left <= 0) return null
        return ((left + 59_999) / 60_000).toInt()
    }

    private fun sleepSuffix(): String =
        if (running) sleepMinutesLeft()?.let { getString(R.string.status_sleep_suffix, it) } ?: "" else ""

    /** When idle and a found Wipro bulb still has no key, says so (it cannot be ticked until it has one). */
    private fun needsKeyText(): String? {
        if (running) return null
        val b = App.settings.bulbs.firstOrNull { it.needsKey } ?: return null
        return getString(R.string.status_bulbs_need_key, b.name)
    }

    /** Off -> 30 -> 60 -> 90 min -> Off. A new choice always counts from now. */
    private fun cycleSleepTimer() {
        val next = when (sleepMinutesLeft()) {
            null -> 30
            in 1..30 -> 60
            in 31..60 -> 90
            else -> 0
        }
        App.settings.sleepAtMs = if (next == 0) 0L else System.currentTimeMillis() + next * 60_000L
        render()
    }

    /** While syncing, names the first bulb the engine reports as not responding. */
    private fun unresponsiveText(): String? {
        if (!running) return null
        val ip = unhealthyIps.firstOrNull() ?: return null
        val name = App.settings.bulbs.firstOrNull { it.ip == ip }?.name ?: ip
        return getString(R.string.status_bulb_unresponsive, name)
    }

    private fun renderPreset() {
        val preset = Presets.byId(App.settings.presetId)
        for (i in 0 until ui.presetRow.childCount) {
            val chip = ui.presetRow.getChildAt(i)
            chip.isSelected = chip.tag == preset.id
        }
        ui.presetDesc.setText(descriptionFor(preset.id))
        ui.intensity.text = getString(R.string.intensity_format, App.settings.intensity.label)
        ui.brightnessTitle.text = vm.brightnessTitle()
        ui.brightnessValue.text = getString(R.string.percent_format, vm.brightnessPercent())
        ui.brightnessFill.pivotX = 0f
        ui.brightnessFill.scaleX = vm.brightnessPercent() / 100f
    }

    private fun refreshBulbs() {
        val bulbs = App.settings.bulbs
        shownBulbs = bulbs
        adapter.submit(bulbs, binder?.engine?.unhealthy ?: emptySet())
        ui.noBulbs.visibility = if (bulbs.isEmpty()) View.VISIBLE else View.GONE
        buildGroupChips()
        render()
        ui.root.post { if (currentFocus == null) focusDefault() }
    }

    /** Start when there is something to sync, otherwise Find bulbs. */
    private fun focusDefault() {
        (if (vm.canStart) ui.startStop else ui.findBulbs).requestFocus()
    }

    private fun descriptionFor(id: String): Int = when (id) {
        Presets.INSTANT.id -> R.string.preset_desc_instant
        Presets.MOVIE.id -> R.string.preset_desc_movie
        Presets.GAMING.id -> R.string.preset_desc_gaming
        Presets.AMBIENT.id -> R.string.preset_desc_ambient
        Presets.PARTY.id -> R.string.preset_desc_party
        else -> throw IllegalArgumentException("No description for preset $id")
    }

    /** One chip per group, ticked-looking when every bulb in it is ticked; Select toggles the whole group. */
    private fun buildGroupChips() {
        val groups = App.settings.groups()
        val focusedGroup = (currentFocus?.tag as? String)?.removePrefix(GROUP_TAG)
            ?.takeIf { currentFocus?.parent == ui.groupRow }
        ui.groupRow.removeAllViews()
        for (g in groups) {
            val chip = LayoutInflater.from(this).inflate(R.layout.item_chip, ui.groupRow, false) as TextView
            chip.text = g
            chip.tag = GROUP_TAG + g
            chip.isSelected = App.settings.bulbs.filter { it.group == g }.all { it.enabled }
            chip.setOnClickListener {
                App.settings.toggleGroup(g)
                notice = null
                refreshBulbs()
            }
            ui.groupRow.addView(chip)
            if (g == focusedGroup) chip.post { chip.requestFocus() }
        }
    }

    private fun buildPresetChips() {
        for (preset in Presets.ALL) {
            val chip = LayoutInflater.from(this).inflate(R.layout.item_chip, ui.presetRow, false) as TextView
            chip.text = preset.label
            chip.tag = preset.id
            chip.setOnClickListener {
                App.settings.setPreset(preset.id)
                renderPreset()
            }
            ui.presetRow.addView(chip)
        }
    }

    // ---- actions ----------------------------------------------------------------------------------------

    private fun onStartStop() {
        if (running) {
            SyncService.stop(this)
        } else if (vm.canStart) {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            @Suppress("DEPRECATION")
            startActivityForResult(mpm.createScreenCaptureIntent(), REQUEST_CAPTURE)
        } else {
            notice = null
            render()
        }
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_CAPTURE) return
        if (resultCode == RESULT_OK && data != null) {
            notice = null
            SyncService.start(this, resultCode, data)
            // resumed on wake: get out of the way so the TV shows what the user was watching
            if (autostart) moveTaskToBack(true)
        } else {
            notice = getString(R.string.status_capture_needed)
        }
        autostart = false
        render()
    }

    private fun findBulbs() {
        if (discovering) return
        discovering = true
        notice = getString(R.string.status_searching)
        render()
        val app = applicationContext
        Thread({
            val wifi = app.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val lock = wifi.createMulticastLock("wizsync")
            val found: List<Discovered>? = try {
                lock.acquire()
                // Tuya bulbs announce themselves every few seconds; listen while WiZ is asked directly
                var tuya = emptyList<com.shreyas.wizsync.tv.store.TuyaFound>()
                val tuyaThread = Thread { tuya = TuyaDiscovery.listen() }.also { it.start() }
                val wiz = App.wiz.discover()
                App.settings.upsertFromDiscovery(wiz)
                tuyaThread.join()
                App.settings.upsertTuya(tuya)
                wiz + tuya.map { Discovered(it.ip, it.devId) }
            } catch (_: Exception) {
                null
            } finally {
                if (lock.isHeld) lock.release()
            }
            runOnUiThread {
                discovering = false
                if (isDestroyed) return@runOnUiThread
                notice = if (found == null) {
                    getString(R.string.status_search_failed)
                } else if (found.isEmpty()) {
                    getString(R.string.status_no_bulbs_found)
                } else {
                    resources.getQuantityString(R.plurals.status_found_bulbs, found.size, found.size)
                }
                refreshBulbs()
            }
        }, "wizsync-discover").start()
    }

    companion object {
        private const val EXTRA_AUTOSTART = "autostart"
        private const val AUTOSTART_DELAY_MS = 600L
        private const val GROUP_TAG = "group:"

        /** Opens the app and starts syncing straight away (asks for capture first, as every Start does). */
        fun autostartIntent(ctx: Context): Intent = Intent(ctx, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(EXTRA_AUTOSTART, true)

        private const val REQUEST_CAPTURE = 1
        private const val POLL_MS = 1000L
        private const val DIMMED = 0.5f
    }
}
