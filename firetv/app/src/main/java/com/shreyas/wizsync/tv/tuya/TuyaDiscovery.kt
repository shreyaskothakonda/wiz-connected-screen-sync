package com.shreyas.wizsync.tv.tuya

import com.shreyas.wizsync.tv.store.TuyaFound
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

/**
 * Listens for the broadcasts Tuya devices send every few seconds: port 6666 (plain, 3.1), 6667 (AES-ECB, 3.2-3.4)
 * and 7000 (AES-GCM, 3.5). Blocks for [timeoutMs]. The caller must hold a Wi-Fi multicast lock on Android.
 */
object TuyaDiscovery {
    private val PORTS = intArrayOf(6666, 6667, 7000)

    fun listen(timeoutMs: Long = 6000): List<TuyaFound> {
        val found = LinkedHashMap<String, TuyaFound>()
        val threads = PORTS.map { port ->
            Thread({
                try {
                    DatagramSocket(null).use { s ->
                        s.reuseAddress = true
                        s.broadcast = true
                        s.bind(InetSocketAddress(port))
                        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
                        val buf = ByteArray(4096)
                        while (true) {
                            val left = (deadline - System.nanoTime()) / 1_000_000L
                            if (left <= 0) break
                            s.soTimeout = left.toInt()
                            val p = DatagramPacket(buf, buf.size)
                            try {
                                s.receive(p)
                            } catch (e: SocketTimeoutException) {
                                break
                            }
                            parse(buf.copyOf(p.length), p.address.hostAddress)?.let {
                                synchronized(found) { found.putIfAbsent(it.devId, it) }
                            }
                        }
                    }
                } catch (_: Exception) {
                    // a port another app holds just finds nothing
                }
            }, "tuya-scan-$port").apply { isDaemon = true; start() }
        }
        threads.forEach { it.join(timeoutMs + 1000) }
        return synchronized(found) { found.values.toList() }
    }

    /** One broadcast to a device record, or null when it is not a Tuya announcement. */
    fun parse(data: ByteArray, fromIp: String?): TuyaFound? {
        val json = TuyaProtocol.decodeBroadcast(data) ?: return null
        return try {
            val o = JSONObject(json)
            val id = o.optString("gwId", "").ifEmpty { o.optString("id", "") }
            // trust where the packet came from over what it claims; the JSON "ip" is only a fallback for tests
            val ip = fromIp ?: o.optString("ip", "")
            if (id.isEmpty() || ip.isEmpty()) null else TuyaFound(ip, id, o.optString("version", "3.3").ifEmpty { "3.3" })
        } catch (e: Exception) {
            null
        }
    }
}
