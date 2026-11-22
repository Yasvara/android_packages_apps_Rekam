/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.yasvara.rekam.engine

import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import java.io.BufferedOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import org.yasvara.rekam.RekamState
import org.yasvara.rekam.core.EncoderPlan
import org.yasvara.rekam.core.stream.Backoff
import org.yasvara.rekam.core.stream.BitrateController
import org.yasvara.rekam.core.stream.Flv
import org.yasvara.rekam.core.stream.RtmpPublisher
import org.yasvara.rekam.core.stream.RtmpRefused
import org.yasvara.rekam.core.stream.RtmpUrl
import org.yasvara.rekam.core.stream.StreamPacket
import org.yasvara.rekam.core.stream.StreamQueue
import org.yasvara.rekam.core.stream.StreamTarget

/**
 * Publishes the session's packets over RTMP on `rk-stream`. Encoder threads only copy into a
 * bounded queue. A lost connection retries for as long as the session runs; the file is not
 * affected either way. A server's refusal ends the stream, since retrying can't fix a wrong key.
 */
internal class StreamOutput(
    private val target: StreamTarget,
    private val plan: EncoderPlan,
    private val setBitrate: (Int) -> Unit,
    private val requestKeyFrame: () -> Unit,
    private val onChange: () -> Unit,
) : Muxer.Tap {
    private val queue = StreamQueue(MAX_BYTES, MAX_SPAN_MS)
    private val controller = BitrateController(plan.videoBps)
    private val backoff = Backoff()
    @Volatile private var closed = false
    @Volatile private var socket: Socket? = null
    @Volatile private var videoHeader: ByteArray? = null
    @Volatile private var audioHeader: ByteArray? = null
    /** elapsedRealtime when the current write began; 0 when none is in flight. */
    @Volatile private var writingSinceMs = 0L
    private var baseMs = Long.MIN_VALUE

    @Volatile var phase = RekamState.STREAM_CONNECTING
        private set
    @Volatile var error: String? = null
        private set
    val bitrate: Int get() = controller.bps
    val dropped: Long get() = queue.dropped

    private val thread = Thread(::run, "rk-stream").apply { start() }

    override fun onFormat(track: Int, format: MediaFormat) {
        if (track == VIDEO) {
            val sps = format.getByteBuffer("csd-0")?.bytes() ?: return
            val pps = format.getByteBuffer("csd-1")?.bytes() ?: return
            videoHeader = Flv.avcHeader(Flv.avcConfig(sps, pps))
        } else {
            audioHeader = format.getByteBuffer("csd-0")?.bytes()?.let(Flv::aacHeader)
        }
    }

    override fun onPacket(track: Int, buf: ByteBuffer, offset: Int, size: Int, ptsUs: Long, key: Boolean) {
        if (closed) return
        val writing = writingSinceMs
        if (writing != 0L && SystemClock.elapsedRealtime() - writing > STALL_MS) {
            // A blocked socket write has no timeout of its own: closing it is what unblocks it.
            runCatching { socket?.close() }
        }
        val data = ByteArray(size)
        buf.duplicate().apply { limit(offset + size); position(offset) }.get(data)
        queue.offer(StreamPacket(track == VIDEO, key, ptsUs / 1000, data))
    }

    /** Ends the stream; it does not wait for the network. */
    fun stop() {
        closed = true
        queue.close()
        runCatching { socket?.close() }
        thread.join(JOIN_MS)
    }

    private fun run() {
        val url = RtmpUrl.parse(target.url)
        if (url == null) {
            fail("bad URL")
            return
        }
        while (!closed) {
            try {
                session(url)
            } catch (e: RtmpRefused) {
                fail(e.message ?: "refused")
                return
            } catch (e: IOException) {
                Log.w(TAG, "stream: ${e.javaClass.simpleName}")
            } catch (e: RuntimeException) {
                Log.w(TAG, "stream", e)
            }
            runCatching { socket?.close() }
            socket = null
            writingSinceMs = 0
            if (closed) return
            set(RekamState.STREAM_RECONNECTING)
            sleep(backoff.nextMs())
        }
    }

    private fun session(url: RtmpUrl) {
        val s = connect(url)
        socket = s
        val out = BufferedOutputStream(s.getOutputStream(), BUFFER)
        val publisher = RtmpPublisher(s.getInputStream().buffered(), out)
        publisher.open(
            url, target.key,
            mapOf(
                "width" to plan.width.toDouble(),
                "height" to plan.height.toDouble(),
                "framerate" to plan.fps.toDouble(),
                "videocodecid" to 7.0,
                "videodatarate" to plan.videoBps / 1000.0,
                "audiocodecid" to 10.0,
                "audiodatarate" to plan.audioBps / 1000.0,
                "audiosamplerate" to AudioGraph.RATE.toDouble(),
                "stereo" to true,
            ),
        )
        s.soTimeout = 0
        val pump = Thread({ runCatching { publisher.pump() }; runCatching { s.close() } }, "rk-stream-rx").apply { start() }
        try {
            backoff.reset()
            queue.clear()
            set(RekamState.STREAM_LIVE)
            send(publisher)
        } finally {
            publisher.close()
            runCatching { s.close() }
            pump.join(JOIN_MS)
        }
    }

    private fun send(p: RtmpPublisher) {
        var sentVideo = false
        var sentAudio = false
        var needKey = true
        requestKeyFrame()
        var nextBitrateCheck = 0L
        while (!closed) {
            val now = SystemClock.elapsedRealtime()
            if (now >= nextBitrateCheck) {
                nextBitrateCheck = now + BITRATE_CHECK_MS
                controller.update(queue.delayMs(), now)?.let(setBitrate)
                onChange()
            }
            val packet = queue.poll(POLL_MS) ?: continue
            if (baseMs == Long.MIN_VALUE) baseMs = packet.tsMs
            val ts = (packet.tsMs - baseMs).coerceAtLeast(0).toInt()
            writingSinceMs = now
            if (packet.video) {
                if (needKey && !packet.key) {
                    writingSinceMs = 0
                    continue
                }
                needKey = false
                if (!sentVideo) {
                    val header = videoHeader
                    if (header == null) {
                        needKey = true
                        requestKeyFrame()
                        writingSinceMs = 0
                        continue
                    }
                    p.video(ts, header)
                    sentVideo = true
                }
                Flv.avcFrame(packet.key, packet.data)?.let { p.video(ts, it) }
            } else {
                if (!sentAudio) {
                    val header = audioHeader
                    if (header == null) {
                        writingSinceMs = 0
                        continue
                    }
                    p.audio(ts, header)
                    sentAudio = true
                }
                p.audio(ts, Flv.aacFrame(packet.data))
            }
            writingSinceMs = 0
        }
    }

    private fun connect(url: RtmpUrl): Socket {
        val plain = Socket()
        try {
            plain.tcpNoDelay = true
            plain.keepAlive = true
            plain.soTimeout = HANDSHAKE_TIMEOUT_MS
            plain.connect(InetSocketAddress(url.host, url.port), CONNECT_TIMEOUT_MS)
            if (!url.tls) return plain
            val tls = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(plain, url.host, url.port, true) as SSLSocket
            tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
            tls.soTimeout = HANDSHAKE_TIMEOUT_MS
            tls.startHandshake()
            return tls
        } catch (e: IOException) {
            runCatching { plain.close() }
            throw e
        }
    }

    private fun fail(reason: String) {
        error = reason
        set(RekamState.STREAM_FAILED)
        Log.w(TAG, "stream failed: $reason")
    }

    private fun set(p: Int) {
        phase = p
        onChange()
    }

    private fun sleep(ms: Long) {
        val until = SystemClock.elapsedRealtime() + ms
        while (!closed && SystemClock.elapsedRealtime() < until) {
            runCatching { Thread.sleep(SLEEP_SLICE_MS) }
        }
    }

    private fun ByteBuffer.bytes(): ByteArray {
        val d = duplicate()
        return ByteArray(d.remaining()).also { d.get(it) }
    }

    private companion object {
        const val TAG = "Rekam"
        const val VIDEO = 0
        const val MAX_BYTES = 64L shl 20
        const val MAX_SPAN_MS = 3000L
        const val BUFFER = 64 * 1024
        const val POLL_MS = 500L
        const val BITRATE_CHECK_MS = 1000L
        const val STALL_MS = 20_000L
        const val JOIN_MS = 2000L
        const val SLEEP_SLICE_MS = 100L
        const val CONNECT_TIMEOUT_MS = 10_000
        const val HANDSHAKE_TIMEOUT_MS = 15_000
    }
}
