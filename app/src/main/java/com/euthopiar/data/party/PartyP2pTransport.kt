package com.euthopiar.data.party

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal val partyJson = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
}

/**
 * Lightweight embedded RFC-6455 WebSocket + HTTP `/preview` server running on the
 * Watch Party host device. No external server or Supabase required.
 */
internal class PartyP2pServer(
    private val onClientMessage: (peerId: String, text: String) -> Unit,
    private val onClientDisconnected: (peerId: String) -> Unit,
    private val onPreviewRequested: () -> PartyPreview,
) {
    companion object {
        const val DEFAULT_PORT = 47890
        const val DISCOVERY_UDP_PORT = 47891
        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
    }

    private var serverSocket: ServerSocket? = null
    private var udpSocket: DatagramSocket? = null
    private val running = AtomicBoolean(false)
    private var acceptThread: Thread? = null
    private var udpThread: Thread? = null
    private val peers = ConcurrentHashMap<String, PeerConnection>()
    @Volatile
    var roomCode: String = ""

    val boundPort: Int
        get() = serverSocket?.localPort ?: DEFAULT_PORT

    fun start(preferredPort: Int = DEFAULT_PORT, code: String = ""): Int {
        if (running.get()) return boundPort
        roomCode = code
        val socket = runCatching {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(preferredPort), 32)
            }
        }.getOrElse {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(0), 32)
            }
        }
        serverSocket = socket
        running.set(true)
        acceptThread = Thread({
            while (running.get()) {
                val client = try {
                    socket.accept()
                } catch (_: Throwable) {
                    if (!running.get()) break
                    continue
                }
                Thread({
                    handleConnection(client)
                }, "euthopiar-party-peer").apply { isDaemon = true }.start()
            }
        }, "euthopiar-party-accept").apply {
            isDaemon = true
            start()
        }
        startUdpDiscoveryResponder(socket.localPort)
        return socket.localPort
    }

    private fun startUdpDiscoveryResponder(wsPort: Int) {
        udpThread = Thread({
            runCatching {
                val udp = DatagramSocket(DISCOVERY_UDP_PORT).apply {
                    reuseAddress = true
                    broadcast = true
                }
                udpSocket = udp
                val buf = ByteArray(256)
                while (running.get()) {
                    val packet = DatagramPacket(buf, buf.size)
                    udp.receive(packet)
                    val msg = String(packet.data, 0, packet.length, Charsets.UTF_8).trim()
                    if (msg == "EUTHOPIAR_PARTY_PING:$roomCode" && roomCode.isNotBlank()) {
                        val reply = "EUTHOPIAR_PARTY_HERE:$roomCode:$wsPort".toByteArray(Charsets.UTF_8)
                        udp.send(DatagramPacket(reply, reply.size, packet.address, packet.port))
                    }
                }
            }
        }, "euthopiar-party-udp").apply {
            isDaemon = true
            start()
        }
    }

    fun sendTo(peerId: String, text: String) {
        peers[peerId]?.sendText(text)
    }

    fun broadcast(text: String, excludePeerId: String? = null) {
        for ((id, conn) in peers) {
            if (id != excludePeerId) {
                conn.sendText(text)
            }
        }
    }

    fun closePeer(peerId: String) {
        peers.remove(peerId)?.close()
    }

    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        runCatching { udpSocket?.close() }
        serverSocket = null
        udpSocket = null
        peers.values.forEach { it.close() }
        peers.clear()
    }

    private fun handleConnection(socket: Socket) {
        var peerId: String? = null
        try {
            socket.tcpNoDelay = true
            socket.soTimeout = 0
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()

            val requestLine = readLine(input) ?: return
            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] =
                        line.substring(colon + 1).trim()
                }
            }

            if (requestLine.startsWith("GET /preview")) {
                val previewJson = partyJson.encodeToString(onPreviewRequested())
                val body = previewJson.toByteArray(Charsets.UTF_8)
                val response = buildString {
                    append("HTTP/1.1 200 OK\r\n")
                    append("Content-Type: application/json; charset=utf-8\r\n")
                    append("Content-Length: ${body.size}\r\n")
                    append("Connection: close\r\n\r\n")
                }.toByteArray(Charsets.UTF_8)
                output.write(response)
                output.write(body)
                output.flush()
                return
            }

            val wsKey = headers["sec-websocket-key"]
            if (wsKey.isNullOrBlank()) {
                output.write("HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n".toByteArray())
                output.flush()
                return
            }

            val acceptHash = MessageDigest.getInstance("SHA-1")
                .digest((wsKey + WS_GUID).toByteArray(Charsets.UTF_8))
            val acceptKey = Base64.getEncoder().encodeToString(acceptHash)

            val handshake = buildString {
                append("HTTP/1.1 101 Switching Protocols\r\n")
                append("Upgrade: websocket\r\n")
                append("Connection: Upgrade\r\n")
                append("Sec-WebSocket-Accept: $acceptKey\r\n\r\n")
            }
            output.write(handshake.toByteArray(Charsets.UTF_8))
            output.flush()

            val assignedId = "peer-${System.nanoTime()}"
            peerId = assignedId
            val conn = PeerConnection(assignedId, socket, output)
            peers[assignedId] = conn

            while (running.get() && !socket.isClosed) {
                val frame = readFrame(input) ?: break
                when (frame.opcode) {
                    0x1 -> {
                        val text = String(frame.payload, Charsets.UTF_8)
                        onClientMessage(assignedId, text)
                    }
                    0x8 -> {
                        conn.sendFrame(0x8, ByteArray(0))
                        break
                    }
                    0x9 -> {
                        conn.sendFrame(0xA, frame.payload)
                    }
                }
            }
        } catch (_: Throwable) {
            // Peer closed or errored
        } finally {
            if (peerId != null) {
                peers.remove(peerId)
                onClientDisconnected(peerId)
            }
            runCatching { socket.close() }
        }
    }

    private fun readLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) return if (buf.size() == 0) null else buf.toString("UTF-8")
            if (b == '\n'.code) {
                val raw = buf.toByteArray()
                val len = if (prev == '\r'.code && raw.isNotEmpty()) raw.size - 1 else raw.size
                return String(raw, 0, len, Charsets.UTF_8)
            }
            buf.write(b)
            prev = b
        }
    }

    private data class WsFrame(val opcode: Int, val payload: ByteArray)

    private fun readFrame(input: InputStream): WsFrame? {
        val b0 = input.read()
        if (b0 == -1) return null
        val b1 = input.read()
        if (b1 == -1) return null

        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        var length = (b1 and 0x7F).toLong()
        if (length == 126L) {
            val hi = input.read()
            val lo = input.read()
            if (hi == -1 || lo == -1) return null
            length = ((hi shl 8) or lo).toLong()
        } else if (length == 127L) {
            var acc = 0L
            repeat(8) {
                val b = input.read()
                if (b == -1) return null
                acc = (acc shl 8) or (b.toLong() and 0xFFL)
            }
            length = acc
        }
        if (length < 0L || length > 2_000_000L) throw EOFException("Frame too large: $length")

        val maskKey = if (masked) {
            ByteArray(4).also { readFully(input, it) }
        } else null

        val payload = ByteArray(length.toInt())
        readFully(input, payload)
        if (maskKey != null) {
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor maskKey[i % 4].toInt()).toByte()
            }
        }
        return WsFrame(opcode, payload)
    }

    private fun readFully(input: InputStream, dest: ByteArray) {
        var offset = 0
        while (offset < dest.size) {
            val read = input.read(dest, offset, dest.size - offset)
            if (read == -1) throw EOFException("Unexpected EOF")
            offset += read
        }
    }

    private class PeerConnection(
        val id: String,
        private val socket: Socket,
        private val output: OutputStream,
    ) {
        private val writeLock = Any()

        fun sendText(text: String) {
            sendFrame(0x1, text.toByteArray(Charsets.UTF_8))
        }

        fun sendFrame(opcode: Int, payload: ByteArray) {
            synchronized(writeLock) {
                runCatching {
                    val header = ByteArrayOutputStream()
                    header.write(0x80 or (opcode and 0x0F))
                    val len = payload.size
                    when {
                        len <= 125 -> header.write(len)
                        len <= 65535 -> {
                            header.write(126)
                            header.write((len ushr 8) and 0xFF)
                            header.write(len and 0xFF)
                        }
                        else -> {
                            header.write(127)
                            val longLen = len.toLong()
                            for (shift in 56 downTo 0 step 8) {
                                header.write(((longLen ushr shift) and 0xFFL).toInt())
                            }
                        }
                    }
                    output.write(header.toByteArray())
                    output.write(payload)
                    output.flush()
                }
            }
        }

        fun close() {
            runCatching { socket.close() }
        }
    }
}

