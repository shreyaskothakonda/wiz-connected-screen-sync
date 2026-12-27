package com.shreyas.wizsync.tv.sync

import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Measurement aid for debug builds, switched on by a `trace` file in the app's files folder (create it with
 * `adb shell run-as <app> touch files/trace`). Logs what each zone computed and keeps every [FRAME_EVERY]th captured
 * frame in files/frames.bin (records: tick time ns, width, height, then the pixels) so they can be replayed offline.
 */
class Trace(private val log: (String) -> Unit, dir: File) {
    private val out = FileOutputStream(File(dir, "frames.bin"), true).buffered()
    private var n = 0

    fun frame(nowNs: Long, f: Frame) {
        if (n++ % FRAME_EVERY != 0) return
        val b = ByteBuffer.allocate(16 + f.px.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        b.putLong(nowNs); b.putInt(f.width); b.putInt(f.height)
        for (p in f.px) b.putInt(p)
        out.write(b.array()); out.flush()
        val a = ColorMath.average(f)
        log("T $nowNs frame avg=${a[0].toInt()},${a[1].toInt()},${a[2].toInt()}")
    }

    fun zone(nowNs: Long, zone: Zone, crop: Frame, cmd: BulbCommand?) {
        if ((n - 1) % FRAME_EVERY != 0) return
        val a = ColorMath.average(crop)
        log("T $nowNs zone=${zone.id} avg=${a[0].toInt()},${a[1].toInt()},${a[2].toInt()} cmd=" +
            (cmd?.let { "${it.r},${it.g},${it.b},${it.dimming},${it.kelvin}" } ?: "none"))
    }

    /** Per tick, every tick: when the frame was composed, reached the app, the tick started and the commands were ready. */
    fun latency(shownNs: Long, arrivedNs: Long, tickNs: Long, doneNs: Long) = log("L $shownNs $arrivedNs $tickNs $doneNs")

    fun note(text: String) = log("N $text")

    /** A command handed to a bulb's sender. */
    fun sent(ip: String, ns: Long) = log("S $ip $ns")

    fun close() = try { out.close() } catch (_: Exception) { }

    private companion object { const val FRAME_EVERY = 4 }
}
