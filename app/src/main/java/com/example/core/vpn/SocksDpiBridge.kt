package com.example.core.vpn

import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import com.example.core.model.ProxyProfile
import com.example.core.model.SocksDpiDesync
import com.example.core.model.SocksDpiPresets
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Normalized per-profile SOCKS5 DPI/TSPU protection configuration.
 * All operations run strictly in Android user-space without root or server-side modifications.
 */
data class SocksDpiConfig(
    val enabled: Boolean = false,
    val preset: String = SocksDpiPresets.LIGHT,
    val splitHandshake: Boolean = true,
    val handshakeSplitPos: String = "1,2",
    val splitDelayMs: Int = 2,
    val splitInnerSni: Boolean = true,
    val sniChunkSize: Int = 2,
    val desyncMethod: String = SocksDpiDesync.SPLIT,
    val desyncTtl: Int = 0,
) {
    companion object {
        fun fromProfile(profile: ProxyProfile): SocksDpiConfig {
            val normalizedPreset = SocksDpiPresets.normalize(profile.dpiPreset)
            val resolved = if (normalizedPreset == SocksDpiPresets.CUSTOM) {
                profile
            } else {
                profile.applySocksDpiPreset(normalizedPreset)
            }
            return SocksDpiConfig(
                enabled = profile.dpiBypassEnabled,
                preset = normalizedPreset,
                splitHandshake = resolved.splitHandshake,
                handshakeSplitPos = resolved.handshakeSplitPos.trim().ifBlank { "1,2" },
                splitDelayMs = resolved.splitDelayMs.coerceIn(0, 50),
                splitInnerSni = resolved.splitInnerSni,
                sniChunkSize = resolved.sniChunkSize.coerceIn(1, 32),
                desyncMethod = SocksDpiDesync.normalize(resolved.desyncMethod),
                desyncTtl = resolved.desyncTtl.coerceIn(0, 64),
            )
        }
    }
}

/**
 * Located SNI hostname byte range inside a TLS ClientHello record.
 * [hostStart] is inclusive, [hostEnd] is exclusive (offsets relative to the record buffer).
 */
data class TlsSniInfo(
    val hostStart: Int,
    val hostEnd: Int,
    val hostName: String,
)

/**
 * Reusable pure user-space SOCKS5 DPI desynchronization & fragmentation writer.
 * Shared by [SocksDpiBridge], [KotlinOutboundDialer], and [com.example.core.network.NetworkTester].
 */
object SocksDpiWriter {

    private const val DEFAULT_NORMAL_TTL = 64
    private const val MAX_DELAYED_CHUNKS_PER_HELLO = 8

    /**
     * Parses a comma/space separated list of positive byte split offsets (e.g. "1,2")
     * strictly within `(0, totalLength)`.
     */
    fun parseSplitPositions(spec: String, totalLength: Int): List<Int> {
        if (totalLength <= 1) return emptyList()
        return spec.split(',', ';', ' ')
            .asSequence()
            .mapNotNull { it.trim().toIntOrNull() }
            .filter { it in 1 until totalLength }
            .distinct()
            .sorted()
            .toList()
    }

    /**
     * Computes contiguous, lossless [IntRange] slices for a SOCKS5 handshake message
     * (greeting, RFC 1929 auth, or CONNECT request).
     */
    fun planHandshakeChunks(data: ByteArray, config: SocksDpiConfig): List<IntRange> {
        if (data.isEmpty()) return emptyList()
        if (!config.enabled || !config.splitHandshake || data.size <= 1) {
            return listOf(data.indices)
        }
        val cuts = parseSplitPositions(config.handshakeSplitPos, data.size)
        if (cuts.isEmpty()) {
            return listOf(0 until 1, 1 until data.size)
        }
        return buildRangesFromCuts(data.size, cuts)
    }

