/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.yasvara.rekam.core.stream

import java.io.ByteArrayOutputStream
import org.yasvara.rekam.core.Settings

/** The tag payloads RTMP carries for H.264 and AAC. */
object Flv {
    /** The NAL units of an Annex-B buffer, as (offset, length) pairs. */
    fun nalUnits(b: ByteArray, offset: Int = 0, length: Int = b.size - offset): List<IntArray> {
        val end = offset + length
        val out = ArrayList<IntArray>()
        var start = -1
        var i = offset
        while (i + 2 < end) {
            if (b[i].toInt() == 0 && b[i + 1].toInt() == 0 && b[i + 2].toInt() == 1) {
                if (start >= 0) out += intArrayOf(start, trimmed(b, start, i) - start)
                start = i + 3
                i += 3
            } else {
                i++
            }
        }
        if (start >= 0 && start < end) out += intArrayOf(start, end - start)
        return out
    }

    /** Where a NAL ending at [end] really ends: the next start code may have a fourth zero. */
    private fun trimmed(b: ByteArray, start: Int, end: Int): Int {
        var e = end
        while (e > start && b[e - 1].toInt() == 0) e--
        return e
    }

    /** AVCDecoderConfigurationRecord from the encoder's csd: [sps] and [pps] with their start codes. */
    fun avcConfig(sps: ByteArray, pps: ByteArray): ByteArray {
        val s = nalUnits(sps).firstOrNull()?.let { sps.copyOfRange(it[0], it[0] + it[1]) } ?: sps
        val p = nalUnits(pps).firstOrNull()?.let { pps.copyOfRange(it[0], it[0] + it[1]) } ?: pps
        require(s.size >= 4) { "short SPS" }
        val o = ByteArrayOutputStream()
        o.write(1)
        o.write(s[1].toInt())
        o.write(s[2].toInt())
        o.write(s[3].toInt())
        o.write(0xff)
        o.write(0xe1)
        o.write(s.size shr 8)
        o.write(s.size and 0xff)
        o.write(s)
        o.write(1)
        o.write(p.size shr 8)
        o.write(p.size and 0xff)
        o.write(p)
        return o.toByteArray()
    }

    fun avcHeader(config: ByteArray): ByteArray = byteArrayOf(0x17, 0, 0, 0, 0) + config

    /** One access unit with length prefixes; null if it holds no slice for a viewer. */
    fun avcFrame(key: Boolean, annexB: ByteArray, offset: Int = 0, length: Int = annexB.size - offset): ByteArray? {
        val nals = nalUnits(annexB, offset, length).filter { n ->
            val type = annexB[n[0]].toInt() and 0x1f
            n[1] > 0 && type != NAL_SPS && type != NAL_PPS && type != NAL_AUD
        }
        if (nals.isEmpty()) return null
        val out = ByteArray(5 + nals.sumOf { 4 + it[1] })
        out[0] = if (key) 0x17 else 0x27
        out[1] = 1
        var o = 5
        for (n in nals) {
            out[o] = (n[1] ushr 24).toByte()
            out[o + 1] = (n[1] ushr 16).toByte()
            out[o + 2] = (n[1] ushr 8).toByte()
            out[o + 3] = n[1].toByte()
            System.arraycopy(annexB, n[0], out, o + 4, n[1])
            o += 4 + n[1]
        }
        return out
    }

    /** AAC LC, 44 kHz flag, 16-bit, stereo: the values every ingest expects whatever the real rate. */
    private const val AAC_TAG: Byte = 0xAF.toByte()

    fun aacHeader(config: ByteArray): ByteArray = byteArrayOf(AAC_TAG, 0) + config

    fun aacFrame(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): ByteArray {
        val out = ByteArray(2 + length)
        out[0] = AAC_TAG
        out[1] = 1
        System.arraycopy(data, offset, out, 2, length)
        return out
    }

    private const val NAL_SPS = 7
    private const val NAL_PPS = 8
    private const val NAL_AUD = 9
}

/** One encoded packet waiting to be sent. */
class StreamPacket(val video: Boolean, val key: Boolean, val tsMs: Long, val data: ByteArray)

/**
 * The bounded queue between the encoders and the network. Over its limits it drops whole groups of
 * video from the oldest, so a viewer never sees a frame whose references are gone; audio goes only
 * when no video is left. Thread-safe; encoders never block on it.
 */
class StreamQueue(private val maxBytes: Long, private val maxSpanMs: Long) {
    private val q = ArrayDeque<StreamPacket>()
    private var bytes = 0L
    private var closed = false
    private val lock = Object()
    /** Video packets dropped so far. */
    var dropped = 0L
        private set

    fun offer(p: StreamPacket) = synchronized(lock) {
        if (closed) return
        q.addLast(p)
        bytes += p.data.size
        while (over()) if (!dropGroup()) break
        lock.notifyAll()
    }

    /** How far the oldest waiting packet is behind the newest. */
    fun delayMs(): Long = synchronized(lock) { if (q.size < 2) 0 else q.last().tsMs - q.first().tsMs }

