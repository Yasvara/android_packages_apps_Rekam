/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.yasvara.rekam.core.stream

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Random

/** Where to publish, parsed from what a platform gives its user. */
data class RtmpUrl(val tls: Boolean, val host: String, val port: Int, val app: String) {
    /** The URL without the key, as the protocol's `tcUrl`. */
    val tcUrl: String get() = (if (tls) "rtmps://" else "rtmp://") + host + (if (port == (if (tls) 443 else 1935)) "" else ":$port") + "/" + app

    companion object {
        /** Null unless [url] is rtmp:// or rtmps:// with a host and an application. */
        fun parse(url: String): RtmpUrl? {
            val u = url.trim()
            val tls = when {
                u.startsWith("rtmps://", true) -> true
                u.startsWith("rtmp://", true) -> false
                else -> return null
            }
            val rest = u.substring(if (tls) 8 else 7)
            val slash = rest.indexOf('/')
            if (slash <= 0) return null
            val authority = rest.substring(0, slash)
            val app = rest.substring(slash + 1).trim('/')
            if (app.isEmpty() || authority.any { it == '@' || it.isWhitespace() }) return null
            val colon = authority.lastIndexOf(':')
            val host = if (colon >= 0) authority.substring(0, colon) else authority
            val port = if (colon >= 0) authority.substring(colon + 1).toIntOrNull() ?: return null else if (tls) 443 else 1935
            if (host.isEmpty() || port !in 1..65535) return null
            return RtmpUrl(tls, host, port, app)
        }
    }
}

/** AMF0, as far as RTMP commands use it. Objects are ordered maps. */
object Amf0 {
    fun write(o: ByteArrayOutputStream, v: Any?) {
        when (v) {
            null -> o.write(5)
            is Number -> {
                o.write(0)
                val bits = v.toDouble().toRawBits()
                for (i in 7 downTo 0) o.write((bits ushr (i * 8)).toInt() and 0xff)
            }
            is Boolean -> {
                o.write(1)
                o.write(if (v) 1 else 0)
            }
            is String -> {
                o.write(2)
                utf(o, v)
            }
            is Map<*, *> -> {
                o.write(3)
                for ((k, e) in v) {
                    utf(o, k as String)
                    write(o, e)
                }
                o.write(0)
                o.write(0)
                o.write(9)
            }
            else -> throw IllegalArgumentException("not AMF0: ${v::class}")
        }
    }

    private fun utf(o: ByteArrayOutputStream, s: String) {
        val b = s.toByteArray()
        require(b.size <= 0xffff)
        o.write(b.size shr 8)
        o.write(b.size and 0xff)
        o.write(b)
    }

    fun encode(vararg values: Any?): ByteArray = ByteArrayOutputStream().also { o -> values.forEach { write(o, it) } }.toByteArray()

    /** Every value in [b]; stops quietly at a type it does not know. */
    fun decode(b: ByteArray): List<Any?> {
        val out = ArrayList<Any?>()
        val r = Reader(b)
        while (r.more) {
            val v = r.value(0)
            if (v === Reader.STOP) break
            out += v
        }
        return out
    }

    private class Reader(private val b: ByteArray) {
        private var i = 0
        val more: Boolean get() = i < b.size

        private fun need(n: Int) {
            if (i + n > b.size) throw IOException("short AMF0")
        }

        private fun str(): String {
            need(2)
            val n = (b[i].toInt() and 0xff shl 8) or (b[i + 1].toInt() and 0xff)
            i += 2
            need(n)
            return String(b, i, n).also { i += n }
        }

        fun value(depth: Int): Any? {
            if (depth > 8) throw IOException("deep AMF0")
            need(1)
            return when (b[i++].toInt()) {
                0 -> {
                    need(8)
                    var bits = 0L
                    repeat(8) { bits = (bits shl 8) or (b[i++].toLong() and 0xff) }
                    Double.fromBits(bits)
                }
                1 -> {
                    need(1)
                    b[i++].toInt() != 0
                }
                2 -> str()
                3 -> obj(depth)
                5, 6 -> null
                8 -> {
                    need(4)
                    i += 4
                    obj(depth)
                }
                else -> STOP
            }
        }