    /**
     * Returns true if [data] starts with a TLS Handshake record (`0x16 0x03 0x00..0x04`)
     * containing a ClientHello (`0x01`).
     */
    fun isTlsClientHello(data: ByteArray, length: Int = data.size): Boolean {
        if (length < 6) return false
        val contentType = data[0].toInt() and 0xFF
        val verMajor = data[1].toInt() and 0xFF
        val verMinor = data[2].toInt() and 0xFF
        val handshakeType = data[5].toInt() and 0xFF
        return contentType == 0x16 && verMajor == 0x03 && verMinor in 0x00..0x04 && handshakeType == 0x01
    }

    /**
     * Parses a TLS ClientHello record to locate the SNI extension (`0x00 0x00`) hostname range.
     * Returns null if [data] is not a valid TLS ClientHello or does not contain an SNI hostname.
     */
    fun findTlsSni(data: ByteArray, length: Int = data.size): TlsSniInfo? {
        if (!isTlsClientHello(data, length)) return null
        if (length < 43) return null
        val recordLen = readUInt16(data, 3)
        val recordEnd = minOf(length, 5 + recordLen)
        if (recordEnd < 43) return null

        // Handshake header: type(1) + len(3) at bytes 5..8
        val hsLen = ((data[6].toInt() and 0xFF) shl 16) or
            ((data[7].toInt() and 0xFF) shl 8) or
            (data[8].toInt() and 0xFF)
        val hsEnd = minOf(recordEnd, 9 + hsLen)

        // ClientHello body starts at offset 9:
        // client_version (2) + random (32) = 34 bytes -> pos = 43
        var pos = 43
        if (pos + 1 > hsEnd) return null
        val sessionIdLen = data[pos].toInt() and 0xFF
        pos += 1 + sessionIdLen

        if (pos + 2 > hsEnd) return null
        val cipherSuitesLen = readUInt16(data, pos)
        pos += 2 + cipherSuitesLen

        if (pos + 1 > hsEnd) return null
        val compressionLen = data[pos].toInt() and 0xFF
        pos += 1 + compressionLen

        if (pos + 2 > hsEnd) return null
        val extensionsLen = readUInt16(data, pos)
        pos += 2
        val extEnd = minOf(hsEnd, pos + extensionsLen)

        while (pos + 4 <= extEnd) {
            val extType = readUInt16(data, pos)
            val extLen = readUInt16(data, pos + 2)
            pos += 4
            if (pos + extLen > extEnd) break

            if (extType == 0x0000 && extLen >= 5) {
                val listLen = readUInt16(data, pos)
                var sniPos = pos + 2
                val sniEnd = minOf(pos + extLen, sniPos + listLen)
                while (sniPos + 3 <= sniEnd) {
                    val nameType = data[sniPos].toInt() and 0xFF
                    val nameLen = readUInt16(data, sniPos + 1)
                    sniPos += 3
                    if (sniPos + nameLen > sniEnd) break
                    if (nameType == 0x00 && nameLen > 0) {
                        val host = String(data, sniPos, nameLen, Charsets.US_ASCII)
                        return TlsSniInfo(
                            hostStart = sniPos,
                            hostEnd = sniPos + nameLen,
                            hostName = host,
                        )
                    }
                    sniPos += nameLen
                }
            }
            pos += extLen
        }
        return null
    }