    /** The next packet, waiting up to [timeoutMs]; null on timeout or once closed and empty. */
    fun poll(timeoutMs: Long): StreamPacket? = synchronized(lock) {
        val until = System.nanoTime() + timeoutMs * 1_000_000
        while (q.isEmpty() && !closed) {
            val left = (until - System.nanoTime()) / 1_000_000
            if (left <= 0) return null
            lock.wait(left)
        }
        val p = q.removeFirstOrNull() ?: return null
        bytes -= p.data.size
        p
    }

    /** Drops everything waiting, for a reconnect; the stream restarts on a key frame. */
    fun clear() = synchronized(lock) {
        q.clear()
        bytes = 0
    }

    fun close() = synchronized(lock) {
        closed = true
        lock.notifyAll()
    }

    /** Time counts from the oldest video: audio left behind by a dropped group must not drop the next. */
    private fun over(): Boolean {
        if (bytes > maxBytes) return true
        if (q.size < 2) return false
        val oldest = q.firstOrNull { it.video } ?: q.first()
        return q.last().tsMs - oldest.tsMs > maxSpanMs
    }

    /** Drops the oldest group of video; with none, the oldest packet. */
    private fun dropGroup(): Boolean {
        if (q.isEmpty()) return false
        val first = q.indexOfFirst { it.video }
        if (first < 0) {
            remove(q.removeFirst())
            return q.isNotEmpty()
        }
        val next = (first + 1 until q.size).firstOrNull { q[it].video && q[it].key } ?: q.size
        val it = q.iterator()
        var i = 0
        while (it.hasNext()) {
            val p = it.next()
            if (i in first until next && p.video) {
                it.remove()
                bytes -= p.data.size
                dropped++
            }
            i++
        }
        return true
    }

    private fun remove(p: StreamPacket) {
        bytes -= p.data.size
    }
}

/**
 * Lowers the video bitrate when the network falls behind and brings it back slowly: 20 % steps
 * down to [FLOOR] of the full rate, no more than one every [DOWN_EVERY_MS], and 10 % up after
 * [CLEAR_MS] without any delay.
 */
class BitrateController(private val fullBps: Int) {
    var bps = fullBps
        private set
    private var lastDownMs = Long.MIN_VALUE / 2
    private var clearSinceMs = Long.MIN_VALUE

    /** The new bitrate if it should change now. */
    fun update(delayMs: Long, nowMs: Long): Int? {
        if (delayMs >= HIGH_DELAY_MS) {
            clearSinceMs = Long.MIN_VALUE
            val floor = (fullBps * FLOOR).toInt()
            if (bps <= floor || nowMs - lastDownMs < DOWN_EVERY_MS) return null
            lastDownMs = nowMs
            bps = maxOf(floor, (bps * 0.8f).toInt())
            return bps
        }
        if (delayMs > LOW_DELAY_MS) {
            clearSinceMs = Long.MIN_VALUE
            return null
        }
        if (clearSinceMs == Long.MIN_VALUE) clearSinceMs = nowMs
        if (bps >= fullBps || nowMs - clearSinceMs < CLEAR_MS) return null
        clearSinceMs = nowMs
        bps = minOf(fullBps, (bps * 1.1f).toInt())
        return bps
    }

    companion object {
        const val FLOOR = 0.4f
        const val HIGH_DELAY_MS = 700L
        const val LOW_DELAY_MS = 150L
        const val DOWN_EVERY_MS = 2_000L
        const val CLEAR_MS = 60_000L
    }
}

/** Waits between reconnects: 1, 2, 4, 8, then every 15 s, until a success resets it. */
class Backoff {
    private var attempt = 0

    fun nextMs(): Long = when (attempt++) {
        0 -> 1_000L
        1 -> 2_000L
        2 -> 4_000L
        3 -> 8_000L
        else -> 15_000L
    }

    fun reset() {
        attempt = 0
    }
}

/** What the user set for streaming. The key is left out of [toString]. */
data class StreamTarget(val url: String, val key: String, val kbps: Int, val shortSide: Int, val fps: Int) {
    /** The encoder settings a live session runs with: what every ingest takes, whatever [base] says. */
    fun settings(base: Settings) = base.copy(
        preset = Settings.PRESET_CUSTOM,
        videoCodec = Settings.VIDEO_AVC,
        rateControl = Settings.RC_CBR,
        videoKbps = kbps.coerceIn(MIN_KBPS, MAX_KBPS),
        shortSide = shortSide,
        fps = fps,
        keyframeMs = KEYFRAME_MS,
        audioCodec = Settings.AUDIO_AAC,
        audioKbps = AUDIO_KBPS,
    )

    val usable: Boolean get() = key.isNotBlank() && RtmpUrl.parse(url) != null

    override fun toString() = "StreamTarget(${RtmpUrl.parse(url)?.tcUrl}, $kbps kbps, ${shortSide}p, $fps fps)"

    companion object {
        const val MIN_KBPS = 500
        const val MAX_KBPS = 51_000
        const val DEFAULT_KBPS = 6_000
        const val KEYFRAME_MS = 2_000
        const val AUDIO_KBPS = 160
    }
}
