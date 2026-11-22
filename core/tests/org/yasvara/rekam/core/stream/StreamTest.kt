/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.yasvara.rekam.core.stream

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.yasvara.rekam.core.Settings

class RtmpUrlTest {
    @Test fun parsesPlatformUrls() {
        assertEquals(RtmpUrl(false, "a.rtmp.youtube.com", 1935, "live2"), RtmpUrl.parse("rtmp://a.rtmp.youtube.com/live2"))
        assertEquals(RtmpUrl(true, "a.rtmps.youtube.com", 443, "live2"), RtmpUrl.parse("rtmps://a.rtmps.youtube.com/live2/"))
        assertEquals(RtmpUrl(false, "h", 1936, "a/b"), RtmpUrl.parse(" rtmp://h:1936/a/b "))
        assertEquals("rtmp://h:1936/a/b", RtmpUrl.parse("rtmp://h:1936/a/b")!!.tcUrl)
        assertEquals("rtmps://h/a", RtmpUrl.parse("rtmps://h:443/a")!!.tcUrl)
    }

    @Test fun refusesAnythingElse() {
        for (bad in listOf("", "http://h/a", "rtmp://", "rtmp://h", "rtmp://h/", "rtmp:///a", "rtmp://h:x/a", "rtmp://h:0/a", "rtmp://h:70000/a", "rtmp://u:p@h/a", "rtmp://a b/c")) {
            assertNull(bad, RtmpUrl.parse(bad))
        }
    }
}

class Amf0Test {
    @Test fun roundTrips() {
        val v = listOf("connect", 1.0, mapOf("a" to "b", "n" to 2.5, "t" to true, "z" to null), null, false)
        assertEquals(v, Amf0.decode(Amf0.encode(*v.toTypedArray())))
    }

    @Test fun readsEcmaArrays() {
        val o = ByteArrayOutputStream()
        o.write(8)
        o.write(byteArrayOf(0, 0, 0, 1))
        o.write(byteArrayOf(0, 1, 'k'.code.toByte()))
        Amf0.write(o, 1.0)
        o.write(byteArrayOf(0, 0, 9))
        assertEquals(listOf(mapOf("k" to 1.0)), Amf0.decode(o.toByteArray()))
    }

    @Test fun stopsAtUnknownTypes() {
        assertEquals(listOf("x"), Amf0.decode(Amf0.encode("x") + byteArrayOf(99, 1, 2)))
    }

    @Test fun garbageFailsCleanly() {
        val r = Random(3)
        repeat(20_000) {
            val b = ByteArray(r.nextInt(30)).also(r::nextBytes)
            try {
                Amf0.decode(b)
            } catch (_: java.io.IOException) {
            }
        }
    }
}

class ChunkTest {
    private fun roundTrip(m: RtmpMessage, size: Int, csid: Int = 6): RtmpMessage {
        val o = ByteArrayOutputStream()
        ChunkWriter(o).apply { setChunkSize(size) }.write(csid, m)
        return ChunkReader(ByteArrayInputStream(o.toByteArray())).apply { setChunkSize(size) }.read()
    }

    @Test fun splitsAndJoins() {
        val body = ByteArray(10_000) { it.toByte() }
        for (size in listOf(1, 128, 4096, 20_000)) {
            val m = roundTrip(RtmpMessage(9, 7, 1234, body), size)
            assertEquals(9, m.type)
            assertEquals(7, m.streamId)
            assertEquals(1234, m.timestamp)
            assertArrayEquals(body, m.payload)
        }
    }

    @Test fun extendedTimestamps() {
        val m = roundTrip(RtmpMessage(9, 1, 0x1234567, ByteArray(9000)), 4096)
        assertEquals(0x1234567, m.timestamp)
        assertEquals(9000, m.payload.size)
    }

    @Test fun emptyMessage() {
        assertEquals(0, roundTrip(RtmpMessage(20, 0, 0, ByteArray(0)), 128).payload.size)
    }

