package com.shreyas.wizsync.tv.tuya

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.roundToInt

/**
 * The Tuya local (LAN) protocol, versions 3.3, 3.4 and 3.5, as Wipro smart bulbs speak it.
 * Pure JVM code (javax.crypto, no Android APIs), so it is unit tested against packets made by tinytuya, which the
 * desktop app uses.
 *
 * - 3.3: 0x55AA frames, AES-128-ECB with the local key, CRC32 trailer.
 * - 3.4: 0x55AA frames, session key negotiated first, AES-ECB with the session key, HMAC-SHA256 trailer.
 * - 3.5: 0x6699 frames, session key negotiated first, AES-128-GCM with the frame header as associated data.
 */
object TuyaProtocol {
    const val PORT = 6668

    const val SESS_KEY_NEG_START = 3
    const val SESS_KEY_NEG_RESP = 4
    const val SESS_KEY_NEG_FINISH = 5
    const val CONTROL = 7
    const val STATUS = 8
    const val HEART_BEAT = 9
    const val CONTROL_NEW = 13

    private const val PREFIX_55AA = 0x000055AA
    private const val SUFFIX_55AA = 0x0000AA55
    private const val PREFIX_6699 = 0x00006699
    private const val SUFFIX_6699 = 0x00009966

    /** Commands sent without the "3.x" + 12 zero bytes version header. */
    private val NO_VERSION_HEADER = setOf(10, 16, 18, HEART_BEAT, SESS_KEY_NEG_START, SESS_KEY_NEG_RESP, SESS_KEY_NEG_FINISH, 64)

    /** The well-known key Tuya devices encrypt their UDP discovery broadcasts with: md5("yGAdlopoPVldABfn"). */
    val UDP_KEY: ByteArray = MessageDigest.getInstance("MD5").digest("yGAdlopoPVldABfn".toByteArray())

    /** One decoded frame. [retcode] is null when the frame carries none. */
    class Message(val seqno: Int, val cmd: Int, val retcode: Int?, val payload: ByteArray, val ok: Boolean)

    // ---- crypto --------------------------------------------------------------------------------------------------

    fun ecbEncrypt(key: ByteArray, data: ByteArray, pad: Boolean = true): ByteArray {
        val c = Cipher.getInstance("AES/ECB/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        return c.doFinal(if (pad) pkcs7(data) else data)
    }

    fun ecbDecrypt(key: ByteArray, data: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/ECB/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
        return unpad(c.doFinal(data))
    }

    /** Returns iv + ciphertext + 16-byte tag, as tinytuya's AESCipher.encrypt(iv=...) does. */
    fun gcmEncrypt(key: ByteArray, iv: ByteArray, data: ByteArray, aad: ByteArray? = null): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        if (aad != null) c.updateAAD(aad)
        return iv + c.doFinal(data)
    }