/**
 * OkHttp WebSocket client for connecting directly to a Watch Party host peer.
 */
internal class PartyP2pClient(
    private val host: String,
    private val port: Int,
    private val onOpen: () -> Unit,
    private val onMessage: (String) -> Unit,
    private val onClosed: (reason: String?) -> Unit,
) {
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var webSocket: WebSocket? = null

    fun connect() {
        val request = Request.Builder()
            .url("ws://$host:$port/party")
            .build()
        webSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                onOpen()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                onMessage(text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                onClosed(reason.ifBlank { null })
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                onClosed(t.message)
            }
        })
    }

    fun send(text: String): Boolean = webSocket?.send(text) == true

    fun close() {
        runCatching { webSocket?.close(1000, "left") }
        webSocket = null
        httpClient.dispatcher.executorService.shutdown()
    }

    companion object {
        suspend fun resolveThreeDigitCodeOnLan(code: String): Pair<String, Int>? = withContext(Dispatchers.IO) {
            runCatching {
                DatagramSocket().use { socket ->
                    socket.broadcast = true
                    socket.soTimeout = 1_500
                    val payload = "EUTHOPIAR_PARTY_PING:$code".toByteArray(Charsets.UTF_8)
                    val broadcastAddr = InetAddress.getByName("255.255.255.255")
                    socket.send(DatagramPacket(payload, payload.size, broadcastAddr, PartyP2pServer.DISCOVERY_UDP_PORT))
                    val buf = ByteArray(256)
                    val resp = DatagramPacket(buf, buf.size)
                    socket.receive(resp)
                    val text = String(resp.data, 0, resp.length, Charsets.UTF_8).trim()
                    val prefix = "EUTHOPIAR_PARTY_HERE:$code:"
                    if (text.startsWith(prefix)) {
                        val port = text.removePrefix(prefix).toIntOrNull() ?: return@use null
                        val host = resp.address?.hostAddress ?: return@use null
                        host to port
                    } else null
                }
            }.getOrNull()
        }

        suspend fun fetchPreview(host: String, port: Int): PartyPreview? = withContext(Dispatchers.IO) {
            val client = OkHttpClient.Builder()
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(3, TimeUnit.SECONDS)
                .build()
            runCatching {
                val req = Request.Builder().url("http://$host:$port/preview").build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val body = resp.body?.string() ?: return@use null
                    partyJson.decodeFromString(PartyPreview.serializer(), body)
                }
            }.getOrNull()
        }
    }
}

