package com.shreyas.wizsync.tv.ui

import com.shreyas.wizsync.tv.App
import com.shreyas.wizsync.tv.sync.BulbCommand
import com.shreyas.wizsync.tv.sync.BulbRouter
import com.shreyas.wizsync.tv.sync.BulbSink
import com.shreyas.wizsync.tv.sync.PlacementGradient
import com.shreyas.wizsync.tv.sync.SyncEngine
import com.shreyas.wizsync.tv.sync.WARM_WHITE
import com.shreyas.wizsync.tv.sync.Zone
import com.shreyas.wizsync.tv.tuya.TuyaSink
import com.shreyas.wizsync.tv.wiz.WizSink
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * Drives one bulb while it is placed on the screen map: two blinks so you can see which lamp it is, then the
 * [PlacementGradient] colour under its box on every move. Sync is kept off that bulb meanwhile; [stop] hands it back.
 */
class PlacementPreview(private val ip: String, private val engine: SyncEngine?, private val aspect: Float) {
    private val ownSink: BulbRouter? = if (engine == null) BulbRouter(App.settings, WizSink(App.wiz), TuyaSink()) else null
    private val sink: BulbSink = engine?.sink ?: ownSink!!
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "wizsync-place").apply { isDaemon = true } }
    private val pending = AtomicReference<BulbCommand?>(null) // only the newest colour is sent
    @Volatile private var stopped = false

    fun start(zone: Zone) {
        engine?.muted?.add(ip)
        val cmd = PlacementGradient.commandFor(zone, aspect)
        worker.execute {
            repeat(2) { trySend(BLINK_DIM); Thread.sleep(BLINK_MS); trySend(cmd); Thread.sleep(BLINK_MS) }
        }
    }

    fun show(zone: Zone) {
        if (stopped) return
        pending.set(PlacementGradient.commandFor(zone, aspect))
        worker.execute { pending.getAndSet(null)?.let(::trySend) }
    }

    fun stop() {
        if (stopped) return
        stopped = true
        worker.execute {
            if (engine != null) {
                engine.muted.remove(ip)
                try { engine.restore(ip) } catch (_: Exception) { }
            } else {
                trySend(WARM_WHITE)
                Thread.sleep(SETTLE_MS) // let the last send go out before closing the connections
                ownSink?.shutdown()
            }
        }
        worker.shutdown()
    }

    private fun trySend(c: BulbCommand) { try { sink.send(ip, c) } catch (_: Exception) { } }

    private companion object {
        val BLINK_DIM = BulbCommand(255, 255, 255, 1, kelvin = 4000)
        const val BLINK_MS = 350L
        const val SETTLE_MS = 1500L
    }
}
