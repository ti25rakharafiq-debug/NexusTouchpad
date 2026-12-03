package com.rakha.nexustouchpad.net

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest

data class HostInfo(
    val pin: String,
    val hostName: String,
    val ips: List<String>,
    val udpPort: Int,
    val timestamp: Long
)

/** Wire contract shared with the Windows EXE (Account 4). */
object ProtocolContract {
    const val BROKER_HOST = "broker.emqx.io"
    const val BROKER_PORT = 1883
    const val DEFAULT_UDP_PORT = 50506
    private const val ROOT = "nexustouchpad/v1"

    const val MAGIC_0: Byte = 0x4E
    const val MAGIC_1: Byte = 0x54
    const val TYPE_MOUSE: Byte = 0x01
    const val TYPE_ZOOM: Byte = 0x02
    const val TYPE_SHORTCUT: Byte = 0x03
    const val TYPE_TEXT: Byte = 0x04
    const val TYPE_PING: Byte = 0x10
    const val TYPE_PONG: Byte = 0x11

    const val BUTTON_LEFT = 1
    const val BUTTON_RIGHT = 2
    const val BUTTON_MIDDLE = 4

    const val ACTION_NEXT_SLIDE = 1
    const val ACTION_PREV_SLIDE = 2
    const val ACTION_VOLUME_UP = 3
    const val ACTION_VOLUME_DOWN = 4
    const val ACTION_ALT_TAB = 5
    const val ACTION_ENTER = 6
    const val ACTION_BACKSPACE = 7

    const val MAX_TEXT_BYTES = 64
    /** magic(2) + type(1) + timestamp(8) + pinHash(4) */
    const val PING_SIZE = 15
    /** magic(2) + type(1) + timestamp(8) */
    const val PONG_MIN_SIZE = 11

    fun hostTopic(appId: String) = "$ROOT/host/$appId"
    fun cmdTopic(appId: String, pin: String) = "$ROOT/cmd/$appId/$pin"
    fun ackTopic(appId: String, pin: String) = "$ROOT/ack/$appId/$pin"

    private fun s8(value: Int): Byte = value.coerceIn(-127, 127).toByte()

    /** [N T 01 buttons dx dy wheelX wheelY] = 8 bytes */
    fun mouse(buttons: Int, dx: Int, dy: Int, wheelX: Int, wheelY: Int): ByteArray =
        byteArrayOf(
            MAGIC_0, MAGIC_1, TYPE_MOUSE, (buttons and 0x07).toByte(),
            s8(dx), s8(dy), s8(wheelX), s8(wheelY)
        )

    fun isMouse(packet: ByteArray) = packet.size == 8 && packet[2] == TYPE_MOUSE

    /** Merges two queued moves with identical buttons, or returns null if unsafe. */
    fun mergeMouse(a: ByteArray, b: ByteArray): ByteArray? {
        if (!isMouse(a) || !isMouse(b) || a[3] != b[3]) return null
        val out = a.copyOf()
        for (i in 4..7) {
            val sum = a[i] + b[i]
            if (sum < -127 || sum > 127) return null
            out[i] = sum.toByte()
        }
        return out
    }

    /** [N T 02 delta 00] = 5 bytes */
    fun zoom(delta: Int): ByteArray =
        byteArrayOf(MAGIC_0, MAGIC_1, TYPE_ZOOM, s8(delta), 0)

    /** [N T 03 action] = 4 bytes */
    fun shortcut(actionCode: Int): ByteArray =
        byteArrayOf(MAGIC_0, MAGIC_1, TYPE_SHORTCUT, actionCode.toByte())

    /** [N T 04 len utf8...]; long text is split without breaking code points. */
    fun textPackets(text: String): List<ByteArray> {
        val packets = mutableListOf<ByteArray>()
        val chunk = ByteArrayOutputStream()
        fun flush() {
            if (chunk.size() == 0) return
            val body = chunk.toByteArray()
            packets.add(byteArrayOf(MAGIC_0, MAGIC_1, TYPE_TEXT, body.size.toByte()) + body)
            chunk.reset()
        }
        var i = 0
        while (i < text.length) {
            val count = Character.charCount(text.codePointAt(i))
            val bytes = text.substring(i, i + count).toByteArray(Charsets.UTF_8)
            if (chunk.size() + bytes.size > MAX_TEXT_BYTES) flush()
            chunk.write(bytes, 0, bytes.size)
            i += count
        }
        flush()
        return packets
    }

    /** First 4 bytes of SHA-256 over the ASCII PIN. */
    fun pinHash(pin: String): ByteArray =
        MessageDigest.getInstance("SHA-256")
            .digest(pin.toByteArray(Charsets.US_ASCII))
            .copyOf(4)

    /** [N T 10 timestamp(8, big-endian) pinHash(4)] */
    fun ping(timestamp: Long, pin: String): ByteArray =
        ByteBuffer.allocate(PING_SIZE)
            .put(MAGIC_0).put(MAGIC_1).put(TYPE_PING)
            .putLong(timestamp)
            .put(pinHash(pin))
            .array()

    /** Returns the echoed timestamp, or null if this is not a PONG. */
    fun parsePong(data: ByteArray, length: Int): Long? {
        if (length < PONG_MIN_SIZE || data.size < PONG_MIN_SIZE) return null
        if (data[0] != MAGIC_0 || data[1] != MAGIC_1 || data[2] != TYPE_PONG) return null
        return ByteBuffer.wrap(data, 3, 8).long
    }

    fun parseHostInfo(payload: ByteArray): HostInfo? = try {
        val json = JSONObject(String(payload, Charsets.UTF_8))
        val array = json.optJSONArray("ips")
        val ips = if (array == null) emptyList() else
            (0 until array.length()).map { array.optString(it) }.filter(::isIpv4).take(16)
        val port = json.optInt("udpPort", DEFAULT_UDP_PORT)
        HostInfo(
            pin = json.getString("pin"),
            hostName = json.optString("host", "PC"),
            ips = ips,
            udpPort = if (port in 1..65535) port else DEFAULT_UDP_PORT,
            timestamp = json.optLong("ts", 0L)
        )
    } catch (e: org.json.JSONException) {
        null
    }

    /** Literal IPv4 only, so broker data can never trigger a DNS lookup. */
    private fun isIpv4(value: String): Boolean {
        val parts = value.split('.')
        return parts.size == 4 && parts.all { p ->
            p.length in 1..3 && p.all { it in '0'..'9' } && p.toInt() <= 255
        }
    }
}