    /**
     * Plans contiguous, lossless [IntRange] chunks for a TLS ClientHello payload.
     * Fragments in [SocksDpiConfig.sniChunkSize]-byte chunks across the ClientHello header & SNI,
     * strictly guaranteeing at least 1 cut inside the SNI hostname when SNI length >= 2.
     */
    fun planClientHelloChunks(data: ByteArray, config: SocksDpiConfig): List<IntRange> {
        if (data.isEmpty()) return emptyList()
        if (!config.enabled || !config.splitInnerSni || data.size <= 1 || !isTlsClientHello(data)) {
            return listOf(data.indices)
        }
        val chunkSize = config.sniChunkSize.coerceIn(1, 32)
        val sni = findTlsSni(data)
        val cuts = sortedSetOf<Int>()

        // Fragment finely from record start through SNI extension (or first 128 bytes if SNI absent).
        // For standard ClientHellos (<= 512 bytes), chunk the entire record at sniChunkSize;
        // for large PQ ClientHellos (> 512 bytes), chunk finely through SNI + 16 bytes and emit the tail in larger slices.
        val fineEnd = when {
            data.size <= 512 -> data.size
            sni != null -> minOf(data.size, maxOf(sni.hostEnd + 16, 128))
            else -> minOf(data.size, 128)
        }

        var cursor = chunkSize
        while (cursor < fineEnd) {
            cuts.add(cursor)
            cursor += chunkSize
        }
        if (fineEnd < data.size) {
            cuts.add(fineEnd)
            var tailCursor = fineEnd + 256
            while (tailCursor < data.size) {
                cuts.add(tailCursor)
                tailCursor += 256
            }
        }

        // Guarantee at least one cut strictly inside the SNI hostname (hostStart + 1 .. hostEnd - 1)
        if (sni != null && sni.hostEnd - sni.hostStart >= 2) {
            val hasCutInsideSni = cuts.any { it > sni.hostStart && it < sni.hostEnd }
            if (!hasCutInsideSni) {
                val mid = sni.hostStart + ((sni.hostEnd - sni.hostStart) / 2).coerceAtLeast(1)
                if (mid in 1 until data.size) {
                    cuts.add(mid)
                }
            }
        }

        return buildRangesFromCuts(data.size, cuts.toList())
    }

    /**
     * Writes a SOCKS5 handshake frame (greeting / auth / CONNECT) with optional fragmentation.
     */
    fun writeHandshake(
        socket: Socket,
        output: OutputStream,
        data: ByteArray,
        config: SocksDpiConfig,
        socketPfdHolder: SocketPfdHolder? = null,
    ) {
        val chunks = planHandshakeChunks(data, config)
        writeChunks(
            socket = socket,
            output = output,
            data = data,
            chunks = chunks,
            config = config,
            allowDesync = false,
            socketPfdHolder = socketPfdHolder,
        )
    }

    /**
     * Writes the first inner application payload after SOCKS5 CONNECT succeeds.
     * If it is a TLS ClientHello and [SocksDpiConfig.splitInnerSni] is enabled,
     * applies SNI fragmentation and optional OOB / low-TTL desync.
     */
    fun writeInnerPayload(
        socket: Socket,
        output: OutputStream,
        data: ByteArray,
        config: SocksDpiConfig,
        socketPfdHolder: SocketPfdHolder? = null,
    ) {
        val chunks = planClientHelloChunks(data, config)
        val allowDesync = chunks.size > 1 && isTlsClientHello(data)
        writeChunks(
            socket = socket,
            output = output,
            data = data,
            chunks = chunks,
            config = config,
            allowDesync = allowDesync,
            socketPfdHolder = socketPfdHolder,
        )
    }

    /**
     * Executes chunked writes onto [output], flushing after each slice and applying
     * configured delay and optional OOB or low-TTL desync techniques.
     */
    fun writeChunks(
        socket: Socket,
        output: OutputStream,
        data: ByteArray,
        chunks: List<IntRange>,
        config: SocksDpiConfig,
        allowDesync: Boolean,
        socketPfdHolder: SocketPfdHolder? = null,
    ) {
        if (chunks.isEmpty()) return
        if (chunks.size == 1) {
            val r = chunks[0]
            output.write(data, r.first, r.last - r.first + 1)
            output.flush()
            return
        }

        val delayMs = config.splitDelayMs.coerceIn(0, 50).toLong()
        val useOob = allowDesync && config.desyncMethod == SocksDpiDesync.OOB
        val useLowTtl = allowDesync && config.desyncMethod == SocksDpiDesync.LOW_TTL && config.desyncTtl in 1..64
        val sni = if (allowDesync) findTlsSni(data) else null
        var delaysApplied = 0

        for ((index, range) in chunks.withIndex()) {
            val len = range.last - range.first + 1
            if (len <= 0) continue

            if (useOob && index == 1) {
                runCatching {
                    socket.sendUrgentData(0x00)
                }.onFailure { err ->
                    XrayEngineState.appendLog(
                        "WARN",
                        "SOCKS5 DPI OOB urgent byte failed (${err.message ?: err.javaClass.simpleName}); continuing with split.",
                    )
                }
            }

            if (useLowTtl && index == 0) {
                val applied = applyTemporaryLowTtl(socket, socketPfdHolder, config.desyncTtl) {
                    output.write(data, range.first, len)
                    output.flush()
                    if (delayMs > 0L) {
                        sleepQuietly(delayMs)
                        delaysApplied++
                    }
                }
                if (applied) continue
            }

            output.write(data, range.first, len)
            output.flush()

            if (delayMs > 0L && index < chunks.lastIndex) {
                val nearSni = sni != null && range.last >= sni.hostStart - 4 && range.first <= sni.hostEnd + 4
                val shouldDelay = !allowDesync || index < 3 || (nearSni && delaysApplied < MAX_DELAYED_CHUNKS_PER_HELLO)
                if (shouldDelay) {
                    sleepQuietly(delayMs)
                    delaysApplied++
                }
            }
        }
    }