    @Test fun readsCompressedHeaders() {
        // fmt 0, then fmt 1 with a delta, fmt 2 with a delta, and fmt 3 reusing the last delta.
        val o = ByteArrayOutputStream()
        o.write(byteArrayOf(0x06, 0, 0, 100, 0, 0, 1, 9, 1, 0, 0, 0, 0x11))
        o.write(byteArrayOf(0x46, 0, 0, 10, 0, 0, 1, 9, 0x22))
        o.write(byteArrayOf(0x86.toByte(), 0, 0, 5, 0x33))
        o.write(byteArrayOf(0xC6.toByte(), 0x44))
        val r = ChunkReader(ByteArrayInputStream(o.toByteArray()))
        assertEquals(100, r.read().timestamp)
        assertEquals(110, r.read().timestamp)
        assertEquals(115, r.read().timestamp)
        val last = r.read()
        assertEquals(120, last.timestamp)
        assertEquals(1, last.streamId)
        assertEquals(0x44.toByte(), last.payload[0])
    }

    @Test fun refusesHugeMessages() {
        val o = byteArrayOf(0x06, 0, 0, 0, 0x7f, 0xff.toByte(), 0xff.toByte(), 9, 0, 0, 0, 0)
        assertTrue(runCatching { ChunkReader(ByteArrayInputStream(o)).read() }.isFailure)
    }

    @Test fun garbageFailsCleanly() {
        val r = Random(5)
        repeat(5000) {
            val b = ByteArray(r.nextInt(64)).also(r::nextBytes)
            try {
                val cr = ChunkReader(ByteArrayInputStream(b))
                while (true) cr.read()
            } catch (_: java.io.IOException) {
            }
        }
    }
}

class FlvTest {
    private val sc = byteArrayOf(0, 0, 0, 1)
    private val sps = byteArrayOf(0x67, 0x64, 0x00, 0x1f, 0x11)
    private val pps = byteArrayOf(0x68, 0x22)
    private val idr = byteArrayOf(0x65, 1, 2, 3)

    @Test fun splitsAnnexB() {
        val b = sc + sps + byteArrayOf(0, 0, 1) + pps + sc + idr
        val n = Flv.nalUnits(b)
        assertEquals(3, n.size)
        assertEquals(sps.size, n[0][1])
        assertEquals(pps.size, n[1][1])
        assertEquals(idr.size, n[2][1])
        assertEquals(0, Flv.nalUnits(ByteArray(5)).size)
    }

    @Test fun avcConfigRecord() {
        val c = Flv.avcConfig(sc + sps, sc + pps)
        assertEquals(1, c[0].toInt())
        assertEquals(0x64, c[1].toInt())
        assertEquals(0x00, c[2].toInt())
        assertEquals(0x1f, c[3].toInt())
        assertEquals(0xe1.toByte(), c[5])
        assertArrayEquals(sps, c.copyOfRange(8, 8 + sps.size))
        assertArrayEquals(pps, c.copyOfRange(8 + sps.size + 3, c.size))
    }

    @Test fun framesAreLengthPrefixed() {
        val f = Flv.avcFrame(true, sc + idr)!!
        assertEquals(0x17, f[0].toInt())
        assertEquals(1, f[1].toInt())
        assertArrayEquals(byteArrayOf(0, 0, 0, idr.size.toByte()), f.copyOfRange(5, 9))
        assertArrayEquals(idr, f.copyOfRange(9, f.size))
        assertEquals(0x27, Flv.avcFrame(false, sc + byteArrayOf(0x41, 9))!![0].toInt())
    }

    @Test fun parameterSetsAreLeftOut() {
        val f = Flv.avcFrame(true, sc + sps + sc + pps + sc + byteArrayOf(0x09, 0x10) + sc + idr)!!
        assertEquals(5 + 4 + idr.size, f.size)
        assertNull(Flv.avcFrame(true, sc + sps + sc + pps))
    }

    @Test fun honoursOffsetAndLength() {
        val b = byteArrayOf(9, 9) + sc + idr + byteArrayOf(9, 9)
        val f = Flv.avcFrame(true, b, 2, sc.size + idr.size)!!
        assertArrayEquals(idr, f.copyOfRange(9, f.size))
    }

    @Test fun aacTags() {
        assertArrayEquals(byteArrayOf(0xAF.toByte(), 0, 0x11, 0x90.toByte()), Flv.aacHeader(byteArrayOf(0x11, 0x90.toByte())))
        assertArrayEquals(byteArrayOf(0xAF.toByte(), 1, 7), Flv.aacFrame(byteArrayOf(9, 7, 9), 1, 1))
    }
}

