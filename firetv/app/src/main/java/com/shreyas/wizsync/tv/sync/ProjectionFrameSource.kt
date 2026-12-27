package com.shreyas.wizsync.tv.sync

import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import java.io.Closeable

/**
 * Mirrors the screen into a tiny [ImageReader] and decodes each image into a [Frame] on a private thread.
 * [callback] is registered on [projection] (delivered on the main looper) before the display is created.
 * [close] releases the display, reader and thread and unregisters [callback]; it does not stop the projection.
 */
class ProjectionFrameSource(
    private val projection: MediaProjection,
    private val callback: MediaProjection.Callback,
    private val width: Int = 96,
    private val height: Int = 54,
    /** Size, pixel format and flags of the mirror itself; frames are sampled down to [width] x [height]. */
    private val capture: CaptureConfig = CaptureConfig(width, height),
) : FrameSource, Closeable {

    @Volatile private var latest: Frame? = null
    private val buffers = Array(3) { IntArray(width * height) } // three, so a frame the engine is reading is not overwritten
    private val cw = capture.width
    private val ch = capture.height
    private var next = 0

    private val thread = HandlerThread("wizsync-capture").also { it.start() }
    private val reader: ImageReader = ImageReader.newInstance(cw, ch, capture.format, 2)
    private var display: VirtualDisplay? = null
    private var closed = false

    init {
        try {
            reader.setOnImageAvailableListener({ r -> onImage(r) }, Handler(thread.looper))
            projection.registerCallback(callback, Handler(Looper.getMainLooper()))
            display = projection.createVirtualDisplay(
                "wizsync", cw, ch, capture.dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR or capture.flags,
                reader.surface, null, null,
            )
            if (display == null) throw IllegalStateException("createVirtualDisplay returned null")
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    override fun latest(): Frame? = latest

    private val signal = Object()

    override fun awaitNewer(after: Frame?, timeoutMs: Long): Frame? {
        synchronized(signal) {
            if (latest === after && timeoutMs > 0) signal.wait(timeoutMs)
        }
        return latest
    }

    private fun onImage(r: ImageReader) {
        val image = try {
            r.acquireLatestImage()
        } catch (e: IllegalStateException) {
            null // reader closed or too many images held
        } ?: return
        try {
            val plane = image.planes[0]
            val into = buffers[next]
            next = (next + 1) % buffers.size
            val f = if (cw == width && ch == height && capture.format != PixelFormat.RGB_565) RgbaDecoder.decode(plane.buffer, width, height, plane.rowStride, plane.pixelStride, into)
            else RgbaDecoder.sample(plane.buffer, cw, ch, plane.rowStride, plane.pixelStride, capture.format == PixelFormat.RGB_565, width, height, into)
            // image.timestamp is when the frame was composed, on the same clock as System.nanoTime
            latest = Frame(f.width, f.height, f.px, shownNs = image.timestamp, arrivedNs = System.nanoTime())
            synchronized(signal) { signal.notifyAll() }
        } finally {
            image.close()
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        projection.unregisterCallback(callback)
        display?.release()
        reader.setOnImageAvailableListener(null, null)
        thread.quitSafely()
        if (Thread.currentThread() !== thread) thread.join(500)
        reader.close()
    }
}

/** How the screen is mirrored for capture (debug experiments; the default is the plain 96x54 RGBA mirror). */
data class CaptureConfig(
    val width: Int,
    val height: Int,
    val format: Int = PixelFormat.RGBA_8888,
    val dpi: Int = 160,
    val flags: Int = 0,
) {
    companion object {
        /** "W H [format] [dpi] [flags]", e.g. "1920 1080 1 320 0". */
        fun parse(text: String, fallback: CaptureConfig): CaptureConfig {
            val v = text.trim().split(Regex("\\s+")).mapNotNull { it.toIntOrNull() }
            if (v.size < 2) return fallback
            return CaptureConfig(v[0], v[1], v.getOrElse(2) { fallback.format }, v.getOrElse(3) { fallback.dpi }, v.getOrElse(4) { 0 })
        }
    }
}