    /**
     * Temporarily sets IP_TTL / IPV6_UNICAST_HOPS via Android Os.setsockoptInt for the block,
     * restoring default TTL (64) in `finally`. On any failure, logs a warning and returns false
     * so the caller falls back cleanly to standard TCP split.
     */
    private fun applyTemporaryLowTtl(
        socket: Socket,
        holder: SocketPfdHolder?,
        lowTtl: Int,
        action: () -> Unit,
    ): Boolean {
        val pfd = try {
            holder?.getOrCreate(socket) ?: ParcelFileDescriptor.fromSocket(socket)
        } catch (t: Throwable) {
            XrayEngineState.appendLog(
                "WARN",
                "SOCKS5 DPI low_ttl unavailable (${t.message ?: t.javaClass.simpleName}); falling back to split.",
            )
            return false
        }
        val fd = pfd.fileDescriptor
        val isIpv6 = socket.inetAddress is Inet6Address
        val level = if (isIpv6) OsConstants.IPPROTO_IPV6 else OsConstants.IPPROTO_IP
        val optName = if (isIpv6) OsConstants.IPV6_UNICAST_HOPS else OsConstants.IP_TTL

        return try {
            Os.setsockoptInt(fd, level, optName, lowTtl.coerceIn(1, 64))
            try {
                action()
            } finally {
                runCatching {
                    Os.setsockoptInt(fd, level, optName, DEFAULT_NORMAL_TTL)
                }
            }
            true
        } catch (t: Throwable) {
            runCatching {
                Os.setsockoptInt(fd, level, optName, DEFAULT_NORMAL_TTL)
            }
            XrayEngineState.appendLog(
                "WARN",
                "SOCKS5 DPI low_ttl setsockoptInt failed (${t.message ?: t.javaClass.simpleName}); falling back to split.",
            )
            false
        }
    }

    private fun buildRangesFromCuts(totalLength: Int, sortedCuts: List<Int>): List<IntRange> {
        val result = ArrayList<IntRange>(sortedCuts.size + 1)
        var start = 0
        for (cut in sortedCuts) {
            if (cut > start && cut < totalLength) {
                result.add(start until cut)
                start = cut
            }
        }
        if (start < totalLength) {
            result.add(start until totalLength)
        }
        return result
    }

    private fun readUInt16(data: ByteArray, offset: Int): Int {
        return ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}

/**
 * Holds an optional [ParcelFileDescriptor] obtained from [ParcelFileDescriptor.fromSocket]
 * for the lifetime of the socket so GC never finalizes it while the socket is open.
 */
class SocketPfdHolder {
    @Volatile
    private var pfd: ParcelFileDescriptor? = null

    fun getOrCreate(socket: Socket): ParcelFileDescriptor {
        return pfd ?: synchronized(this) {
            pfd ?: ParcelFileDescriptor.fromSocket(socket).also { pfd = it }
        }
    }