class StreamQueueTest {
    private fun v(ts: Long, key: Boolean = false, n: Int = 10) = StreamPacket(true, key, ts, ByteArray(n))
    private fun a(ts: Long) = StreamPacket(false, false, ts, ByteArray(10))

    @Test fun firstInFirstOut() {
        val q = StreamQueue(1000, 1000)
        q.offer(v(1, true))
        q.offer(a(2))
        assertEquals(1, q.poll(0)!!.tsMs)
        assertEquals(2, q.poll(0)!!.tsMs)
        assertNull(q.poll(0))
    }

    @Test fun overTimeDropsAWholeOldGroupAndKeepsAudio() {
        val q = StreamQueue(1_000_000, 100)
        q.offer(v(0, true))
        q.offer(a(1))
        q.offer(v(40))
        q.offer(v(80, true))
        q.offer(a(90))
        q.offer(v(120))
        assertEquals(2, q.dropped)
        val left = generateSequence { q.poll(0) }.toList()
        assertEquals(listOf(1L, 80L, 90L, 120L), left.map { it.tsMs })
        assertTrue(left.first { it.video }.key)
    }

    @Test fun overBytesDrops() {
        val q = StreamQueue(100, 1_000_000)
        q.offer(v(0, true, 60))
        q.offer(v(1, true, 60))
        assertEquals(1, q.dropped)
        assertEquals(1L, q.poll(0)!!.tsMs)
    }

    @Test fun audioGoesOnlyWithNoVideoLeft() {
        val q = StreamQueue(25, 1_000_000)
        q.offer(a(1))
        q.offer(a(2))
        q.offer(a(3))
        assertEquals(0, q.dropped)
        assertEquals(2L, q.poll(0)!!.tsMs)
    }

    @Test fun neverHangsOnOnePacketOverBudget() {
        val q = StreamQueue(5, 100)
        q.offer(v(0, true, 50))
        assertNull(q.poll(0))
    }

    @Test fun delayIsTheSpan() {
        val q = StreamQueue(1000, 1000)
        assertEquals(0, q.delayMs())
        q.offer(a(10))
        q.offer(a(30))
        assertEquals(20, q.delayMs())
    }

    @Test fun clearAndClose() {
        val q = StreamQueue(1000, 1000)
        q.offer(a(1))
        q.clear()
        assertNull(q.poll(0))
        q.close()
        q.offer(a(2))
        assertNull(q.poll(1000))
    }

    @Test fun closeWakesAWaiter() {
        val q = StreamQueue(1000, 1000)
        val done = CountDownLatch(1)
        Thread { q.poll(60_000); done.countDown() }.start()
        Thread.sleep(20)
        q.close()
        assertTrue(done.await(5, TimeUnit.SECONDS))
    }
}

class BitrateControllerTest {
    @Test fun stepsDownToTheFloorAtAPace() {
        val b = BitrateController(1000)
        assertEquals(800, b.update(1000, 0))
        assertNull(b.update(1000, 500))
        assertEquals(640, b.update(1000, 2000))
        assertEquals(512, b.update(1000, 4000))
        assertEquals(409, b.update(1000, 6000))
        assertEquals(400, b.update(1000, 8000))
        assertNull(b.update(1000, 10_000))
    }

    @Test fun recoversOnlyAfterAClearMinute() {
        val b = BitrateController(1000)
        b.update(1000, 0)
        assertNull(b.update(0, 1000))
        assertNull(b.update(0, 30_000))
        assertNull(b.update(300, 40_000))
        assertNull(b.update(0, 41_000))
        assertEquals(880, b.update(0, 101_000))
        assertNull(b.update(0, 102_000))
        assertEquals(968, b.update(0, 161_000))
        assertEquals(1000, b.update(0, 221_000))
        assertNull(b.update(0, 999_000))
    }

    @Test fun holdsWhileFine() {
        assertNull(BitrateController(1000).update(0, 0))
    }
}

class BackoffTest {
    @Test fun growsThenHolds() {
        val b = Backoff()
        assertEquals(listOf(1000L, 2000L, 4000L, 8000L, 15000L, 15000L), List(6) { b.nextMs() })
        b.reset()
        assertEquals(1000L, b.nextMs())
    }
}

