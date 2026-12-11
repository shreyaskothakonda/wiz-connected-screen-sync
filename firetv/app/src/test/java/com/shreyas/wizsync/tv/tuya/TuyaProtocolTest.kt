package com.shreyas.wizsync.tv.tuya

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Every expected value below was produced by tinytuya 1.21.2 (the library the desktop app uses). */
class TuyaProtocolTest {
    private val key = "0123456789abcdef".toByteArray()
    private val localNonce = ByteArray(16) { it.toByte() }
    private val remoteNonce = ByteArray(16) { (it + 16).toByte() }
    private val iv = ByteArray(12) { (it + 100).toByte() }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun bytes(h: String) = ByteArray(h.length / 2) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    @Test fun `3_3 control frame matches tinytuya`() {
        val payload = """{"devId":"abc","uid":"abc","t":"1700000000","dps":{"20":true}}""".toByteArray()
        assertEquals(
            "000055aa000000010000000700000057332e3300000000000000000000000023d681a3c46b76acf440f1db5dc5f25902f3dbe1" +
                "9d7df7e4ac8c3127efb3e568f9825e8a7c974132c83dccc1368b0f44ee3e082fdee411ae5bdd22255e5c1447381365b20000aa55",
            hex(TuyaProtocol.encode("3.3", 1, TuyaProtocol.CONTROL, payload, key)),
        )
    }

    @Test fun `session keys match tinytuya`() {
        assertEquals("377222e061a924c591cd9c27ea163ed4", hex(TuyaProtocol.sessionKey("3.4", key, localNonce, remoteNonce)))
        assertEquals("ed2fd40d0e642b26f836170ad08ba03d", hex(TuyaProtocol.sessionKey("3.5", key, localNonce, remoteNonce)))
    }

    @Test fun `3_4 and 3_5 control frames match tinytuya`() {
        val p = """{"protocol":5,"t":1700000000,"data":{"dps":{"20":true}}}""".toByteArray()
        val sk34 = bytes("377222e061a924c591cd9c27ea163ed4")
        assertEquals(
            "000055aa000000020000000d000000741e5754a8e86f54c7fb3b8d7c147a28cd48aa3cac6f13a425dcb1e8476227856cb64c4a82" +
                "7246c0bba9f48551f130e89e8e797c3395e7aee20735a32e2e9bd37307c8c558af0adc38171e0a721cfa6dc476a045fe108fe46d" +
                "751b176933eb54e768bfc316a2e864861ac1c7f8910cb2d60000aa55",
            hex(TuyaProtocol.encode("3.4", 2, TuyaProtocol.CONTROL_NEW, p, sk34)),
        )
        val sk35 = bytes("ed2fd40d0e642b26f836170ad08ba03d")
        assertEquals(
            "000066990000000000030000000d000000636465666768696a6b6c6d6e6f6aa813fb02bbcaf5797bc89728ec2f568592f4a3f6f6" +
                "a9371bcc6d39f7e2913470b71061f0d108d9d6bbc7e23090702feee74b51853c43711b5944ab2439e3c9259b4e8df46f0b9c9957" +
                "5d623f52729744f37758fc458700009966",
            hex(TuyaProtocol.encode("3.5", 3, TuyaProtocol.CONTROL_NEW, p, sk35, iv)),
        )
    }

    @Test fun `handshake replies from 3_4 and 3_5 bulbs decode to the remote nonce and proof`() {
        val proof = TuyaProtocol.hmac(key, localNonce)
        val r35 = TuyaProtocol.unpack(
            bytes(
                "0000669900000000000700000004000000506465666768696a6b6c6d6e6ff76f72a0e4ffa46a75d65f4821d94703ab7b4acb" +
                    "c88c1faac223047811a8c665609740a8528f7249011a1735a3ff8228f4c074e8c4aceb8642bc6a3b558e3e2a6e1f7ac600009966",
            ),
            key,
        )
        assertTrue(r35.ok)
        assertEquals(TuyaProtocol.SESS_KEY_NEG_RESP, r35.cmd)
        assertArrayEquals(remoteNonce, r35.payload.copyOf(16))
        assertArrayEquals(proof, r35.payload.copyOfRange(16, 48))

        val r34 = TuyaProtocol.unpack(
            bytes(
                "000055aa00000007000000040000006800000000cada65093bdfede24f6df5db60ae4e18133d7ef10fca101a5416af7bf5abf5cc" +
                    "204370fd8642db07ea0c5c880c5bce11377222e061a924c591cd9c27ea163ed44ffe7767381a95062c26b06434e32108314c3a" +
                    "e4edfdfdb12ff79138d36964a60000aa55",
            ),
            key,
        )
        assertTrue(r34.ok)
        val plain = TuyaProtocol.ecbDecrypt(key, r34.payload)
        assertArrayEquals(remoteNonce, plain.copyOf(16))
        assertArrayEquals(proof, plain.copyOfRange(16, 48))
    }

