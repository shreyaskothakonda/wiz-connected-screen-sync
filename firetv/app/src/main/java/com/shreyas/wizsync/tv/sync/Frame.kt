package com.shreyas.wizsync.tv.sync

/**
 * A captured video frame: [px] holds packed 0xRRGGBB pixels, row-major, so pixel (x, y) is `px[y * width + x]`.
 * [shownNs] is when the system composed it (System.nanoTime base, 0 when unknown), [arrivedNs] when the app had it.
 */
class Frame(val width: Int, val height: Int, val px: IntArray, val shownNs: Long = 0L, val arrivedNs: Long = 0L)