        private fun obj(depth: Int): Map<String, Any?> {
            val m = LinkedHashMap<String, Any?>()
            while (true) {
                val k = str()
                need(1)
                if (k.isEmpty() && b[i].toInt() == 9) {
                    i++
                    return m
                }
                val v = value(depth + 1)
                if (v === STOP) return m
                m[k] = v
            }
        }

        companion object {
            val STOP = Any()
        }
    }
}

/** One complete RTMP message. */
class RtmpMessage(val type: Int, val streamId: Int, val timestamp: Int, val payload: ByteArray)

/** Splits messages into chunks. Not thread-safe; its owner holds a lock around a whole message. */
class ChunkWriter(private val out: OutputStream) {
    private var chunkSize = 128
    private val header = ByteArray(16)

    fun setChunkSize(size: Int) {
        chunkSize = size
    }

    fun write(csid: Int, m: RtmpMessage) {
        val extended = m.timestamp >= 0xffffff || m.timestamp < 0
        val h = header
        h[0] = csid.toByte()
        val ts = if (extended) 0xffffff else m.timestamp
        h[1] = (ts shr 16).toByte()
        h[2] = (ts shr 8).toByte()
        h[3] = ts.toByte()
        val n = m.payload.size
        h[4] = (n shr 16).toByte()
        h[5] = (n shr 8).toByte()
        h[6] = n.toByte()
        h[7] = m.type.toByte()
        h[8] = m.streamId.toByte()
        h[9] = (m.streamId shr 8).toByte()
        h[10] = (m.streamId shr 16).toByte()
        h[11] = (m.streamId shr 24).toByte()
        out.write(h, 0, 12)
        if (extended) writeExtended(m.timestamp)
        var off = 0
        while (off < n) {
            if (off > 0) {
                out.write(0xc0 or csid)
                if (extended) writeExtended(m.timestamp)
            }
            val len = minOf(chunkSize, n - off)
            out.write(m.payload, off, len)
            off += len
        }
    }

    private fun writeExtended(ts: Int) {
        out.write(ts ushr 24)
        out.write(ts ushr 16)
        out.write(ts ushr 8)
        out.write(ts)
    }
}

/** Reassembles a peer's chunks. */
class ChunkReader(private val input: InputStream) {
    private class Stream {
        var timestamp = 0
        var delta = 0
        var length = 0
        var type = 0
        var streamId = 0
        var extended = false
        var body: ByteArray? = null
        var filled = 0
    }

    private val streams = HashMap<Int, Stream>()
    private var chunkSize = 128

    fun setChunkSize(size: Int) {
        if (size !in 1..MAX_MESSAGE) throw IOException("bad chunk size")
        chunkSize = size
    }

    /** The next complete message. */
    fun read(): RtmpMessage {
        while (true) {
            val first = byte()
            val fmt = first ushr 6
            var csid = first and 0x3f
            if (csid == 0) csid = 64 + byte()
            else if (csid == 1) csid = 64 + byte() + (byte() shl 8)
            val s = streams.getOrPut(csid) {
                if (streams.size >= MAX_STREAMS) throw IOException("too many chunk streams")
                Stream()
            }
            var field = -1
            if (fmt <= 2) field = int(3)
            if (fmt <= 1) {
                s.length = int(3)
                s.type = byte()
                if (s.length > MAX_MESSAGE) throw IOException("message too large")
            }
            if (fmt == 0) s.streamId = byte() or (byte() shl 8) or (byte() shl 16) or (byte() shl 24)
            if (fmt <= 2) {
                s.extended = field == 0xffffff
                val v = if (s.extended) int(4) else field
                if (fmt == 0) {
                    s.timestamp = v
                    s.delta = 0
                } else {
                    s.delta = v
                }
            } else if (s.extended) {
                int(4)
            }
            if (s.body == null) {
                if (fmt != 0) s.timestamp += s.delta
                s.body = ByteArray(s.length)
                s.filled = 0
            }
            val body = s.body!!
            val n = minOf(chunkSize, body.size - s.filled)
            full(body, s.filled, n)
            s.filled += n
            if (s.filled == body.size) {
                s.body = null
                return RtmpMessage(s.type, s.streamId, s.timestamp, body)
            }
        }
    }

    private fun byte(): Int {
        val b = input.read()
        if (b < 0) throw EOFException()
        return b
    }

