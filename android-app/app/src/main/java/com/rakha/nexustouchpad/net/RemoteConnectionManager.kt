package com.rakha.nexustouchpad.net

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class ConnectionUiState(
    val isConnected: Boolean,
    val isConnecting: Boolean,
    val hostName: String,
    val transportMode: String,
    val latencyMs: Long,
    val statusMessage: String
)

private const val MODE_LAN = "LAN Direct (<2ms)"
private const val MODE_RELAY = "Cloud Relay"
private const val HOST_TIMEOUT_MS = 8_000L
private const val LAN_RACE_MS = 600L
private const val LAN_STALE_MS = 3_000L
private const val RELAY_STALE_MS = 8_000L

private fun idleState(message: String) =
    ConnectionUiState(false, false, "", "", -1L, message)

private fun nowMs() = System.nanoTime() / 1_000_000L

private fun CoroutineScope.closeOnCancel(close: () -> Unit): Job =
    launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            close()
        }
    }

class RemoteConnectionManager(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences("nexus_prefs", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()

    @Volatile
    private var session: Session? = null

    private val _state = MutableStateFlow(idleState("Disconnected"))
    val stateFlow: StateFlow<ConnectionUiState> = _state.asStateFlow()

    fun getSavedAppId(): String = prefs.getString("appId", "").orEmpty()

    fun getSavedPin(): String = prefs.getString("pin", "").orEmpty()

    fun connect(appId: String, pin: String) {
        val id = appId.filter { it in '0'..'9' }
        val code = pin.filter { it in '0'..'9' }
        synchronized(lock) {
            stopLocked()
            if (id.length != 6 || code.length != 4) {
                _state.value = idleState("App ID must be 6 digits and PIN 4 digits")
                return
            }
            val next = Session(id, code)
            session = next
            _state.value = ConnectionUiState(false, true, "", "", -1L, "Looking for PC...")
            next.job.start()
        }
    }

    fun disconnect() {
        synchronized(lock) {
            stopLocked()
            _state.value = idleState("Disconnected")
        }
    }

    fun sendMouse(buttons: Int, dx: Int, dy: Int, wheelY: Int, wheelX: Int = 0) {
        val current = session ?: return
        var x = dx
        var y = dy
        var wx = wheelX
        var wy = wheelY
        var packets = 0
        do {
            val sx = x.coerceIn(-127, 127)
            val sy = y.coerceIn(-127, 127)
            val swx = wx.coerceIn(-127, 127)
            val swy = wy.coerceIn(-127, 127)
            current.enqueue(ProtocolContract.mouse(buttons, sx, sy, swx, swy))
            x -= sx
            y -= sy
            wx -= swx
            wy -= swy
            packets++
        } while ((x != 0 || y != 0 || wx != 0 || wy != 0) && packets < 16)
    }

    fun sendZoom(delta: Int) {
        if (delta != 0) session?.enqueue(ProtocolContract.zoom(delta))
    }

    fun sendShortcut(actionCode: Int) {
        if (actionCode in ProtocolContract.ACTION_NEXT_SLIDE..ProtocolContract.ACTION_BACKSPACE) {
            session?.enqueue(ProtocolContract.shortcut(actionCode))
        }
    }

    fun sendText(text: String) {
        val current = session ?: return
        ProtocolContract.textPackets(text).forEach(current::enqueue)
    }

    fun release() {
        disconnect()
        scope.cancel()
    }

    private fun stopLocked() {
        session?.job?.cancel()
        session = null
    }

    private inner class Session(val appId: String, val pin: String) {
        private val outbox = Channel<ByteArray>(256, BufferOverflow.DROP_OLDEST)
        private val firstHost = CompletableDeferred<HostInfo>()
        private val pendingPings = ConcurrentHashMap<Long, Boolean>()
        private val lanLock = Any()

        @Volatile private var live = false
        @Volatile private var brokerReached = false
        @Volatile private var mqtt: MqttLite? = null
        @Volatile private var udp: DatagramSocket? = null
        @Volatile private var host: HostInfo? = null
        @Volatile private var candidates: List<InetAddress> = emptyList()
        @Volatile private var lanPeer: InetAddress? = null
        @Volatile private var lanSeenAt = 0L
        @Volatile private var relaySeenAt = 0L
        @Volatile private var saved = false
        @Volatile private var latency = -1L

        val job: Job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                coroutineScope { runSession(this) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail("Connection error: ${e.message}")
            }
        }

        fun enqueue(packet: ByteArray) {
            if (live) outbox.trySend(packet)
        }

        private suspend fun runSession(owner: CoroutineScope) {
            val socket = DatagramSocket()
            owner.closeOnCancel { socket.close() }
            udp = socket
            owner.launch { udpReceiveLoop(this, socket) }
            owner.launch { mqttLoop(this) }

            val info = withTimeoutOrNull(HOST_TIMEOUT_MS) { firstHost.await() }
            if (info == null) {
                fail(
                    if (brokerReached) "PC offline or App ID not found"
                    else "Cannot reach relay server, check internet"
                )
                return
            }
            if (info.pin != pin) {
                fail("Wrong PIN")
                return
            }
            publishState(
                ConnectionUiState(false, true, info.hostName, "", -1L, "Probing local network...")
            )

            withTimeoutOrNull(LAN_RACE_MS) {
                while (lanPeer == null) {
                    probeLan()
                    delay(150)
                }
            }

            live = true
            owner.launch { senderLoop() }
            heartbeatLoop(owner)
        }

        private suspend fun udpReceiveLoop(owner: CoroutineScope, socket: DatagramSocket) {
            val buffer = ByteArray(64)
            val packet = DatagramPacket(buffer, buffer.size)
            while (owner.isActive) {
                try {
                    packet.length = buffer.size
                    socket.receive(packet)
                } catch (e: IOException) {
                    if (socket.isClosed) return
                    delay(100)
                    continue
                }
                val sentAt = ProtocolContract.parsePong(buffer, packet.length) ?: continue
                if (pendingPings[sentAt] != true) continue
                val from = packet.address ?: continue
                if (from !in candidates) continue
                val rtt = (System.nanoTime() - sentAt) / 1_000_000L
                if (rtt > LAN_RACE_MS) continue
                synchronized(lanLock) {
                    if (lanPeer == null) lanPeer = from
                    if (lanPeer == from) {
                        lanSeenAt = nowMs()
                        latency = rtt
                    }
                }
                refresh()
            }
        }

        private suspend fun mqttLoop(owner: CoroutineScope) {
            var backoff = 500L
            while (owner.isActive) {
                val client = MqttLite()
                val guard = owner.closeOnCancel { client.close() }
                var keepAlive: Job? = null
                try {
                    client.open("nt" + UUID.randomUUID().toString().replace("-", "").take(20))
                    brokerReached = true
                    client.subscribe(ProtocolContract.ackTopic(appId, pin))
                    client.subscribe(ProtocolContract.hostTopic(appId))
                    mqtt = client
                    backoff = 500L
                    keepAlive = owner.launch {
                        while (isActive) {
                            delay(15_000)
                            try {
                                client.pingRequest()
                            } catch (e: IOException) {
                                client.close()
                            }
                        }
                    }
                    while (owner.isActive) {
                        val (topic, payload) = client.readMessage() ?: continue
                        onRelayMessage(topic, payload)
                    }
                } catch (e: IOException) {
                    // Fall through to reconnect.
                } finally {
                    if (mqtt === client) mqtt = null
                    keepAlive?.cancel()
                    guard.cancel()
                }
                refresh()
                delay(backoff)
                backoff = (backoff * 2).coerceAtMost(5_000L)
            }
        }

        private fun onRelayMessage(topic: String, payload: ByteArray) {
            when (topic) {
                ProtocolContract.hostTopic(appId) -> {
                    val info = ProtocolContract.parseHostInfo(payload) ?: return
                    if (firstHost.isCompleted && info.pin != pin) {
                        fail("PIN changed on PC")
                        return
                    }
                    host = info
                    candidates = info.ips.map { InetAddress.getByName(it) }
                    firstHost.complete(info)
                }
                ProtocolContract.ackTopic(appId, pin) -> {
                    val sentAt = ProtocolContract.parsePong(payload, payload.size) ?: return
                    if (pendingPings[sentAt] != false) return
                    relaySeenAt = nowMs()
                    if (lanPeer == null) latency = (System.nanoTime() - sentAt) / 1_000_000L
                    refresh()
                }
            }
        }

        private fun newPing(overLan: Boolean): ByteArray {
            val timestamp = System.nanoTime()
            pendingPings[timestamp] = overLan
            return ProtocolContract.ping(timestamp, pin)
        }

        private fun probeLan() {
            val port = host?.udpPort ?: return
            val ping = newPing(true)
            candidates.forEach { sendUdp(ping, it, port) }
        }

        private fun sendUdp(data: ByteArray, address: InetAddress, port: Int): Boolean {
            val socket = udp ?: return false
            return try {
                socket.send(DatagramPacket(data, data.size, address, port))
                true
            } catch (e: IOException) {
                false
            }
        }

        private fun sendRelay(data: ByteArray) {
            val client = mqtt ?: return
            try {
                client.publish(ProtocolContract.cmdTopic(appId, pin), data)
            } catch (e: IOException) {
                client.close()
            }
        }

        private fun dropLan() {
            synchronized(lanLock) {
                lanPeer = null
                latency = -1L
            }
        }

        private fun transmit(packet: ByteArray): Boolean {
            val peer = lanPeer
            val port = host?.udpPort ?: ProtocolContract.DEFAULT_UDP_PORT
            if (peer != null) {
                if (sendUdp(packet, peer, port)) return true
                dropLan()
            }
            sendRelay(packet)
            return false
        }

        private suspend fun senderLoop() {
            var carry: ByteArray? = null
            while (true) {
                var packet = carry ?: outbox.receive()
                carry = null
                while (ProtocolContract.isMouse(packet)) {
                    val next = outbox.tryReceive().getOrNull() ?: break
                    val merged = ProtocolContract.mergeMouse(packet, next)
                    if (merged == null) {
                        carry = next
                        break
                    }
                    packet = merged
                }
                val viaLan = transmit(packet)
                if (!viaLan && ProtocolContract.isMouse(packet)) delay(10)
            }
        }

        private suspend fun heartbeatLoop(owner: CoroutineScope) {
            var tick = 0
            while (owner.isActive) {
                val cutoff = System.nanoTime() - 10_000_000_000L
                pendingPings.keys.removeAll { it < cutoff }

                val peer = lanPeer
                if (peer != null) {
                    if (nowMs() - lanSeenAt > LAN_STALE_MS) {
                        dropLan()
                    } else {
                        sendUdp(newPing(true), peer, host?.udpPort ?: ProtocolContract.DEFAULT_UDP_PORT)
                    }
                }
                if (lanPeer == null) {
                    if (tick % 2 == 0) sendRelay(newPing(false))
                    if (tick % 3 == 2) probeLan()
                }
                refresh()
                tick++
                delay(1_000)
            }
        }

        private fun refresh() {
            if (!live) return
            val info = host ?: return
            val onLan = lanPeer != null
            val relayOk = mqtt != null && relaySeenAt != 0L &&
                nowMs() - relaySeenAt < RELAY_STALE_MS
            val connected = onLan || relayOk
            if (connected && !saved && session === this) {
                saved = true
                prefs.edit().putString("appId", appId).putString("pin", pin).apply()
            }
            val message = when {
                onLan -> "Connected directly to ${info.hostName}"
                mqtt == null -> "Reconnecting to relay..."
                !relayOk -> "Waiting for PC reply..."
                else -> "Connected to ${info.hostName} via relay"
            }
            publishState(
                ConnectionUiState(
                    isConnected = connected,
                    isConnecting = !connected,
                    hostName = info.hostName,
                    transportMode = if (onLan) MODE_LAN else MODE_RELAY,
                    latencyMs = if (connected) latency else -1L,
                    statusMessage = message
                )
            )
        }

        private fun publishState(state: ConnectionUiState) {
            synchronized(lock) {
                if (session === this) _state.value = state
            }
        }

        private fun fail(message: String) {
            synchronized(lock) {
                if (session === this) {
                    session = null
                    _state.value = idleState(message)
                }
            }
            job.cancel()
        }
    }
}

