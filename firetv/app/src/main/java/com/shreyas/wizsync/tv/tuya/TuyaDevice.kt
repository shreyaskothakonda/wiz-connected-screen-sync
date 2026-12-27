package com.shreyas.wizsync.tv.tuya

import android.util.Log
import com.shreyas.wizsync.tv.sync.InstantTuning
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * One Wipro/Tuya bulb over its persistent TCP connection (port 6668).
 *
 * Like TuyaBulb in app/bulb.py: a worker thread owns the socket and always sends the *latest* pending command, so a
 * slow bulb drops stale frames instead of stalling the sync loop. A reader thread consumes the bulb's replies; a bulb
 * that stops replying, or a connection that fails, shows as unhealthy and is reconnected on the next command.
 */
class TuyaDevice(
    val devId: String,
    @Volatile var ip: String,
    private val localKey: ByteArray,
    val version: String,
) {
    private sealed class Cmd {
        data class Colour(val r: Int, val g: Int, val b: Int, val dimming: Int) : Cmd()
        data class White(val kelvin: Int, val dimming: Int) : Cmd()
        data class Power(val on: Boolean) : Cmd()
    }

    private val lock = Object()
    private var pending: Cmd? = null
    @Volatile private var closed = false

    private var socket: Socket? = null
    private var out: OutputStream? = null
    private var sessionKey: ByteArray? = null
    private var seqno = 1

    @Volatile private var lastTxNs = 0L
    @Volatile private var lastRxNs = 0L
    @Volatile private var lastSendNs = 0L
    private var lastMode: String? = null
    private var lastCmd: Cmd? = null

    /** Last connection or protocol error, or null while things work. */
    @Volatile var error: String? = null
        private set

    private val worker = Thread(::run, "tuya-$devId").apply { isDaemon = true; start() }

    fun colour(r: Int, g: Int, b: Int, dimming: Int) = post(Cmd.Colour(r, g, b, dimming))

    fun white(kelvin: Int, dimming: Int) = post(Cmd.White(kelvin, dimming))

    fun power(on: Boolean) = post(Cmd.Power(on))

    /** False after a connection error, or when the bulb has not answered anything for a while after a command. */
    val healthy: Boolean
        get() {
            if (error != null) return false
            val tx = lastTxNs
            return tx == 0L || lastRxNs >= tx || System.nanoTime() - tx < REPLY_GRACE_NS
        }

    private fun post(c: Cmd) {
        synchronized(lock) {
            pending = c
            lock.notifyAll()
        }
    }

    fun close() {
        synchronized(lock) {
            closed = true
            lock.notifyAll()
        }
        disconnect()
    }

    private fun run() {
        while (true) {
            val cmd: Cmd = synchronized(lock) {
                while (pending == null && !closed) lock.wait(HEARTBEAT_MS)
                if (closed) return
                pending.also { pending = null }
            } ?: run {
                heartbeatIfIdle()
                null
            } ?: continue
            try {
                val gap = (System.nanoTime() - lastSendNs) / 1_000_000L
                val minGap = if (fast) InstantTuning.tuyaGapMs else MIN_GAP_MS
                if (gap < minGap) Thread.sleep(minGap - gap)
                val fresh = socket == null
                ensureConnected()
                if (fresh) lastMode = null
                val mode = if (fast) InstantTuning.tuyaMode else "std"
                val dps = when (cmd) {
                    is Cmd.Colour -> when {
                        // a repeat of the last colour (the engine re-sends a still colour every second) goes the standard way,
                        // so a bulb that ignores the shorter payloads still catches up within a second
                        mode == "std" || lastMode != "colour" || cmd == lastCmd -> TuyaProtocol.colourDps(cmd.r, cmd.g, cmd.b, cmd.dimming)
                        mode == "jump" -> TuyaProtocol.colourJumpDps(cmd.r, cmd.g, cmd.b, cmd.dimming)
                        else -> TuyaProtocol.colourOnlyDps(cmd.r, cmd.g, cmd.b, cmd.dimming)
                    }
                    is Cmd.White -> TuyaProtocol.whiteDps(cmd.kelvin, cmd.dimming)
                    is Cmd.Power -> TuyaProtocol.powerDps(cmd.on)
                }
                val (code, body) = TuyaProtocol.controlCommand(version, devId, dps, System.currentTimeMillis() / 1000)
                write(code, body)
                lastCmd = cmd
                lastMode = when (cmd) { is Cmd.Colour -> "colour"; is Cmd.White -> "white"; is Cmd.Power -> if (cmd.on) lastMode else null }
                lastSendNs = System.nanoTime()
                trace?.invoke("TW $devId $lastSendNs")
                error = null
            } catch (e: InterruptedException) {
                return
            } catch (e: Exception) {
                error = "${e.javaClass.simpleName}: ${e.message}"
                Log.w(TAG, "$devId: $error")
                disconnect()
                try { Thread.sleep(RETRY_MS) } catch (_: InterruptedException) { return }
            }
        }
    }

    private fun heartbeatIfIdle() {
        if (socket == null) return
        try {
            write(TuyaProtocol.HEART_BEAT, ByteArray(0))
        } catch (e: IOException) {
            disconnect()
        }
    }

    private fun write(cmd: Int, payload: ByteArray) {
        val key = sessionKey ?: localKey
        val frame = TuyaProtocol.encode(version, seqno++, cmd, payload, key)
        val o = out ?: throw IOException("not connected")
        o.write(frame)
        o.flush()
        lastTxNs = System.nanoTime()
    }

    private fun ensureConnected() {
        if (socket?.isConnected == true && socket?.isClosed == false) return
        disconnect()
        val s = Socket()
        s.tcpNoDelay = true
        s.connect(InetSocketAddress(ip, TuyaProtocol.PORT), CONNECT_TIMEOUT_MS)
        s.soTimeout = READ_TIMEOUT_MS
        socket = s
        out = s.getOutputStream()
        seqno = 1
        sessionKey = null
        val input = DataInputStream(s.getInputStream())
        if (version == "3.4" || version == "3.5") negotiate(input)
        s.soTimeout = 0 // the reader blocks until the bulb speaks or the socket closes
        lastRxNs = System.nanoTime()
        startReader(input, s)
    }

    /** The 3.4/3.5 handshake: our nonce out, the bulb's nonce and proof back, our proof out, then both derive the key. */
    private fun negotiate(input: DataInputStream) {
        val localNonce = TuyaProtocol.randomBytes(16)
        write(TuyaProtocol.SESS_KEY_NEG_START, localNonce)
        val reply = TuyaProtocol.unpack(readFrame(input), localKey, hasRetcode = true)
        if (reply.cmd != TuyaProtocol.SESS_KEY_NEG_RESP || !reply.ok) throw IOException("session key: bad reply (wrong local key?)")
        val p = if (version == "3.4") TuyaProtocol.ecbDecrypt(localKey, reply.payload) else reply.payload
        if (p.size < 48) throw IOException("session key: short reply")
        val remoteNonce = p.copyOf(16)
        if (!TuyaProtocol.hmac(localKey, localNonce).contentEquals(p.copyOfRange(16, 48))) {
            throw IOException("session key: proof mismatch (wrong local key?)")
        }
        write(TuyaProtocol.SESS_KEY_NEG_FINISH, TuyaProtocol.hmac(localKey, remoteNonce))
        sessionKey = TuyaProtocol.sessionKey(version, localKey, localNonce, remoteNonce)
    }

    private fun startReader(input: DataInputStream, s: Socket) {
        Thread({
            try {
                while (!s.isClosed) {
                    readFrame(input)
                    lastRxNs = System.nanoTime()
                    trace?.invoke("TR $devId $lastRxNs")
                }
            } catch (_: Exception) {
                if (socket === s) disconnect()
            }
        }, "tuya-rx-$devId").apply { isDaemon = true }.start()
    }

    @Synchronized
    private fun disconnect() {
        try { socket?.close() } catch (_: IOException) {}
        socket = null
        out = null
        sessionKey = null
    }

    /** Instant: pacing and payload from [InstantTuning]. */
    @Volatile var fast = false

    companion object {
        /** Debug builds' latency trace: gets "TW id ns" per command written and "TR id ns" per frame the bulb sends back. */
        @Volatile var trace: ((String) -> Unit)? = null
        private const val TAG = "WIZSYNC"
        private const val CONNECT_TIMEOUT_MS = 2000
        private const val READ_TIMEOUT_MS = 3000
        private const val RETRY_MS = 1000L
        private const val HEARTBEAT_MS = 10_000L
        private const val MIN_GAP_MS = 80L // Tuya bulbs take roughly 10 commands a second
        private const val REPLY_GRACE_NS = 3_000_000_000L

        /** Reads one complete frame from [input] (blocking). */
        internal fun readFrame(input: InputStream): ByteArray {
            val d = input as? DataInputStream ?: DataInputStream(input)
            val head = ByteArray(18)
            d.readFully(head, 0, 16)
            var have = 16
            var total = TuyaProtocol.frameLength(head, have)
            if (total < 0) {
                d.readFully(head, 16, 2)
                have = 18
                total = TuyaProtocol.frameLength(head, have)
            }
            val frame = head.copyOf(total)
            d.readFully(frame, have, total - have)
            return frame
        }
    }
}