    private fun int(bytes: Int): Int {
        var v = 0
        repeat(bytes) { v = (v shl 8) or byte() }
        return v
    }

    private fun full(b: ByteArray, off: Int, n: Int) {
        var done = 0
        while (done < n) {
            val r = input.read(b, off + done, n - done)
            if (r < 0) throw EOFException()
            done += r
        }
    }

    private companion object {
        const val MAX_MESSAGE = 16 shl 20
        const val MAX_STREAMS = 64
    }
}

/** A refused publish: the server's reason, safe to show (it never holds the key). */
class RtmpRefused(message: String) : IOException(message)

/**
 * A publishing RTMP session over a connected pair of streams. [open] runs the handshake and the
 * publish sequence on the caller's thread, with the socket's own timeouts. After it, one thread
 * sends media, and another runs [pump] to answer the server until the connection dies.
 */
class RtmpPublisher(input: InputStream, private val output: OutputStream, private val random: Random = Random()) {
    private val reader = ChunkReader(input)
    private val raw = input
    private val writer = ChunkWriter(output)
    private val lock = Any()
    private var nextTransaction = 1
    private var streamId = 0
    private var ackWindow = 0L
    private var received = 0L
    private var acked = 0L

    fun open(url: RtmpUrl, key: String, metadata: Map<String, Any?>) {
        handshake()
        synchronized(lock) {
            send(CSID_CONTROL, TYPE_SET_CHUNK_SIZE, 0, 0, int32(CHUNK_SIZE))
            writer.setChunkSize(CHUNK_SIZE)
            output.flush()
        }
        val connect = command(
            "connect",
            mapOf(
                "app" to url.app, "type" to "nonprivate", "flashVer" to "FMLE/3.0 (compatible; Rekam)", "tcUrl" to url.tcUrl,
                "fpad" to false, "capabilities" to 15.0, "audioCodecs" to 3191.0, "videoCodecs" to 252.0, "videoFunction" to 1.0,
            ),
        )
        await(connect, "NetConnection.Connect.Success")
        command("releaseStream", null, key)
        command("FCPublish", null, key)
        val create = command("createStream", null)
        streamId = (await(create, null).getOrNull(3) as? Number)?.toInt() ?: throw IOException("no stream id")
        command("publish", null, key, "live", stream = streamId)
        awaitPublish()
        synchronized(lock) {
            send(CSID_MEDIA, TYPE_DATA, streamId, 0, Amf0.encode("@setDataFrame", "onMetaData", metadata))
            output.flush()
        }
    }

    fun video(tsMs: Int, payload: ByteArray) = media(CSID_VIDEO, TYPE_VIDEO, tsMs, payload)

    fun audio(tsMs: Int, payload: ByteArray) = media(CSID_AUDIO, TYPE_AUDIO, tsMs, payload)

    private fun media(csid: Int, type: Int, tsMs: Int, payload: ByteArray) = synchronized(lock) {
        send(csid, type, streamId, tsMs, payload)
        output.flush()
    }

    /** Answers pings and acknowledges until the connection ends, which it reports by throwing. */
    fun pump() {
        while (true) handle(reader.read())
    }

    /** Best effort, right before closing. */
    fun close() = runCatching {
        synchronized(lock) {
            if (streamId != 0) {
                send(CSID_COMMAND, TYPE_COMMAND, streamId, 0, Amf0.encode("deleteStream", (nextTransaction++).toDouble(), null, streamId.toDouble()))
                output.flush()
            }
        }
    }

    private fun handshake() {
        val c1 = ByteArray(HANDSHAKE)
        random.nextBytes(c1)
        for (i in 0 until 8) c1[i] = 0
        output.write(3)
        output.write(c1)
        output.flush()
        val s0 = raw.read()
        if (s0 < 0) throw EOFException()
        if (s0 != 3) throw IOException("server speaks RTMP $s0")
        val s1 = ByteArray(HANDSHAKE)
        full(s1)
        output.write(s1)
        output.flush()
        full(ByteArray(HANDSHAKE))
    }

    private fun full(b: ByteArray) {
        var done = 0
        while (done < b.size) {
            val r = raw.read(b, done, b.size - done)
            if (r < 0) throw EOFException()
            done += r
        }
    }