class StreamTargetTest {
    @Test fun forcesWhatIngestsTake() {
        val s = StreamTarget("rtmp://h/a", "k", 99_999, 1080, 60).settings(Settings(videoCodec = Settings.VIDEO_HEVC, audioCodec = Settings.AUDIO_FLAC))
        assertEquals(Settings.VIDEO_AVC, s.videoCodec)
        assertEquals(Settings.RC_CBR, s.rateControl)
        assertEquals(Settings.AUDIO_AAC, s.audioCodec)
        assertEquals(StreamTarget.MAX_KBPS, s.videoKbps)
        assertEquals(1080, s.shortSide)
        assertEquals(60, s.fps)
    }

    @Test fun usableNeedsAUrlAndAKey() {
        assertTrue(StreamTarget("rtmp://h/a", "k", 1, 0, 0).usable)
        assertFalse(StreamTarget("rtmp://h/a", " ", 1, 0, 0).usable)
        assertFalse(StreamTarget("http://h/a", "k", 1, 0, 0).usable)
    }

    @Test fun keyStaysOutOfLogs() {
        assertFalse(StreamTarget("rtmp://h/a", "SECRETKEY", 1, 0, 0).toString().contains("SECRETKEY"))
    }
}

/** A small RTMP ingest on a real socket. */
private class FakeIngest(private val publishCode: String = "NetStream.Publish.Start", private val connectOk: Boolean = true, private val ping: Boolean = false) {
    val server = ServerSocket(0)
    val messages: MutableList<RtmpMessage> = Collections.synchronizedList(ArrayList())
    val commands: MutableList<List<Any?>> = Collections.synchronizedList(ArrayList())
    val c2Matches = CountDownLatch(1)
    val pong = CountDownLatch(1)
    @Volatile var failure: Throwable? = null

    private val thread = Thread {
        try {
            server.accept().use(::serve)
        } catch (_: java.io.EOFException) {
        } catch (_: java.net.SocketException) {
        } catch (t: Throwable) {
            failure = t
        }
    }.apply { start() }

    private fun serve(s: Socket) {
        val input = s.getInputStream()
        val out = s.getOutputStream()
        fun full(n: Int) = ByteArray(n).also { b ->
            var d = 0
            while (d < n) {
                val r = input.read(b, d, n - d)
                if (r < 0) throw java.io.EOFException()
                d += r
            }
        }
        assertEquals(3, input.read())
        val c1 = full(RtmpPublisher.HANDSHAKE)
        val s1 = ByteArray(RtmpPublisher.HANDSHAKE) { (it * 7).toByte() }
        out.write(3)
        out.write(s1)
        out.write(c1)
        out.flush()
        if (full(RtmpPublisher.HANDSHAKE).contentEquals(s1)) c2Matches.countDown()

        val reader = ChunkReader(input)
        val writer = ChunkWriter(out)
        fun reply(vararg v: Any?) {
            writer.write(3, RtmpMessage(RtmpPublisher.TYPE_COMMAND, 0, 0, Amf0.encode(*v)))
            out.flush()
        }
        while (true) {
            val m = reader.read()
            messages += m
            when (m.type) {
                RtmpPublisher.TYPE_SET_CHUNK_SIZE -> reader.setChunkSize(((m.payload[2].toInt() and 0xff) shl 8) or (m.payload[3].toInt() and 0xff))
                RtmpPublisher.TYPE_USER_CONTROL -> if (m.payload[1].toInt() == RtmpPublisher.USER_PONG) pong.countDown()
                RtmpPublisher.TYPE_COMMAND -> {
                    val c = Amf0.decode(m.payload)
                    commands += c
                    val t = c[1]
                    when (c[0]) {
                        "connect" -> if (connectOk) {
                            writer.write(2, RtmpMessage(RtmpPublisher.TYPE_WINDOW_ACK, 0, 0, byteArrayOf(0, 0x4c, 0x4b, 0x40)))
                            reply("_result", t, mapOf("fmsVer" to "x"), mapOf("code" to "NetConnection.Connect.Success"))
                        } else {
                            reply("_error", t, null, mapOf("code" to "NetConnection.Connect.Rejected"))
                        }
                        "createStream" -> reply("_result", t, null, 5.0)
                        "publish" -> {
                            reply("onStatus", 0.0, null, mapOf("level" to "status", "code" to publishCode))
                            if (ping) {
                                writer.write(2, RtmpMessage(RtmpPublisher.TYPE_USER_CONTROL, 0, 0, byteArrayOf(0, 6, 1, 2, 3, 4)))
                                out.flush()
                            }
                        }
                    }
                }
            }
        }
    }

