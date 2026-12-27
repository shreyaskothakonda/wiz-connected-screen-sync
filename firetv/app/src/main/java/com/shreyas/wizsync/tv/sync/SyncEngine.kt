package com.shreyas.wizsync.tv.sync

import com.shreyas.wizsync.tv.store.Settings
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

sealed class SyncState {
    object Ready : SyncState()
    data class Syncing(val fps: Float, val color: BulbCommand) : SyncState()
    object PausedNoPicture : SyncState()
    data class Error(val message: String) : SyncState()
}

/**
 * The capture -> colour -> bulbs loop, free of Android APIs. Drive [tick] directly in tests, or [runLoop] in a service.
 * Port of Engine._loop in app/engine.py, plus black-picture fallback and bulb health checks.
 *
 * [refind] is called (on the loop thread, so it must not block) while a ticked bulb is unhealthy, at most every
 * [REFIND_EVERY_NS]; it is expected to look the bulbs up again and update their addresses in [settings].
 */
class SyncEngine(
    val source: FrameSource,
    val sink: BulbSink,
    val settings: Settings,
    val clock: () -> Long = System::nanoTime,
    val sleep: (Long) -> Unit = Thread::sleep,
    val refind: (() -> Unit)? = null,
    /** Corrects the red/blue-swapped video capture of some Fire TV models; null leaves frames as captured. */
    val videoGate: VideoSwapGate? = null,
    /** Whether this device's video capture swaps red and blue (self-test result), or null when unknown. */
    val deviceSwaps: () -> Boolean? = { null },
) {
    @Volatile var state: SyncState = SyncState.Ready
        private set(value) {
            field = value
            onState?.invoke(value)
        }
    @Volatile var onState: ((SyncState) -> Unit)? = null
    /** Debug-build measurement hook; null in normal use. */
    @Volatile var trace: Trace? = null

    private val unhealthySet: MutableSet<String> = ConcurrentHashMap.newKeySet()
    val unhealthy: Set<String> = unhealthySet

    /** IPs that must receive no sends (used while identifying a bulb). */
    val muted: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** One colour pipeline per screen zone in use; each bulb follows its own zone. */
    private val pipelines = HashMap<Zone, Pipeline>()
    private val lastCmdByZone = HashMap<Zone, BulbCommand>()
    private val lastSentByIp = HashMap<String, BulbCommand>()
    private var swapBuf = IntArray(0)
    private var fastMode = false
    /** Debug builds: a `files/instant` file whose [InstantTuning] overrides are re-read every second. */
    @Volatile var tuningFile: java.io.File? = null
    private var tuningReadNs = 0L
    private var tuningText: String? = null

    private fun reloadTuning(f: java.io.File) {
        val t = try { if (f.exists()) f.readText() else "" } catch (_: Exception) { return }
        if (t == tuningText) return
        tuningText = t
        InstantTuning.parse(t)
        trace?.note("tuning $InstantTuning")
    }
    /** When each bulb was last sent a colour, so a still picture is re-sent now and then (UDP can drop a packet). */
    private val lastSendNs = HashMap<String, Long>()
    private var shownCmd: BulbCommand? = null
    private var lastDriftNs = -1L
    private var previousEnabled: Set<String> = emptySet()

    private var blackSinceNs = -1L
    private var pausedAtNs = 0L
    private var fadeDone = false
    private var lastTickNs = 0L
    private val fadeFrom = HashMap<String, BulbCommand>()

    private val sendCounts = HashMap<String, Int>()
    private val missStreak = HashMap<String, Int>()
    private val lastPingNs = HashMap<String, Long>()
    private var lastRefindNs = -1L

    private var fpsWindowStartNs = -1L
    private var framesInWindow = 0
    private var fps = 0f

    /** Set by [applyOff]; once latched, ticks do nothing and [runLoop] does not rest the bulbs. */
    @Volatile private var off = false

    fun runLoop(stop: () -> Boolean) {
        try {
            state = SyncState.Syncing(0f, shownCmd ?: WARM_WHITE)
            var lastFrame: Frame? = null
            while (!stop()) {
                val preset = settings.effectivePreset()
                val fast = preset.id == Presets.INSTANT.id
                if (fast != fastMode) { fastMode = fast; sink.setFast(fast) }
                tuningFile?.let { f -> if (clock() - tuningReadNs > ONE_SECOND_NS) { tuningReadNs = clock(); reloadTuning(f) } }
                if (fast && InstantTuning.frameDriven) {
                    // Instant: work on each frame the moment it arrives (up to INSTANT_MAX_RATE), not on a timer;
                    // the timeout keeps re-sends and pings going on a still picture
                    lastFrame = source.awaitNewer(lastFrame, INSTANT_IDLE_MS)
                    val t0 = clock()
                    tick(t0)
                    val elapsedMs = (clock() - t0) / 1_000_000
                    val minMs = 1000L / InstantTuning.maxRate
                    if (minMs > elapsedMs) sleep(minMs - elapsedMs)
                } else {
                    val t0 = clock()
                    tick(t0)
                    val elapsedMs = (clock() - t0) / 1_000_000
                    val periodMs = (1000f / preset.rate).toLong()
                    if (periodMs > elapsedMs) sleep(periodMs - elapsedMs)
                }
            }
        } finally {
            applyResting()
            state = SyncState.Ready
        }
    }

    /** Applies the stop action (warm white, off, or leave alone) to every enabled, unmuted bulb. Does not change [state]. */
    @Synchronized
    fun applyResting() {
        if (off) return
        when (settings.stopAction) {
            StopAction.WARM -> for (ip in enabledIps()) if (ip !in muted) sendTo(ip, WARM_WHITE)
            StopAction.OFF -> for (ip in enabledIps()) if (ip !in muted) sink.setState(ip, false)
            StopAction.LEAVE -> Unit
        }
    }

    /**
     * Call when something outside the engine has changed this bulb's colour (e.g. Identify) so the next tick
     * re-sends the sync colour.
     */
    @Synchronized
    fun forget(ip: String) {
        lastSentByIp.remove(ip)
        lastSendNs.remove(ip)
    }

    /**
     * Hands a bulb back after something outside the engine (Identify) changed its colour: off if the engine has
     * latched off, warm white when no sync colour will follow (not syncing, bulb unticked, nothing sent yet), otherwise the
     * next tick re-sends the sync colour.
     */
    @Synchronized
    fun restore(ip: String) {
        when {
            off -> sink.setState(ip, false)
            state !is SyncState.Syncing || ip !in enabledIps() || zoneOf(ip)?.let { lastCmdByZone[it] } == null ->
                sendTo(ip, WARM_WHITE)
            else -> forget(ip)
        }
    }

    /** Turns every enabled bulb off, muted or not, and latches: later ticks and the loop's exit send nothing. */
    @Synchronized
    fun applyOff() {
        off = true
        for (ip in enabledIps()) sink.setState(ip, false)
    }

    @Synchronized
    fun tick(nowNs: Long) {
        if (off) return
        val captured = source.latest() ?: return
        val frame = if (videoGate?.shouldSwap(settings.videoFix, deviceSwaps(), nowNs, captured) == true) {
            VideoSwapGate.swapped(captured, swapBuf.takeIf { it.size == captured.px.size } ?: IntArray(captured.px.size).also { swapBuf = it })
        } else captured
        lastTickNs = nowNs
        val preset = settings.effectivePreset().let {
            if (it.id == Presets.INSTANT.id && InstantTuning.leadMs != it.leadMs) it.copy(leadMs = InstantTuning.leadMs) else it
        }
        val bulbs = settings.enabledBulbs()
        val enabled = bulbs.map { it.ip }
        restDisabled(enabled)
        countFrame(nowNs)
        val tr = trace
        tr?.frame(nowNs, frame)

        // Protected apps capture as pure black for minutes; a dark film scene or a fade to black is not that, so only
        // an (almost) pixel-perfect black that lasts NO_PICTURE_HOLD_NS counts. Until then the pipeline keeps
        // following the picture, which dims the bulbs right down on a black scene.
        if (ColorMath.isNoPicture(frame)) {
            if (blackSinceNs < 0) blackSinceNs = nowNs
            if (state == SyncState.PausedNoPicture) {
                fadeToResting(enabled, nowNs)
                pingIfDue(enabled, nowNs)
                return
            }
            if (nowNs - blackSinceNs >= NO_PICTURE_HOLD_NS) {
                enterPaused(enabled, nowNs)
                return
            }
        } else {
            blackSinceNs = -1L
        }

        // bars are trimmed once for the whole picture, then each zone is cut from what is left (as app/engine.py does)
        val picture = if (preset.ignoreBlackBars) ColorMath.cropBlackBars(frame) else frame
        val brightness = settings.brightnessFor(preset.id)
        val zones = bulbs.map { it.zone }.distinct()
        pipelines.keys.retainAll(zones.toSet())
        val fresh = HashMap<Zone, BulbCommand>()
        for (zone in zones) {
            val pipe = pipelines.getOrPut(zone) { Pipeline(clock) }
            val crop = ColorMath.zoneCrop(picture, zone)
            val cmd = pipe.step(crop, preset, brightness, cropBars = false)
            tr?.zone(nowNs, zone, crop, cmd ?: lastCmdByZone[zone])
            if (cmd != null) {
                fresh[zone] = cmd
                lastCmdByZone[zone] = cmd
            }
        }
        var firstSend = true
        for (b in bulbs) {
            if (b.ip in muted) continue
            // the pipeline's dead-band only knows its own history; re-sync any bulb that shows something else, and
            // re-send a still colour every second: a lost packet after a cut would otherwise leave the old colour on
            val due = nowNs - (lastSendNs[b.ip] ?: nowNs) >= RESEND_EVERY_NS
            val toSend = fresh[b.zone] ?: lastCmdByZone[b.zone]?.takeIf { due || lastSentByIp[b.ip] != it }
            if (toSend != null) {
                if (tr != null && firstSend) { tr.latency(captured.shownNs, captured.arrivedNs, nowNs, clock()); firstSend = false }
                sendTo(b.ip, toSend)
                if (tr != null && fresh[b.zone] != null) tr.sent(b.ip, clock())
            }
        }
        pingIfDue(enabled, nowNs)
        shownCmd = lastCmdByZone[Zone.FULL] ?: zones.firstNotNullOfOrNull { lastCmdByZone[it] } ?: shownCmd
        val shown = shownCmd ?: WARM_WHITE
        val current = state
        if (current !is SyncState.Syncing || current.fps != fps || current.color != shown) {
            state = SyncState.Syncing(fps, shown)
        }
    }

    private fun enabledIps(): List<String> = settings.enabledBulbs().map { it.ip }

    private fun zoneOf(ip: String): Zone? = settings.enabledBulbs().firstOrNull { it.ip == ip }?.zone

    /** A bulb that was ticked last time and is not now gets one [WARM_WHITE]. */
    private fun restDisabled(enabled: List<String>) {
        val now = enabled.toSet()
        for (ip in previousEnabled - now) {
            // an unhealthy address is skipped: the bulb is not there (it may have moved and another device may be)
            if (ip !in muted && ip !in unhealthySet) sink.send(ip, WARM_WHITE)
            lastSentByIp.remove(ip)
            lastSendNs.remove(ip)
            unhealthySet.remove(ip)
            missStreak.remove(ip)
            sendCounts.remove(ip)
            lastPingNs.remove(ip)
        }
        previousEnabled = now
    }

    private fun countFrame(nowNs: Long) {
        if (fpsWindowStartNs < 0) fpsWindowStartNs = nowNs
        framesInWindow++
        val elapsed = nowNs - fpsWindowStartNs
        if (elapsed >= ONE_SECOND_NS) {
            fps = framesInWindow * 1e9f / elapsed
            framesInWindow = 0
            fpsWindowStartNs = nowNs
        }
    }

    private fun enterPaused(enabled: List<String>, nowNs: Long) {
        pausedAtNs = nowNs
        fadeDone = false
        fadeFrom.clear()
        fadeFrom.putAll(lastSentByIp)
        for (ip in enabled) lastPingNs[ip] = nowNs
        lastDriftNs = -1L
        state = SyncState.PausedNoPicture
    }

    /**
     * What the bulbs show while the picture stays black (the black action): a fixed colour, the drift colour at
     * [nowNs], or null for "keep the last colour".
     */
    private fun blackTarget(nowNs: Long): BulbCommand? {
        val action = settings.blackAction
        return action.fixed ?: if (action == BlackAction.DRIFT) driftColour(nowNs) else null
    }

    /**
     * At most one interpolated command per tick toward the black-action colour over [FADE_NS], then exactly that
     * colour, then silence; the drift keeps moving afterwards with one update every [DRIFT_EVERY_NS].
     * "Keep the last colour" sends nothing at all.
     */
    private fun fadeToResting(enabled: List<String>, nowNs: Long) {
        val action = settings.blackAction
        if (fadeDone) {
            if (action == BlackAction.DRIFT && nowNs - lastDriftNs >= DRIFT_EVERY_NS) {
                lastDriftNs = nowNs
                val c = driftColour(nowNs)
                for (ip in enabled) if (ip !in muted) sendTo(ip, c)
            }
            return
        }
        val target = blackTarget(nowNs)
        if (target == null) {
            fadeDone = true
            return
        }
        val f = minOf(1f, (nowNs - pausedAtNs).toFloat() / FADE_NS)
        for (ip in enabled) {
            if (ip in muted) continue
            val from = fadeFrom[ip]
            if (from == null) {
                if (ip !in lastSentByIp) sendTo(ip, target) // nothing to fade from: rest once
            } else if (f > 0f) {
                sendTo(ip, if (f >= 1f) target else lerp(from, target, f))
            }
        }
        if (f >= 1f) {
            fadeDone = true
            lastDriftNs = nowNs
        }
    }

    private fun lerp(a: BulbCommand, b: BulbCommand, f: Float) = BulbCommand(
        r = (a.r + (b.r - a.r) * f).roundToInt(),
        g = (a.g + (b.g - a.g) * f).roundToInt(),
        b = (a.b + (b.b - a.b) * f).roundToInt(),
        dimming = (a.dimming + (b.dimming - a.dimming) * f).roundToInt(),
        kelvin = if (f < 0.5f) a.kelvin else b.kelvin, // white and colour can't blend; switch halfway
    )

    /** Pings any bulb not pinged for [PING_EVERY_NS], whatever the send count. */
    private fun pingIfDue(enabled: List<String>, nowNs: Long) {
        for (ip in enabled) {
            if (nowNs - lastPingNs.getOrPut(ip) { nowNs } >= PING_EVERY_NS) {
                lastPingNs[ip] = nowNs
                recordPing(ip)
            }
        }
        refindIfDue(enabled, nowNs)
    }

    /** While a ticked bulb is unhealthy, asks for a re-find straight away and then every [REFIND_EVERY_NS]. */
    private fun refindIfDue(enabled: List<String>, nowNs: Long) {
        val hook = refind ?: return
        if (enabled.none { it in unhealthySet }) return
        if (lastRefindNs >= 0 && nowNs - lastRefindNs < REFIND_EVERY_NS) return
        lastRefindNs = nowNs
        hook()
    }

    private fun sendTo(ip: String, cmd: BulbCommand) {
        sink.send(ip, cmd)
        lastSentByIp[ip] = cmd
        lastSendNs[ip] = lastTickNs
        val n = (sendCounts[ip] ?: 0) + 1
        sendCounts[ip] = n
        if (n % PING_EVERY_SENDS == 0) {
            lastPingNs[ip] = lastTickNs
            recordPing(ip)
        }
    }

    /** Two consecutive misses mark the bulb unhealthy; any reply clears it. */
    private fun recordPing(ip: String) {
        if (sink.ping(ip)) {
            missStreak[ip] = 0
            unhealthySet.remove(ip)
        } else {
            val misses = (missStreak[ip] ?: 0) + 1
            missStreak[ip] = misses
            if (misses >= 2) unhealthySet.add(ip)
        }
    }

    private companion object {
        const val ONE_SECOND_NS = 1_000_000_000L
        const val RESEND_EVERY_NS = ONE_SECOND_NS
        /** With no new frame (a still picture), Instant still ticks this often for re-sends and pings. */
        const val INSTANT_IDLE_MS = 100L
        const val NO_PICTURE_HOLD_NS = 5 * ONE_SECOND_NS
        const val PING_EVERY_NS = 3_000_000_000L
        const val FADE_NS = 500_000_000f
        const val PING_EVERY_SENDS = 60
        const val REFIND_EVERY_NS = 10_000_000_000L
        const val DRIFT_EVERY_NS = 250_000_000L
    }
}
