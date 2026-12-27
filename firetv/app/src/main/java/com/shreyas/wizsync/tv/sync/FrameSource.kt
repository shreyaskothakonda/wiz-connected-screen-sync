package com.shreyas.wizsync.tv.sync

/** Supplies screen frames to the engine. */
interface FrameSource {
    /** Non-blocking: the newest frame, or null when none is available yet. */
    fun latest(): Frame?

    /**
     * Blocks until a frame newer than [after] has arrived or [timeoutMs] passed, and returns the newest one (or null).
     * Sources that cannot signal new frames just wait out the timeout.
     */
    fun awaitNewer(after: Frame?, timeoutMs: Long): Frame? {
        if (timeoutMs > 0) Thread.sleep(timeoutMs)
        return latest()
    }
}