    fun close() {
        server.close()
        thread.join(5000)
    }
}

class RtmpPublisherTest {
    private fun publisher(i: FakeIngest): Pair<Socket, RtmpPublisher> {
        val s = Socket("127.0.0.1", i.server.localPort).apply { soTimeout = 5000 }
        return s to RtmpPublisher(s.getInputStream(), s.getOutputStream())
    }

    private val url = RtmpUrl(false, "127.0.0.1", 1935, "live2")

    @Test fun publishesAndSendsMedia() {
        val i = FakeIngest()
        val (s, p) = publisher(i)
        p.open(url, "the-key", mapOf("width" to 1280.0))
        assertTrue(i.c2Matches.await(5, TimeUnit.SECONDS))
        val big = ByteArray(20_000) { it.toByte() }
        p.video(40, big)
        p.audio(0x1000000, byteArrayOf(1, 2))
        val deadline = System.currentTimeMillis() + 5000
        while (i.messages.count { it.type == RtmpPublisher.TYPE_AUDIO } == 0 && System.currentTimeMillis() < deadline) Thread.sleep(5)
        s.close()
        i.close()
        assertNull(i.failure)

        assertEquals(listOf("connect", "releaseStream", "FCPublish", "createStream", "publish"), i.commands.map { it[0] })
        val connect = i.commands[0][2] as Map<*, *>
        assertEquals("live2", connect["app"])
        assertEquals("rtmp://127.0.0.1/live2", connect["tcUrl"])
        val publish = i.commands.last()
        assertEquals("the-key", publish[3])
        assertEquals("live", publish[4])

        val meta = i.messages.first { it.type == RtmpPublisher.TYPE_DATA }
        assertEquals(listOf("@setDataFrame", "onMetaData", mapOf("width" to 1280.0)), Amf0.decode(meta.payload))
        assertEquals(5, meta.streamId)

        val video = i.messages.first { it.type == RtmpPublisher.TYPE_VIDEO }
        assertEquals(5, video.streamId)
        assertEquals(40, video.timestamp)
        assertArrayEquals(big, video.payload)
        assertEquals(0x1000000, i.messages.first { it.type == RtmpPublisher.TYPE_AUDIO }.timestamp)
    }

    @Test fun rejectedPublishNamesTheReasonNotTheKey() {
        val i = FakeIngest(publishCode = "NetStream.Publish.BadName")
        val (s, p) = publisher(i)
        try {
            p.open(url, "SECRETKEY", emptyMap())
            fail("published")
        } catch (e: RtmpRefused) {
            assertEquals("NetStream.Publish.BadName", e.message)
            assertFalse(e.message!!.contains("SECRETKEY"))
        }
        s.close()
        i.close()
    }

    @Test fun rejectedConnectFails() {
        val i = FakeIngest(connectOk = false)
        val (s, p) = publisher(i)
        assertEquals("NetConnection.Connect.Rejected", runCatching { p.open(url, "k", emptyMap()) }.exceptionOrNull()?.message)
        s.close()
        i.close()
    }

    @Test fun answersPings() {
        val i = FakeIngest(ping = true)
        val (s, p) = publisher(i)
        p.open(url, "k", emptyMap())
        val pump = Thread { runCatching { p.pump() } }.apply { start() }
        assertTrue(i.pong.await(5, TimeUnit.SECONDS))
        s.close()
        pump.join(5000)
        assertFalse(pump.isAlive)
        i.close()
        assertNull(i.failure)
    }

    @Test fun deadServerFailsOpen() {
        val server = ServerSocket(0)
        val t = Thread { server.accept().close() }.apply { start() }
        val s = Socket("127.0.0.1", server.localPort)
        val p = RtmpPublisher(s.getInputStream(), s.getOutputStream())
        assertNotNull(runCatching { p.open(url, "k", emptyMap()) }.exceptionOrNull())
        s.close()
        t.join(1000)
        server.close()
    }
}