    @Test fun `colour DPs match tinytuya hsv16`() {
        fun hexOf(dps: String) = Regex("\"24\":\"([0-9a-f]{12})\"").find(dps)!!.groupValues[1]
        assertEquals("000003e803e8", hexOf(TuyaProtocol.colourDps(255, 0, 0, 100)))
        assertEquals("001f014d0320", hexOf(TuyaProtocol.colourDps(255, 214, 170, 80)))
        assertEquals("009103b60188", hexOf(TuyaProtocol.colourDps(10, 200, 90, 50)))
        assertTrue(TuyaProtocol.colourDps(1, 2, 3, 10).contains("\"20\":true,\"21\":\"colour\""))
    }

    @Test fun `discovery broadcasts decode for 3_3 and 3_5 devices`() {
        val b35 = bytes(
            "0000669900000000000000000013000000be6465666768696a6b6c6d6e6fb27b5974e1a0a218dfe642954933e510506a0c2124ad1c" +
                "4dd53da681f69aad79450c02663f48839488637dc3e0d64410d73445ea5b68c3c6b552a2ac23aeeb5b32c863928a850b1a0ef39af0" +
                "5655a92592e101e499469bc4aec5ea64cfff0046c38fa00ca73c7b868f457477a41461542f2ba641b1806c57d9141a9ef600b3dc96" +
                "cf1049ae686990c456fe9cd43c2454e4eda6997295c76b5a87c143c2758c0f75b458519ec40b8e5dc7aa51f4c776a6ebb400009966",
        )
        val f35 = TuyaDiscovery.parse(b35, "10.0.0.9")!!
        assertEquals("d7e0c34d7842a95a84k4ra", f35.devId)
        assertEquals("10.0.0.9", f35.ip) // the packet's source wins over the address it claims
        assertEquals("3.5", f35.version)

        val b33 = bytes(
            "000055aa0000000000000013000000bc000000002a9f8305368a6a303dfe78a9cb5fc15284eb776e316c0c04add652a73babe1bcb6" +
                "09c93082463d94db9d8297ce071fd2b0707b4afa241afea97d0f7046d2aa9a5291ffb4f9c7b9f7d7136d540cb5be40390034ebf04" +
                "0347da242f5d34e089e55f0cf6886870b5d295e1e55bf665d784753408694bb49531fa680a1a960590d5d579fbac4ab58a244715" +
                "4863087c9d480bce8365ef81ef3c61ccaa33b9b5c1922e0bd1f2cbad705886d4ed8eed5ab9eb95ad6e52b0000aa55",
        )
        assertEquals("3.3", TuyaDiscovery.parse(b33, null)!!.version)
        assertEquals(null, TuyaDiscovery.parse("hello".toByteArray(), null))
    }

    @Test fun `a 3_5 frame survives a round trip and a tampered one is rejected`() {
        val frame = TuyaProtocol.encode("3.5", 9, TuyaProtocol.CONTROL_NEW, "{\"x\":1}".toByteArray(), key)
        assertEquals(frame.size, TuyaProtocol.frameLength(frame))
        val ok = TuyaProtocol.unpack(frame, key, hasRetcode = false)
        assertTrue(ok.ok)
        assertEquals("{\"x\":1}", String(TuyaProtocol.decodePayload("3.5", ok, key)))
        frame[frame.size - 10] = (frame[frame.size - 10].toInt() xor 1).toByte()
        assertEquals(false, TuyaProtocol.unpack(frame, key).ok)
    }
}