private class MqttLite {
    private val socket = Socket()
    private val writeLock = Any()
    private lateinit var input: DataInputStream
    private lateinit var output: OutputStream

    fun open(clientId: String) {
        socket.tcpNoDelay = true
        socket.connect(
            InetSocketAddress(ProtocolContract.BROKER_HOST, ProtocolContract.BROKER_PORT),
            5_000
        )
        socket.soTimeout = 5_000
        input = DataInputStream(BufferedInputStream(socket.getInputStream()))
        output = socket.getOutputStream()

        val body = ByteArrayOutputStream()
        body.writeUtf("MQTT")
        body.write(4)
        body.write(0x02)
        body.write(0)
        body.write(30)
        body.writeUtf(clientId)
        send(0x10, body.toByteArray())

        val (header, ack) = readPacket()
        if (header shr 4 != 2 || ack.size < 2 || ack[1].toInt() != 0) {
            throw IOException("Broker refused connection")
        }
        socket.soTimeout = 45_000
    }

    fun subscribe(topic: String) {
        val body = ByteArrayOutputStream()
        body.write(0)
        body.write(1)
        body.writeUtf(topic)
        body.write(0)
        send(0x82, body.toByteArray())
    }

    fun publish(topic: String, payload: ByteArray) {
        val body = ByteArrayOutputStream()
        body.writeUtf(topic)
        body.write(payload, 0, payload.size)
        send(0x30, body.toByteArray())
    }