    fun closeAfterSocketClosed() {
        val current = pfd
        pfd = null
        if (current != null) {
            runCatching { current.close() }
        }
    }
}

/**
 * Local transparent SOCKS5 DPI/TSPU protection bridge (127.0.0.1:<ephemeral-port>).
 *
 * Lifecycle mirrors [SshTunnelBridge] and [TuicTunnelBridge]:
 *  - Started per active VPN/Proxy session when a SOCKS5 profile has `dpiBypassEnabled == true`.
 *  - Accepts SOCKS5 connections from Xray-core (`127.0.0.1:<localPort>`).
 *  - Opens a protected (`VpnService.protect` / underlying-network bound) TCP socket to the
 *    real SOCKS5 server with `TCP_NODELAY = true`.
 *  - Stage 1: fragments SOCKS5 greeting, RFC 1929 auth, and CONNECT request.
 *  - Stage 2: after CONNECT succeeds, inspects the first inner payload and fragments
 *    TLS ClientHello (cutting directly inside SNI) with optional OOB or low-TTL desync.
 *  - Stage 3: switches to a zero-allocation fast bidirectional copy loop.
 */
class SocksDpiBridge(
    private val profile: ProxyProfile,
    private val vpnService: VpnService? = null,
) {
    private val config: SocksDpiConfig = SocksDpiConfig.fromProfile(profile)
    private val running = AtomicBoolean(false)
    private val activeSockets: MutableSet<Socket> = ConcurrentHashMap.newKeySet()

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var workerPool: ExecutorService? = null

    @Volatile
    var localPort: Int = 0
        private set

    fun start(): Int {
        if (running.get() && localPort > 0) return localPort

        val server = ServerSocket(0, 128, InetAddress.getByName("127.0.0.1"))
        serverSocket = server
        localPort = server.localPort
        running.set(true)

        val pool = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "SocksDpiBridge-Worker").apply { isDaemon = true }
        }
        workerPool = pool

        acceptThread = Thread({
            while (running.get()) {
                val client = try {
                    server.accept()
                } catch (_: Throwable) {
                    if (!running.get()) break
                    continue
                }
                activeSockets.add(client)
                runCatching {
                    pool.execute {
                        handleClientConnection(client)
                    }
                }.onFailure {
                    activeSockets.remove(client)
                    runCatching { client.close() }
                }
            }
        }, "SocksDpiBridge-Accept").apply {
            isDaemon = true
            start()
        }