/**
 * LAN/Wi-Fi NSD auto-discovery for nearby Watch Party rooms (`_euthopiar-party._tcp.`).
 */
internal class PartyNsdDiscovery(context: Context) {
    companion object {
        private const val SERVICE_TYPE = "_euthopiar-party._tcp."
    }

    private val appContext = context.applicationContext
    private val nsdManager: NsdManager? =
        runCatching { appContext.getSystemService(Context.NSD_SERVICE) as? NsdManager }.getOrNull()
    private val wifiManager: WifiManager? =
        runCatching { appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager }.getOrNull()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val nsdExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "euthopiar-party-nsd").apply { isDaemon = true }
    }

    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private val resolveChannel = Channel<NsdServiceInfo>(Channel.UNLIMITED)
    private var resolveJob: Job? = null

    private val _rooms = MutableStateFlow<List<DiscoveredPartyRoom>>(emptyList())
    val rooms: StateFlow<List<DiscoveredPartyRoom>> = _rooms.asStateFlow()

    private val _isDiscovering = MutableStateFlow(false)
    val isDiscovering: StateFlow<Boolean> = _isDiscovering.asStateFlow()

    fun registerRoom(code: String, port: Int, hostName: String, mediaTitle: String) {
        unregisterRoom()
        val manager = nsdManager ?: return
        val serviceInfo = NsdServiceInfo().apply {
            serviceName = "Euthopiar-${code.take(11)}"
            serviceType = SERVICE_TYPE
            this.port = port
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                setAttribute("code", code)
                setAttribute("host", hostName.take(32))
                setAttribute("title", mediaTitle.take(48))
            }
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {}
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
            override fun onServiceUnregistered(info: NsdServiceInfo) {}
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
        }
        registrationListener = listener
        runCatching {
            manager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        }
    }

    fun unregisterRoom() {
        val manager = nsdManager ?: return
        val listener = registrationListener ?: return
        registrationListener = null
        runCatching { manager.unregisterService(listener) }
    }

    fun startDiscovery(durationMs: Long = 15_000L) {
        stopDiscovery()
        val manager = nsdManager ?: return
        acquireMulticastLock()
        _rooms.value = emptyList()
        _isDiscovering.value = true

        resolveJob = scope.launch {
            for (info in resolveChannel) {
                if (!isActive) break
                resolveService(manager, info)
            }
        }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (serviceInfo.serviceType?.contains("euthopiar-party") == true) {
                    resolveChannel.trySend(serviceInfo)
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                _rooms.value = _rooms.value.filterNot { it.serviceName == serviceInfo.serviceName }
            }

            override fun onDiscoveryStopped(serviceType: String) {
                _isDiscovering.value = false
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                _isDiscovering.value = false
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                _isDiscovering.value = false
            }
        }
        discoveryListener = listener
        runCatching {
            manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure {
            _isDiscovering.value = false
        }

        scope.launch {
            delay(durationMs)
            stopDiscovery()
        }
    }

    fun stopDiscovery() {
        val manager = nsdManager
        val listener = discoveryListener
        discoveryListener = null
        if (manager != null && listener != null) {
            runCatching { manager.stopServiceDiscovery(listener) }
        }
        resolveJob?.cancel()
        resolveJob = null
        _isDiscovering.value = false
        releaseMulticastLock()
    }

    @Suppress("DEPRECATION")
    private fun resolveService(manager: NsdManager, serviceInfo: NsdServiceInfo) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching {
                manager.registerServiceInfoCallback(
                    serviceInfo,
                    nsdExecutor,
                    object : NsdManager.ServiceInfoCallback {
                        override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {}
                        override fun onServiceUpdated(info: NsdServiceInfo) {
                            handleResolved(info)
                            runCatching { manager.unregisterServiceInfoCallback(this) }
                        }
                        override fun onServiceLost() {}
                        override fun onServiceInfoCallbackUnregistered() {}
                    },
                )
            }
        } else {
            runCatching {
                manager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {}
                    override fun onServiceResolved(info: NsdServiceInfo) {
                        handleResolved(info)
                    }
                })
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun handleResolved(info: NsdServiceInfo) {
        val hostAddr = info.host?.hostAddress ?: return
        val port = info.port.takeIf { it > 0 } ?: return
        val attrs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) info.attributes else emptyMap()
        val code = attrs["code"]?.let { String(it, Charsets.UTF_8) }
            ?: info.serviceName.removePrefix("Euthopiar-").take(3)
        val hostName = attrs["host"]?.let { String(it, Charsets.UTF_8) }.orEmpty()
        val mediaTitle = attrs["title"]?.let { String(it, Charsets.UTF_8) }.orEmpty()

        val room = DiscoveredPartyRoom(
            serviceName = info.serviceName,
            code = code,
            host = hostAddr,
            port = port,
            hostName = hostName,
            mediaTitle = mediaTitle,
        )
        val current = _rooms.value.filterNot { it.host == room.host && it.port == room.port }
        _rooms.value = current + room
    }

    private fun acquireMulticastLock() {
        runCatching {
            if (multicastLock == null) {
                multicastLock = wifiManager?.createMulticastLock("euthopiar-party-nsd")?.apply {
                    setReferenceCounted(false)
                }
            }
            if (multicastLock?.isHeld == false) {
                multicastLock?.acquire()
            }
        }
    }

    private fun releaseMulticastLock() {
        runCatching {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        }
    }
}