    private fun command(name: String, obj: Map<String, Any?>?, vararg args: Any?, stream: Int = 0): Int {
        val t = nextTransaction++
        synchronized(lock) {
            send(CSID_COMMAND, TYPE_COMMAND, stream, 0, Amf0.encode(name, t.toDouble(), obj, *args))
            output.flush()
        }
        return t
    }

    /** Reads until the reply to [transaction]; a `_error` reply, or a wrong [code], fails. */
    private fun await(transaction: Int, code: String?): List<Any?> {
        repeat(MAX_REPLIES) {
            val m = reader.read()
            handle(m)
            if (m.type != TYPE_COMMAND) return@repeat
            val v = Amf0.decode(m.payload)
            if ((v.getOrNull(1) as? Number)?.toInt() != transaction) return@repeat
            if (v.getOrNull(0) == "_error") throw RtmpRefused(reason(v) ?: "refused")
            if (code != null && (v.getOrNull(3) as? Map<*, *>)?.get("code") != code) throw RtmpRefused(reason(v) ?: "refused")
            return v
        }
        throw IOException("no reply from the server")
    }

    private fun awaitPublish() {
        repeat(MAX_REPLIES) {
            val m = reader.read()
            handle(m)
            if (m.type != TYPE_COMMAND) return@repeat
            val v = Amf0.decode(m.payload)
            if (v.getOrNull(0) != "onStatus") return@repeat
            val info = v.getOrNull(3) as? Map<*, *>
            if (info?.get("code") == "NetStream.Publish.Start") return
            throw RtmpRefused(info?.get("code") as? String ?: "publish refused")
        }
        throw IOException("no reply from the server")
    }

    private fun reason(v: List<Any?>): String? {
        val info = v.getOrNull(3) as? Map<*, *> ?: return null
        return info["code"] as? String ?: info["description"] as? String
    }

    private fun handle(m: RtmpMessage) {
        received += m.payload.size
        when (m.type) {
            TYPE_SET_CHUNK_SIZE -> if (m.payload.size >= 4) reader.setChunkSize(be32(m.payload, 0) and 0x7fffffff)
            TYPE_WINDOW_ACK -> if (m.payload.size >= 4) ackWindow = be32(m.payload, 0).toLong() and 0xffffffffL
            TYPE_USER_CONTROL -> if (m.payload.size >= 6 && (be16(m.payload) == USER_PING)) {
                synchronized(lock) {
                    val pong = ByteArray(6)
                    pong[1] = USER_PONG.toByte()
                    System.arraycopy(m.payload, 2, pong, 2, 4)
                    send(CSID_CONTROL, TYPE_USER_CONTROL, 0, 0, pong)
                    output.flush()
                }
            }
        }
        if (ackWindow > 0 && received - acked >= ackWindow) {
            acked = received
            synchronized(lock) {
                send(CSID_CONTROL, TYPE_ACK, 0, 0, int32((received and 0xffffffffL).toInt()))
                output.flush()
            }
        }
    }

    private fun send(csid: Int, type: Int, stream: Int, ts: Int, payload: ByteArray) = writer.write(csid, RtmpMessage(type, stream, ts, payload))

    private fun int32(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())

    private fun be16(b: ByteArray) = (b[0].toInt() and 0xff shl 8) or (b[1].toInt() and 0xff)

    private fun be32(b: ByteArray, o: Int) =
        (b[o].toInt() and 0xff shl 24) or (b[o + 1].toInt() and 0xff shl 16) or (b[o + 2].toInt() and 0xff shl 8) or (b[o + 3].toInt() and 0xff)

    companion object {
        const val HANDSHAKE = 1536
        const val CHUNK_SIZE = 4096
        const val CSID_CONTROL = 2
        const val CSID_COMMAND = 3
        const val CSID_AUDIO = 4
        const val CSID_MEDIA = 5
        const val CSID_VIDEO = 6
        const val TYPE_SET_CHUNK_SIZE = 1
        const val TYPE_ACK = 3
        const val TYPE_USER_CONTROL = 4
        const val TYPE_WINDOW_ACK = 5
        const val TYPE_AUDIO = 8
        const val TYPE_VIDEO = 9
        const val TYPE_DATA = 18
        const val TYPE_COMMAND = 20
        const val USER_PING = 6
        const val USER_PONG = 7
        private const val MAX_REPLIES = 64
    }
}