    fun pingRequest() = send(0xC0, ByteArray(0))

    fun readMessage(): Pair<String, ByteArray>? {
        val (header, body) = readPacket()
        if (header shr 4 != 3) return null
        if (body.size < 2) throw IOException("Malformed PUBLISH")
        val length = ((body[0].toInt() and 0xFF) shl 8) or (body[1].toInt() and 0xFF)
        var offset = 2 + length
        if ((header shr 1) and 0x03 > 0) offset += 2
        if (offset > body.size) throw IOException("Malformed PUBLISH")
        val topic = String(body, 2, length, Charsets.UTF_8)
        return topic to body.copyOfRange(offset, body.size)
    }

    fun close() {
        try {
            socket.close()
        } catch (e: IOException) {
            // Already closed.
        }
    }

    private fun readPacket(): Pair<Int, ByteArray> {
        val header = input.readUnsignedByte()
        var length = 0
        var shift = 0
        do {
            val digit = input.readUnsignedByte()
            length = length or ((digit and 0x7F) shl shift)
            shift += 7
            if (digit and 0x80 != 0 && shift >= 28) throw IOException("Bad packet length")
        } while (digit and 0x80 != 0)
        if (length > 65_536) throw IOException("Packet too large")
        val body = ByteArray(length)
        input.readFully(body)
        return header to body
    }

    private fun send(header: Int, body: ByteArray) {
        val packet = ByteArrayOutputStream()
        packet.write(header)
        var length = body.size
        do {
            var digit = length % 128
            length /= 128
            if (length > 0) digit = digit or 0x80
            packet.write(digit)
        } while (length > 0)
        packet.write(body, 0, body.size)
        synchronized(writeLock) {
            output.write(packet.toByteArray())
            output.flush()
        }
    }

    private fun ByteArrayOutputStream.writeUtf(value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        write(bytes.size shr 8)
        write(bytes.size and 0xFF)
        write(bytes, 0, bytes.size)
    }
}