    /** Decrypts [ciphertext] followed by its [tag]; throws when the tag does not verify. */
    fun gcmDecrypt(key: ByteArray, iv: ByteArray, ciphertext: ByteArray, tag: ByteArray, aad: ByteArray?): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        if (aad != null) c.updateAAD(aad)
        return c.doFinal(ciphertext + tag)
    }

    fun hmac(key: ByteArray, data: ByteArray): ByteArray {
        val m = Mac.getInstance("HmacSHA256")
        m.init(SecretKeySpec(key, "HmacSHA256"))
        return m.doFinal(data)
    }

    private fun pkcs7(data: ByteArray): ByteArray {
        val n = 16 - data.size % 16
        return data + ByteArray(n) { n.toByte() }
    }

    private fun unpad(data: ByteArray): ByteArray {
        val n = data.lastOrNull()?.toInt()?.and(0xFF) ?: return data
        return if (n in 1..16 && n <= data.size) data.copyOf(data.size - n) else data
    }

    // ---- framing -------------------------------------------------------------------------------------------------

    /** A 0x55AA frame: header, payload, then CRC32 or (with [hmacKey]) HMAC-SHA256, then the suffix. */
    fun pack55aa(seqno: Int, cmd: Int, payload: ByteArray, hmacKey: ByteArray?): ByteArray {
        val trailer = if (hmacKey != null) 32 else 4
        val head = ByteBuffer.allocate(16).putInt(PREFIX_55AA).putInt(seqno).putInt(cmd).putInt(payload.size + trailer + 4).array()
        val body = head + payload
        val check = if (hmacKey != null) {
            hmac(hmacKey, body)
        } else {
            val crc = CRC32().apply { update(body) }.value
            ByteBuffer.allocate(4).putInt(crc.toInt()).array()
        }
        return body + check + ByteBuffer.allocate(4).putInt(SUFFIX_55AA).array()
    }

    /** A 0x6699 frame: 18-byte header, 12-byte IV, GCM ciphertext and tag (header bytes 4.. as associated data), suffix. */
    fun pack6699(seqno: Int, cmd: Int, payload: ByteArray, key: ByteArray, iv: ByteArray = randomBytes(12)): ByteArray {
        val len = payload.size + 16 + 12
        val head = ByteBuffer.allocate(18).putInt(PREFIX_6699).putShort(0).putInt(seqno).putInt(cmd).putInt(len).array()
        val sealed = gcmEncrypt(key, iv, payload, head.copyOfRange(4, 18))
        return head + sealed + ByteBuffer.allocate(4).putInt(SUFFIX_6699).array()
    }

    /** How many bytes the frame starting at [buf] occupies, or -1 while the header is incomplete. Throws on garbage. */
    fun frameLength(buf: ByteArray, len: Int = buf.size): Int {
        if (len < 4) return -1
        val total = when (ByteBuffer.wrap(buf, 0, 4).int) {
            PREFIX_55AA -> if (len < 16) return -1 else 16 + ByteBuffer.wrap(buf, 12, 4).int
            PREFIX_6699 -> if (len < 18) return -1 else 18 + ByteBuffer.wrap(buf, 14, 4).int + 4
            else -> throw IllegalStateException("not a Tuya frame")
        }
        require(total in 20..MAX_FRAME) { "bad Tuya frame length $total" }
        return total
    }

    /**
     * Decodes one complete frame. [key] is the HMAC key (3.4) or GCM key (3.5 and 6699 broadcasts); null means a
     * CRC32 frame. [hasRetcode] = null guesses, as tinytuya does for broadcasts.
     */
    fun unpack(frame: ByteArray, key: ByteArray?, hasRetcode: Boolean? = true): Message {
        val bb = ByteBuffer.wrap(frame)
        return when (bb.int) {
            PREFIX_55AA -> {
                val seqno = bb.int
                val cmd = bb.int
                val length = bb.int
                val trailer = if (key != null) 32 else 4
                val total = 16 + length
                val withRet = hasRetcode != false
                val retcode = if (withRet) ByteBuffer.wrap(frame, 16, 4).int else null
                val start = if (withRet) 20 else 16
                val end = total - trailer - 4
                val payload = frame.copyOfRange(start, maxOf(start, end))
                val check = frame.copyOfRange(end, end + trailer)
                val ok = if (key != null) {
                    hmac(key, frame.copyOfRange(0, end)).contentEquals(check)
                } else {
                    val crc = CRC32().apply { update(frame, 0, end) }.value
                    ByteBuffer.wrap(check).int == crc.toInt()
                }
                Message(seqno, cmd, retcode, payload, ok)
            }
            PREFIX_6699 -> {
                bb.short
                val seqno = bb.int
                val cmd = bb.int
                val length = bb.int
                val iv = frame.copyOfRange(18, 30)
                val tagEnd = 18 + length
                val ct = frame.copyOfRange(30, tagEnd - 16)
                val tag = frame.copyOfRange(tagEnd - 16, tagEnd)
                val plain = try {
                    gcmDecrypt(requireNotNull(key), iv, ct, tag, frame.copyOfRange(4, 18))
                } catch (e: Exception) {
                    return Message(seqno, cmd, null, ByteArray(0), false)
                }
                val withRet = when (hasRetcode) {
                    true -> plain.size >= 4
                    false -> false
                    null -> plain.firstOrNull() != '{'.code.toByte() && plain.size > 4 && plain[4] == '{'.code.toByte()
                }
                if (withRet) {
                    Message(seqno, cmd, ByteBuffer.wrap(plain, 0, 4).int, plain.copyOfRange(4, plain.size), true)
                } else {
                    Message(seqno, cmd, null, plain, true)
                }
            }
            else -> throw IllegalStateException("not a Tuya frame")
        }
    }

    // ---- session key (3.4 / 3.5) ---------------------------------------------------------------------------------

    /** The session key both sides derive: nonce XOR nonce, encrypted with the local key (ECB for 3.4, GCM for 3.5). */
    fun sessionKey(version: String, localKey: ByteArray, localNonce: ByteArray, remoteNonce: ByteArray): ByteArray {
        val x = ByteArray(16) { (localNonce[it].toInt() xor remoteNonce[it].toInt()).toByte() }
        return if (version == "3.4") {
            ecbEncrypt(localKey, x, pad = false)
        } else {
            gcmEncrypt(localKey, localNonce.copyOf(12), x).copyOfRange(12, 28)
        }
    }

    // ---- payloads ------------------------------------------------------------------------------------------------

    /**
     * Encodes an outgoing command for [version] with [key] (the local key for 3.3, the session key for 3.4/3.5, or the
     * local key during the 3.4/3.5 handshake).
     */
    fun encode(version: String, seqno: Int, cmd: Int, payload: ByteArray, key: ByteArray, iv: ByteArray = randomBytes(12)): ByteArray {
        val header = if (cmd in NO_VERSION_HEADER) ByteArray(0) else version.toByteArray() + ByteArray(12)
        return when (version) {
            "3.5" -> pack6699(seqno, cmd, header + payload, key, iv)
            "3.4" -> pack55aa(seqno, cmd, ecbEncrypt(key, header + payload), key)
            else -> pack55aa(seqno, cmd, header + ecbEncrypt(key, payload), null)
        }
    }

    /** The decrypted JSON-ish payload of a reply (3.3/3.4 strip the version header; 3.5 is already plain). */
    fun decodePayload(version: String, msg: Message, key: ByteArray): ByteArray {
        var p = msg.payload
        if (p.isEmpty()) return p
        if (version == "3.4") p = ecbDecrypt(key, p)
        val vh = version.toByteArray()
        if (p.size >= 15 && p.copyOf(3).contentEquals(vh)) p = p.copyOfRange(15, p.size)
        if (version != "3.4" && version != "3.5" && p.isNotEmpty() && p[0] != '{'.code.toByte()) p = ecbDecrypt(key, p)
        return p
    }

    /** The control command for [version]: CONTROL with devId/uid/t for 3.3, CONTROL_NEW with protocol 5 for 3.4/3.5. */
    fun controlCommand(version: String, devId: String, dps: String, timeSec: Long): Pair<Int, ByteArray> =
        if (version == "3.4" || version == "3.5") {
            CONTROL_NEW to """{"protocol":5,"t":$timeSec,"data":{"dps":$dps}}""".toByteArray()
        } else {
            CONTROL to """{"devId":"$devId","uid":"$devId","t":"$timeSec","dps":$dps}""".toByteArray()
        }

    /**
     * DPs for a colour on a "type B" Tuya bulb (Wipro and most current Tuya colour bulbs): 20 = on, 21 = colour mode,
     * 24 = colour as hhhhssssvvvv (hue 0..360, saturation and value 0..1000). [dimming] (10..100) becomes the value,
     * as on the desktop (brightness is the V of the HSV colour on Tuya bulbs).
     */
    fun colourDps(r: Int, g: Int, b: Int, dimming: Int): String {
        val k = dimming.coerceIn(10, 100) / 100f
        val hsv = rgbToHsv(r * k, g * k, b * k)
        val h = (hsv[0] * 360f).roundToInt().coerceIn(0, 360)
        val s = (hsv[1] * 1000f).roundToInt().coerceIn(0, 1000)
        val v = (hsv[2] * 1000f).roundToInt().coerceIn(10, 1000)
        return """{"20":true,"21":"colour","24":"${"%04x%04x%04x".format(h, s, v)}"}"""
    }

    private fun hsvHex(r: Int, g: Int, b: Int, dimming: Int): String {
        val k = dimming.coerceIn(10, 100) / 100f
        val hsv = rgbToHsv(r * k, g * k, b * k)
        val h = (hsv[0] * 360f).roundToInt().coerceIn(0, 360)
        val s = (hsv[1] * 1000f).roundToInt().coerceIn(0, 1000)
        val v = (hsv[2] * 1000f).roundToInt().coerceIn(10, 1000)
        return "%04x%04x%04x".format(h, s, v)
    }

    /** DP 24 alone, for a bulb already on and in colour mode: a third of the payload of [colourDps]. */
    fun colourOnlyDps(r: Int, g: Int, b: Int, dimming: Int): String = """{"24":"${hsvHex(r, g, b, dimming)}"}"""

    /**
     * DP 28 (control_data), Tuya's documented real-time adjustment: a change mode (0 = direct output, 1 = gradient), the
     * colour as hhhhssssvvvv, then white brightness and temperature (unused here). It is not saved as the bulb's state.
     */
    fun colourJumpDps(r: Int, g: Int, b: Int, dimming: Int): String = """{"28":"0${hsvHex(r, g, b, dimming)}00000000"}"""

    /**
     * Real white light: white mode, brightness (DP 22, 10..1000, so down to 1%) and colour temperature (DP 23, 0 = 2700 K warm ..
     * 1000 = 6500 K cool).
     */
    fun whiteDps(kelvin: Int, dimming: Int): String {
        val bright = (dimming.coerceIn(1, 100) * 10)
        val temp = ((kelvin.coerceIn(2700, 6500) - 2700) / 3.8f).roundToInt().coerceIn(0, 1000)
        return """{"20":true,"21":"white","22":$bright,"23":$temp}"""
    }

    fun powerDps(on: Boolean): String = """{"20":$on}"""

    /** RGB (0..255) to HSV (0..1), as Python's colorsys.rgb_to_hsv. */
    fun rgbToHsv(r: Float, g: Float, b: Float): FloatArray {
        val rf = r / 255f
        val gf = g / 255f
        val bf = b / 255f
        val mx = maxOf(rf, gf, bf)
        val mn = minOf(rf, gf, bf)
        if (mx == mn) return floatArrayOf(0f, 0f, mx)
        val d = mx - mn
        val s = d / mx
        val rc = (mx - rf) / d
        val gc = (mx - gf) / d
        val bc = (mx - bf) / d
        val h = when (mx) {
            rf -> bc - gc
            gf -> 2f + rc - bc
            else -> 4f + gc - rc
        }
        return floatArrayOf(((h / 6f) % 1f + 1f) % 1f, s, mx)
    }

    /** The JSON text of a UDP discovery broadcast (port 6666 plain, 6667 ECB, 7000 GCM), or null if it is not one. */
    fun decodeBroadcast(data: ByteArray): String? = try {
        val len = frameLength(data)
        if (len < 0 || len > data.size) {
            null
        } else {
            val frame = data.copyOf(len)
            val is6699 = ByteBuffer.wrap(frame, 0, 4).int == PREFIX_6699
            val msg = unpack(frame, if (is6699) UDP_KEY else null, hasRetcode = if (is6699) null else true)
            val p = msg.payload
            val text = when {
                is6699 -> String(p)
                p.firstOrNull() == '{'.code.toByte() -> String(p)
                else -> String(ecbDecrypt(UDP_KEY, p))
            }
            text.trimEnd('\u0000').takeIf { it.startsWith("{") }
        }
    } catch (e: Exception) {
        null
    }

    fun randomBytes(n: Int): ByteArray = ByteArray(n).also { SecureRandom().nextBytes(it) }

    private const val MAX_FRAME = 64 * 1024
}
