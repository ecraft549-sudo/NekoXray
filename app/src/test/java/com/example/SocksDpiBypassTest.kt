package com.example

import com.example.core.model.ProxyProfile
import com.example.core.model.ProxyProtocol
import com.example.core.model.SocksDpiDesync
import com.example.core.model.SocksDpiPresets
import com.example.core.model.XraySettings
import com.example.core.vpn.SocksDpiBridge
import com.example.core.vpn.SocksDpiConfig
import com.example.core.vpn.SocksDpiWriter
import com.example.core.xray.XrayConfigBuilder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class SocksDpiBypassTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `split SOCKS5 greeting and CONNECT is lossless and follows positions`() {
        val config = SocksDpiConfig(
            enabled = true,
            splitHandshake = true,
            handshakeSplitPos = "1,2",
            splitDelayMs = 0,
        )

        // Greeting: 0x05 0x01 0x00
        val greeting = byteArrayOf(0x05, 0x01, 0x00)
        val greetingChunks = SocksDpiWriter.planHandshakeChunks(greeting, config)
        assertEquals(listOf(0..0, 1..1, 2..2), greetingChunks)
        assertArrayEquals(greeting, reassemble(greeting, greetingChunks))

        // CONNECT example.com:443 (ATYP=0x03)
        val domain = "example.com".toByteArray(Charsets.US_ASCII)
        val connectReq = ByteArrayOutputStream().apply {
            write(byteArrayOf(0x05, 0x01, 0x00, 0x03, domain.size.toByte()))
            write(domain)
            write(byteArrayOf(0x01, 0xBB.toByte())) // port 443
        }.toByteArray()
        val connectChunks = SocksDpiWriter.planHandshakeChunks(connectReq, config)
        assertEquals(3, connectChunks.size)
        assertEquals(0..0, connectChunks[0])
        assertEquals(1..1, connectChunks[1])
        assertEquals(2 until connectReq.size, connectChunks[2])
        assertArrayEquals(connectReq, reassemble(connectReq, connectChunks))
    }

    @Test
    fun `findTlsSni locates hostname and planClientHelloChunks cuts inside SNI losslessly`() {
        val hostname = "www.youtube.com"
        val clientHello = buildRealisticTlsClientHello(hostname)

        val sni = SocksDpiWriter.findTlsSni(clientHello)
        assertNotNull("SNI should be detected in TLS ClientHello", sni)
        assertEquals(hostname, sni!!.hostName)
        assertEquals(
            hostname,
            String(clientHello, sni.hostStart, sni.hostEnd - sni.hostStart, Charsets.US_ASCII),
        )

        // Case 1: small sniChunkSize = 2
        val cfg2 = SocksDpiConfig(
            enabled = true,
            splitInnerSni = true,
            sniChunkSize = 2,
            splitDelayMs = 0,
        )
        val chunks2 = SocksDpiWriter.planClientHelloChunks(clientHello, cfg2)
        assertTrue("Expected multiple chunks for ClientHello", chunks2.size > 10)
        assertTrue(
            "Expected at least one split strictly inside SNI hostname",
            chunks2.any { it.first > sni.hostStart && it.first < sni.hostEnd },
        )
        assertArrayEquals(clientHello, reassemble(clientHello, chunks2))

        // Case 2: larger sniChunkSize = 32 (must STILL force a cut strictly inside SNI!)
        val cfg32 = SocksDpiConfig(
            enabled = true,
            splitInnerSni = true,
            sniChunkSize = 32,
            splitDelayMs = 0,
        )
        val chunks32 = SocksDpiWriter.planClientHelloChunks(clientHello, cfg32)
        assertTrue(
            "Even with large sniChunkSize, at least one cut must land inside SNI hostname",
            chunks32.any { it.first > sni.hostStart && it.first < sni.hostEnd },
        )
        assertArrayEquals(clientHello, reassemble(clientHello, chunks32))
    }

    @Test
    fun `SocksDpiBridge relays fragmented SOCKS5 auth CONNECT and TLS ClientHello losslessly`() {
        val expectedHello = buildRealisticTlsClientHello("api.telegram.org")
        val receivedHelloRef = AtomicReference<ByteArray>()
        val serverErrorRef = AtomicReference<Throwable>()
        val serverDone = CountDownLatch(1)

        val mockSocksServer = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val serverThread = Thread {
            try {
                mockSocksServer.accept().use { sock ->
                    sock.soTimeout = 5_000
                    val inp = DataInputStream(sock.getInputStream())
                    val out = sock.getOutputStream()

                    // 1. Greeting
                    val ver = inp.readUnsignedByte()
                    val nMethods = inp.readUnsignedByte()
                    val methods = ByteArray(nMethods).also { inp.readFully(it) }
                    assertEquals(0x05, ver)
                    assertTrue(methods.contains(0x02))
                    out.write(byteArrayOf(0x05, 0x02)) // Require RFC 1929 user/pass
                    out.flush()

                    // 2. Auth
                    assertEquals(0x01, inp.readUnsignedByte())
                    val uLen = inp.readUnsignedByte()
                    val user = String(ByteArray(uLen).also { inp.readFully(it) }, Charsets.UTF_8)
                    val pLen = inp.readUnsignedByte()
                    val pass = String(ByteArray(pLen).also { inp.readFully(it) }, Charsets.UTF_8)
                    assertEquals("alice", user)
                    assertEquals("s3cr3t", pass)
                    out.write(byteArrayOf(0x01, 0x00)) // Auth OK
                    out.flush()

                    // 3. CONNECT (ATYP=0x03 domain)
                    val reqHead = ByteArray(4).also { inp.readFully(it) }
                    assertEquals(0x05, reqHead[0].toInt() and 0xFF)
                    assertEquals(0x01, reqHead[1].toInt() and 0xFF)
                    assertEquals(0x03, reqHead[3].toInt() and 0xFF)
                    val dLen = inp.readUnsignedByte()
                    val domain = String(ByteArray(dLen).also { inp.readFully(it) }, Charsets.UTF_8)
                    val dstPort = inp.readUnsignedShort()
                    assertEquals("api.telegram.org", domain)
                    assertEquals(443, dstPort)
                    // Reply OK (bound 0.0.0.0:0)
                    out.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0))
                    out.flush()

                    // 4. Receive fragmented TLS ClientHello and verify byte-for-byte equality
                    val gotHello = ByteArray(expectedHello.size).also { inp.readFully(it) }
                    receivedHelloRef.set(gotHello)

                    // 5. Echo response back (Stage 3 fast path)
                    out.write("TLS_OK".toByteArray(Charsets.US_ASCII))
                    out.flush()
                }
            } catch (t: Throwable) {
                serverErrorRef.set(t)
            } finally {
                serverDone.countDown()
            }
        }.apply { isDaemon = true; start() }

        val profile = ProxyProfile(
            name = "DPI SOCKS5 Test",
            protocol = ProxyProtocol.SOCKS5,
            serverAddress = "127.0.0.1",
            serverPort = mockSocksServer.localPort,
            username = "alice",
            password = "s3cr3t",
            dpiBypassEnabled = true,
            dpiPreset = SocksDpiPresets.CUSTOM,
            splitHandshake = true,
            handshakeSplitPos = "1,2",
            splitDelayMs = 0,
            splitInnerSni = true,
            sniChunkSize = 3,
            desyncMethod = SocksDpiDesync.SPLIT,
        )

        val bridge = SocksDpiBridge(profile = profile, vpnService = null)
        try {
            val bridgePort = bridge.start()
            assertTrue("Bridge port must be valid", bridgePort in 1..65535)

            Socket("127.0.0.1", bridgePort).use { client ->
                client.soTimeout = 5_000
                val inp = DataInputStream(client.getInputStream())
                val out = client.getOutputStream()

                // Greeting
                out.write(byteArrayOf(0x05, 0x02, 0x00, 0x02))
                out.flush()
                assertEquals(0x05, inp.readUnsignedByte())
                assertEquals(0x02, inp.readUnsignedByte())

                // Auth
                val u = "alice".toByteArray(Charsets.UTF_8)
                val p = "s3cr3t".toByteArray(Charsets.UTF_8)
                val auth = ByteArrayOutputStream().apply {
                    write(0x01)
                    write(u.size)
                    write(u)
                    write(p.size)
                    write(p)
                }.toByteArray()
                out.write(auth)
                out.flush()
                assertEquals(0x01, inp.readUnsignedByte())
                assertEquals(0x00, inp.readUnsignedByte())

                // CONNECT api.telegram.org:443
                val host = "api.telegram.org".toByteArray(Charsets.UTF_8)
                val req = ByteArrayOutputStream().apply {
                    write(byteArrayOf(0x05, 0x01, 0x00, 0x03, host.size.toByte()))
                    write(host)
                    write(byteArrayOf(0x01, 0xBB.toByte()))
                }.toByteArray()
                out.write(req)
                out.flush()
                val rep = ByteArray(10).also { inp.readFully(it) }
                assertEquals(0x05, rep[0].toInt() and 0xFF)
                assertEquals(0x00, rep[1].toInt() and 0xFF)

                // Send TLS ClientHello
                out.write(expectedHello)
                out.flush()

                // Read fast-path reply
                val reply = ByteArray(6).also { inp.readFully(it) }
                assertEquals("TLS_OK", String(reply, Charsets.US_ASCII))
            }

            assertTrue("Mock SOCKS5 server timed out", serverDone.await(5, TimeUnit.SECONDS))
            serverErrorRef.get()?.let { throw AssertionError("Server error: ${it.message}", it) }
            assertArrayEquals(expectedHello, receivedHelloRef.get())
        } finally {
            bridge.stop()
            runCatching { mockSocksServer.close() }
            runCatching { serverThread.join(500) }
        }
    }

    @Test
    fun `XrayConfigBuilder routes SOCKS5 through local DPI bridge when enabled and preserves auth`() {
        val baseProfile = ProxyProfile(
            id = 42L,
            name = "My SOCKS5",
            protocol = ProxyProtocol.SOCKS5,
            serverAddress = "203.0.113.10",
            serverPort = 1080,
            username = "proxyuser",
            password = "proxypass",
            dpiBypassEnabled = false,
        )

        // 1. DPI disabled -> direct server address & port
        val directJson = XrayConfigBuilder.buildConfigJson(
            profile = baseProfile,
            settings = XraySettings(),
            rules = emptyList(),
            socksLocalBridgePort = 43210,
        )
        val directProxyServer = extractFirstProxySocksServer(directJson)
        assertEquals("203.0.113.10", directProxyServer["address"]!!.jsonPrimitive.content)
        assertEquals(1080, directProxyServer["port"]!!.jsonPrimitive.int)
        val directUser = directProxyServer["users"]!!.jsonArray[0].jsonObject
        assertEquals("proxyuser", directUser["user"]!!.jsonPrimitive.content)
        assertEquals("proxypass", directUser["pass"]!!.jsonPrimitive.content)

        // 2. DPI enabled + bridge port -> 127.0.0.1:<bridgePort> with auth preserved
        val dpiProfile = baseProfile.copy(dpiBypassEnabled = true, dpiPreset = SocksDpiPresets.SNI_SPLIT)
        val dpiJson = XrayConfigBuilder.buildConfigJson(
            profile = dpiProfile,
            settings = XraySettings(),
            rules = emptyList(),
            socksLocalBridgePort = 43210,
        )
        val dpiProxyServer = extractFirstProxySocksServer(dpiJson)
        assertEquals("127.0.0.1", dpiProxyServer["address"]!!.jsonPrimitive.content)
        assertEquals(43210, dpiProxyServer["port"]!!.jsonPrimitive.int)
        val dpiUser = dpiProxyServer["users"]!!.jsonArray[0].jsonObject
        assertEquals("proxyuser", dpiUser["user"]!!.jsonPrimitive.content)
        assertEquals("proxypass", dpiUser["pass"]!!.jsonPrimitive.content)
    }

    @Test
    fun `legacy ProxyProfile JSON without DPI fields deserializes cleanly with safe defaults`() {
        val legacyJson = """
            {
              "id": 7,
              "groupId": 1,
              "name": "Legacy SOCKS",
              "protocol": "SOCKS5",
              "serverAddress": "198.51.100.5",
              "serverPort": 1080,
              "username": "u",
              "password": "p"
            }
        """.trimIndent()

        val decoded = json.decodeFromString(ProxyProfile.serializer(), legacyJson)
        assertEquals(ProxyProtocol.SOCKS5, decoded.protocol)
        assertEquals("198.51.100.5", decoded.serverAddress)
        assertEquals(1080, decoded.serverPort)
        assertFalse(decoded.dpiBypassEnabled)
        assertEquals(SocksDpiPresets.LIGHT, decoded.dpiPreset)
        assertTrue(decoded.splitHandshake)
        assertEquals("1,2", decoded.handshakeSplitPos)
        assertEquals(2, decoded.splitDelayMs)
        assertTrue(decoded.splitInnerSni)
        assertEquals(2, decoded.sniChunkSize)
        assertEquals(SocksDpiDesync.SPLIT, decoded.desyncMethod)
        assertEquals(0, decoded.desyncTtl)
    }

    private fun extractFirstProxySocksServer(configJson: String) =
        json.parseToJsonElement(configJson)
            .jsonObject["outbounds"]!!
            .jsonArray
            .first { it.jsonObject["tag"]?.jsonPrimitive?.content == "proxy" }
            .jsonObject["settings"]!!
            .jsonObject["servers"]!!
            .jsonArray[0]
            .jsonObject

    private fun reassemble(data: ByteArray, chunks: List<IntRange>): ByteArray {
        val out = ByteArrayOutputStream(data.size)
        for (r in chunks) {
            out.write(data, r.first, r.last - r.first + 1)
        }
        return out.toByteArray()
    }

    /**
     * Constructs a standards-compliant TLS 1.2/1.3 ClientHello record containing
     * a real SNI extension (`0x00 0x00`) plus a trailing ALPN extension.
     */
    private fun buildRealisticTlsClientHello(sniHost: String): ByteArray {
        val hostBytes = sniHost.toByteArray(Charsets.US_ASCII)

        // SNI extension body: server_name_list_len(2) + name_type(1=0x00) + name_len(2) + host
        val sniEntryLen = 1 + 2 + hostBytes.size
        val sniExtBody = ByteArrayOutputStream().apply {
            write((sniEntryLen shr 8) and 0xFF)
            write(sniEntryLen and 0xFF)
            write(0x00) // host_name
            write((hostBytes.size shr 8) and 0xFF)
            write(hostBytes.size and 0xFF)
            write(hostBytes)
        }.toByteArray()

        // ALPN extension (0x00 0x10) with "h2"
        val alpnExtBody = byteArrayOf(0x00, 0x03, 0x02, 'h'.code.toByte(), '2'.code.toByte())

        val extensions = ByteArrayOutputStream().apply {
            // Extension 0x0000 (SNI)
            write(byteArrayOf(0x00, 0x00))
            write((sniExtBody.size shr 8) and 0xFF)
            write(sniExtBody.size and 0xFF)
            write(sniExtBody)
            // Extension 0x0010 (ALPN)
            write(byteArrayOf(0x00, 0x10))
            write((alpnExtBody.size shr 8) and 0xFF)
            write(alpnExtBody.size and 0xFF)
            write(alpnExtBody)
        }.toByteArray()

        val body = ByteArrayOutputStream().apply {
            write(byteArrayOf(0x03, 0x03)) // legacy_version TLS 1.2
            write(ByteArray(32) { (it + 1).toByte() }) // random
            write(0x00) // session_id_len = 0
            write(byteArrayOf(0x00, 0x04, 0x13, 0x01, 0x13, 0x02)) // 2 TLS 1.3 cipher suites
            write(byteArrayOf(0x01, 0x00)) // compression_methods = [null]
            write((extensions.size shr 8) and 0xFF)
            write(extensions.size and 0xFF)
            write(extensions)
        }.toByteArray()

        val handshake = ByteArrayOutputStream().apply {
            write(0x01) // ClientHello
            write((body.size shr 16) and 0xFF)
            write((body.size shr 8) and 0xFF)
            write(body.size and 0xFF)
            write(body)
        }.toByteArray()

        return ByteArrayOutputStream().apply {
            write(0x16) // ContentType: Handshake
            write(byteArrayOf(0x03, 0x01)) // Record layer TLS 1.0
            write((handshake.size shr 8) and 0xFF)
            write(handshake.size and 0xFF)
            write(handshake)
        }.toByteArray()
    }
}
