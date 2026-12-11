package com.shreyas.wizsync.tv.tuya

import com.shreyas.wizsync.tv.store.TuyaFound
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException

/**
 * Listens for the broadcasts Tuya devices send every few seconds: port 6666 (plain, 3.1), 6667 (AES-ECB, 3.2-3.4)
 * and 7000 (AES-GCM, 3.5). Some 3.5 bulbs stay quiet until asked, so the 7000 listener also broadcasts the
 * app's "who is there" request every [ASK_EVERY_MS]. Blocks for [timeoutMs]. The caller must hold a Wi-Fi
 * multicast lock on Android.
 */
object TuyaDiscovery {
    private val PORTS = intArrayOf(6666, 6667, 7000)
    private const val APP_PORT = 7000
    private const val REQ_DEVINFO = 0x25
    private const val ASK_EVERY_MS = 2000L

    /** The request the Tuya app broadcasts to port 7000; 3.5 devices answer it with their announcement. */
    fun request(myIp: String): ByteArray =
        TuyaProtocol.pack6699(0, REQ_DEVINFO, "{\"from\":\"app\",\"ip\":\"$myIp\"}".toByteArray(), TuyaProtocol.UDP_KEY)

    private fun localIpv4(): String? = try {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }.firstOrNull { it is Inet4Address && it.isSiteLocalAddress }?.hostAddress
    } catch (e: Exception) {
        null
    }

    fun listen(timeoutMs: Long = 8000): List<TuyaFound> {
        val ask = localIpv4()?.let { request(it) }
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
                        var nextAsk = 0L
                        while (true) {
                            val now = System.nanoTime()
                            val left = (deadline - now) / 1_000_000L
                            if (left <= 0) break
                            if (port == APP_PORT && ask != null && now >= nextAsk) {
                                try {
                                    s.send(DatagramPacket(ask, ask.size, InetAddress.getByName("255.255.255.255"), APP_PORT))
                                } catch (_: Exception) {
                                }
                                nextAsk = now + ASK_EVERY_MS * 1_000_000L
                            }
                            val wait = if (port == APP_PORT && ask != null) minOf(left, (nextAsk - now) / 1_000_000L) else left
                            s.soTimeout = maxOf(1L, wait).toInt()
                            val p = DatagramPacket(buf, buf.size)
                            try {
                                s.receive(p)
                            } catch (e: SocketTimeoutException) {
                                continue // the loop ends at the deadline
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