        XrayEngineState.appendLog(
            "INFO",
            "SOCKS5 DPI bridge active on 127.0.0.1:$localPort -> ${profile.serverAddress}:${profile.serverPort} " +
                "(preset=${config.preset}, splitHs=${config.splitHandshake}, splitSni=${config.splitInnerSni}, desync=${config.desyncMethod})",
        )
        return localPort
    }

    fun stop() {
        if (!running.getAndSet(false) && serverSocket == null) return
        val port = localPort
        localPort = 0
        runCatching { serverSocket?.close() }
        serverSocket = null

        val socketsSnapshot = activeSockets.toList()
        activeSockets.clear()
        socketsSnapshot.forEach { sock ->
            runCatching { sock.close() }
        }

        runCatching { acceptThread?.interrupt() }
        acceptThread = null

        runCatching { workerPool?.shutdownNow() }
        workerPool = null

        if (port > 0) {
            XrayEngineState.appendLog("INFO", "SOCKS5 DPI bridge stopped (was 127.0.0.1:$port).")
        }
    }

    private fun protectSocket(socket: Socket) {
        val service = vpnService ?: return
        if (service is XrayVpnService) {
            service.bindSocketToUnderlyingNetwork(socket)
        } else {
            service.protect(socket)
        }
    }

    private fun handleClientConnection(client: Socket) {
        var upstream: Socket? = null
        val pfdHolder = SocketPfdHolder()
        try {
            client.tcpNoDelay = true
            client.soTimeout = 30_000

            val remote = Socket()
            protectSocket(remote)
            remote.tcpNoDelay = true
            remote.connect(InetSocketAddress(profile.serverAddress, profile.serverPort), 10_000)
            remote.soTimeout = 30_000
            upstream = remote
            activeSockets.add(remote)

            val clientIn = client.getInputStream()
            val clientOut = client.getOutputStream()
            val remoteIn = remote.getInputStream()
            val remoteOut = remote.getOutputStream()

            // Stage 1: SOCKS5 Handshake Relay
            val firstByte = clientIn.read()
            if (firstByte == -1) return

            var connectSucceeded = false
            if (firstByte == 0x05) {
                val nMethods = readByteOrThrow(clientIn)
                val methods = readExact(clientIn, nMethods)
                val greeting = ByteArray(2 + nMethods).apply {
                    this[0] = 0x05
                    this[1] = nMethods.toByte()
                    System.arraycopy(methods, 0, this, 2, nMethods)
                }
                SocksDpiWriter.writeHandshake(remote, remoteOut, greeting, config, pfdHolder)

                // Server method selection reply (2 bytes)
                val methodReply = readExact(remoteIn, 2)
                clientOut.write(methodReply)
                clientOut.flush()
                if (methodReply[0].toInt() != 0x05 || (methodReply[1].toInt() and 0xFF) == 0xFF) {
                    return
                }

                // Optional RFC 1929 username/password subnegotiation
                if ((methodReply[1].toInt() and 0xFF) == 0x02) {
                    val authVer = readByteOrThrow(clientIn)
                    val uLen = readByteOrThrow(clientIn)
                    val uBytes = readExact(clientIn, uLen)
                    val pLen = readByteOrThrow(clientIn)
                    val pBytes = readExact(clientIn, pLen)
                    val authPacket = ByteArray(3 + uLen + pLen).apply {
                        this[0] = authVer.toByte()
                        this[1] = uLen.toByte()
                        System.arraycopy(uBytes, 0, this, 2, uLen)
                        this[2 + uLen] = pLen.toByte()
                        System.arraycopy(pBytes, 0, this, 3 + uLen, pLen)
                    }
                    SocksDpiWriter.writeHandshake(remote, remoteOut, authPacket, config, pfdHolder)

                    val authReply = readExact(remoteIn, 2)
                    clientOut.write(authReply)
                    clientOut.flush()
                    if (authReply[1].toInt() != 0x00) {
                        return
                    }
                }

                // Client SOCKS5 request (CONNECT / BIND / UDP ASSOCIATE)
                val reqHeader = readExact(clientIn, 4)
                val cmd = reqHeader[1].toInt() and 0xFF
                val atyp = reqHeader[3].toInt() and 0xFF
                val reqTail = readSocks5AddressAndPort(clientIn, atyp)
                val reqPacket = ByteArray(4 + reqTail.size).apply {
                    System.arraycopy(reqHeader, 0, this, 0, 4)
                    System.arraycopy(reqTail, 0, this, 4, reqTail.size)
                }
                SocksDpiWriter.writeHandshake(remote, remoteOut, reqPacket, config, pfdHolder)

                // Server SOCKS5 reply
                val repHeader = readExact(remoteIn, 4)
                val repCode = repHeader[1].toInt() and 0xFF
                val repAtyp = repHeader[3].toInt() and 0xFF
                val repTail = readSocks5AddressAndPort(remoteIn, repAtyp)
                clientOut.write(repHeader)
                clientOut.write(repTail)
                clientOut.flush()

                if (repCode != 0x00) {
                    return
                }
                connectSucceeded = (cmd == 0x01)
            } else {
                // Non-SOCKS5 fallback: forward initial byte transparently
                remoteOut.write(firstByte)
                remoteOut.flush()
            }

            // Clear handshake read timeout for long-lived proxied streams
            client.soTimeout = 0
            remote.soTimeout = 0

            // Start server -> client fast copy immediately so server-speaks-first protocols never stall
            val pool = workerPool
            val reverseFuture = if (pool != null && !pool.isShutdown) {
                pool.submit {
                    fastCopy(remoteIn, clientOut)
                    runCatching { client.shutdownOutput() }
                }
            } else {
                null
            }

            // Stage 2: First inner client payload inspection (TLS ClientHello SNI split)
            val firstBuf = ByteArray(16384)
            val firstRead = clientIn.read(firstBuf)
            if (firstRead > 0) {
                if (connectSucceeded && config.splitInnerSni && firstBuf[0].toInt() == 0x16) {
                    val assembled = assembleInitialTlsRecordIfNeeded(clientIn, firstBuf, firstRead)
                    SocksDpiWriter.writeInnerPayload(remote, remoteOut, assembled, config, pfdHolder)
                } else {
                    remoteOut.write(firstBuf, 0, firstRead)
                    remoteOut.flush()
                }
            }

            // Stage 3: Fast path bidirectional relay (zero extra allocations)
            if (firstRead > 0) {
                fastCopy(clientIn, remoteOut, firstBuf)
            }
            runCatching { remote.shutdownOutput() }
            runCatching { reverseFuture?.get() }
        } catch (_: Throwable) {
            // Normal connection teardown or timeout
        } finally {
            activeSockets.remove(client)
            upstream?.let { activeSockets.remove(it) }
            runCatching { upstream?.close() }
            runCatching { client.close() }
            pfdHolder.closeAfterSocketClosed()
        }
    }

    /**
     * If a TLS ClientHello header arrived partially across loopback TCP segments,
     * reads the remaining bytes of that single TLS record (capped at 16 KB) so SNI
     * inspection sees the complete ClientHello before fragmentation.
     */
    private fun assembleInitialTlsRecordIfNeeded(
        input: InputStream,
        initialBuf: ByteArray,
        initialRead: Int,
    ): ByteArray {
        if (initialRead < 5) {
            return initialBuf.copyOf(initialRead)
        }
        val contentType = initialBuf[0].toInt() and 0xFF
        val verMajor = initialBuf[1].toInt() and 0xFF
        if (contentType != 0x16 || verMajor != 0x03) {
            return initialBuf.copyOf(initialRead)
        }
        val recordLen = ((initialBuf[3].toInt() and 0xFF) shl 8) or (initialBuf[4].toInt() and 0xFF)
        val expectedTotal = 5 + recordLen
        if (expectedTotal <= initialRead || expectedTotal > 16384) {
            return initialBuf.copyOf(initialRead)
        }
        val out = ByteArray(expectedTotal)
        System.arraycopy(initialBuf, 0, out, 0, initialRead)
        var offset = initialRead
        while (offset < expectedTotal) {
            val n = input.read(out, offset, expectedTotal - offset)
            if (n <= 0) return out.copyOf(offset)
            offset += n
        }
        return out
    }

    private fun readSocks5AddressAndPort(input: InputStream, atyp: Int): ByteArray {
        val baos = ByteArrayOutputStream(32)
        when (atyp) {
            0x01 -> baos.write(readExact(input, 4)) // IPv4
            0x03 -> {
                val domainLen = readByteOrThrow(input)
                baos.write(domainLen)
                baos.write(readExact(input, domainLen))
            }
            0x04 -> baos.write(readExact(input, 16)) // IPv6
            else -> throw EOFException("Unsupported SOCKS5 ATYP: $atyp")
        }
        baos.write(readExact(input, 2)) // Port
        return baos.toByteArray()
    }

    private fun readByteOrThrow(input: InputStream): Int {
        val b = input.read()
        if (b < 0) throw EOFException("Unexpected EOF in SOCKS5 stream")
        return b
    }

    private fun readExact(input: InputStream, len: Int): ByteArray {
        val buf = ByteArray(len)
        var offset = 0
        while (offset < len) {
            val n = input.read(buf, offset, len - offset)
            if (n < 0) throw EOFException("Unexpected EOF reading $len bytes")
            offset += n
        }
        return buf
    }

    private fun fastCopy(input: InputStream, output: OutputStream, reusableBuf: ByteArray = ByteArray(16384)) {
        try {
            while (true) {
                val n = input.read(reusableBuf)
                if (n <= 0) break
                output.write(reusableBuf, 0, n)
                output.flush()
            }
        } catch (_: Throwable) {
            // Stream closed
        }
    }
}
