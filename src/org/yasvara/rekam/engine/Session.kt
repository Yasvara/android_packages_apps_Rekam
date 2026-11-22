/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.yasvara.rekam.engine

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.net.Uri
import android.os.Handler
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.Surface
import java.io.File
import org.yasvara.rekam.RecordRequest
import org.yasvara.rekam.RekamState
import org.yasvara.rekam.client.settings
import org.yasvara.rekam.core.EncoderPlan
import org.yasvara.rekam.core.FrameGrid
import org.yasvara.rekam.core.PauseClock
import org.yasvara.rekam.core.scene.Canvas
import org.yasvara.rekam.core.scene.Collection
import org.yasvara.rekam.core.scene.SceneEditor
import org.yasvara.rekam.core.scene.ScenePlan
import org.yasvara.rekam.core.scene.Source
import org.yasvara.rekam.core.stream.StreamTarget

/**
 * One recording. Built and torn down on the `rk-ctl` thread:
 * projection → file → muxer → video encoder → audio encoder on the running [graph] → mirror.
 * Teardown runs in reverse so every encoder sees end-of-stream before the file is finalized.
 *
 * A scene that is one full-frame capture records directly: the mirror goes into the encoder. The
 * first scene that needs more moves the running mirror to a [Compositor], once per session.
 */
internal class Session(
    private val context: Context,
    private val request: RecordRequest,
    private val graph: AudioGraph,
    private val storage: Storage,
    private val ctl: Handler,
    private var scenes: Collection,
    private val stream: StreamTarget?,
    private val onChange: () -> Unit,
    private val onFinished: (Session, Uri?, String?, Long) -> Unit,
) {
    var uri: Uri? = null
        private set
    val target: String? get() = request.packageName
    lateinit var plan: EncoderPlan
        private set
    var taskId = -1
        private set

    private val pause = PauseClock()
    private var startUs = 0L
    private var capture: ScreenCapture? = null
    private var video: VideoEncoder? = null
    private var audio: AudioEncoder? = null
    private var muxer: Muxer? = null
    private var compositor: Compositor? = null
    private var output: StreamOutput? = null
    private val camera = SceneCamera(context, ctl)
    private val music = SceneMusic()
    private val videos = HashMap<String, SceneVideo>()
    private var error: String? = null
    private var stopped = false
    private var captureW = 0
    private var captureH = 0
    private var previewSurface: Surface? = null
    private var previewW = 0
    private var previewH = 0
    private var previewFps = 0
    private var mirror: VirtualDisplay? = null

    val paused: Boolean get() = pause.paused
    val streamOutput: StreamOutput? get() = output

    /** Recorded time, pauses excluded. */
    fun recordedMs(): Long = if (startUs == 0L) 0 else (nowUs() - startUs - pause.pausedUs(nowUs())) / 1000

    val outputWidth: Int get() = plan.width
    val outputHeight: Int get() = plan.height

    /** elapsedRealtime base of [recordedMs] for a chronometer. */
    fun sinceMs(): Long = SystemClock.elapsedRealtime() - recordedMs()

    /** False when nothing could start; [onFinished] then follows. */
    fun start(): Boolean = try {
        startInternal()
        true
    } catch (e: Exception) {
        Log.e(TAG, "start failed", e)
        fail(e.message ?: e.toString())
        false
    }

    private fun startInternal() {
        val settings = request.settings()
        plan = Caps.plan(context, stream?.settings(settings) ?: settings, scenes.canvas)
        scenes = SceneEditor.reflow(scenes, plan.width.toFloat() / plan.height)
        val screen = Caps.screen(context)
        val (cw, ch) = Canvas.captureSize(plan.width, plan.height, screen.width, screen.height)
        captureW = cw
        captureH = ch
        val pkg = request.packageName
        taskId = when {
            pkg == null -> -1
            request.taskId >= 0 -> request.taskId
            else -> ScreenCapture.taskOf(pkg).also { require(it >= 0) { "$pkg is not running" } }
        }
        val label = pkg?.let { p ->
            runCatching { context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(p, 0)).toString() }.getOrNull()
        } ?: "Screen"
        val (u, pfd) = requireNotNull(storage.create(label)) { "storage unavailable" }
        uri = u
        val cap = ScreenCapture(context, ctl) { ctl.post { stop() } }
        capture = cap
        try {
            cap.open(taskId)
        } catch (e: Exception) {
            pfd.close()
            throw e
        }

        if (pkg != null) graph.addApp(pkg)
        graph.focus(pkg)
        val m = Muxer(pfd, Caps.muxerCodecs(plan), budgetBytes = (plan.videoBps / 8) * 4 + (1 shl 20), pause = pause, grid = FrameGrid(plan.fps))
        muxer = m
        val enc = VideoEncoder(plan, m, 0, ::fail).also { video = it }
        val aenc = AudioEncoder(plan, m, 1, ::fail).also { audio = it }
        if (stream != null) {
            m.tap = StreamOutput(stream, plan, { enc.setBitrate(it) }, { enc.requestKeyFrame() }, onChange).also { output = it }
        }
        enc.start()
        aenc.start()
        graph.attach { pcm, frames, pts -> if (pause.map(pts) != null) aenc.sink.onBlock(pcm, frames, pts) }

        val live = ScenePlan.of(scenes, scenes.live)
        // Turned against the screen, the capture is cropped to the canvas by the compositor.
        if (live.direct && captureW == plan.width) {
            cap.mirror(plan.width, plan.height, plan.fps, enc.surface)
        } else {
            val c = newCompositor(enc) ?: error("compositor failed")
            cap.mirror(captureW, captureH, plan.fps, c.liveSurface(LIVE_CAPTURE, captureW, captureH))
        }
        applyScene()
        startUs = nowUs()
        Log.i(TAG, "recording ${pkg ?: "screen"} ${plan.width}x${plan.height}@${plan.fpsLabel} ${plan.videoBps / 1000} kbps " +
            "codec=${plan.videoCodec} rc=${plan.rateControl} audio=${plan.audioCodec}@${plan.audioBps / 1000} mic=${graph.micOpen} " +
            "composited=${compositor != null} stream=${stream != null}")
    }

    /** The collection changed: viewers see it at once. On `rk-ctl`. */
    fun setScenes(c: Collection) {
        if (stopped) return
        scenes = SceneEditor.reflow(c, plan.width.toFloat() / plan.height)
        applyScene()
    }

    private fun applyScene() {
        val scene = scenes.live
        val p = ScenePlan.of(scenes, scene)
        graph.setSceneMutes(!scene.audio.mic, !scene.audio.game)
        music.update(if (scene.audio.music && scenes.music.isNotEmpty()) File(SceneMedia.dir(context), scenes.music) else null)
        var c = compositor
        if (c == null) {
            if (p.direct) return
            c = upgrade() ?: return
        }
        val surface = if (p.capture) c.liveSurface(LIVE_CAPTURE, captureW, captureH) else null
        capture?.setOutput(surface)

        val front = p.cameraFront
        if (front != null) {
            c.liveSurface(LIVE_CAMERA, SceneCamera.WIDTH, SceneCamera.HEIGHT)?.let { camera.open(front, it) }
        } else if (camera.open) {
            camera.close()
            c.releaseLive(LIVE_CAMERA)
        }

        for (id in videos.keys - p.videos) {
            videos.remove(id)?.release()
            c.releaseLive(id)
        }
        for (id in p.videos - videos.keys) {
            val file = scenes.source(id)?.takeIf { it.kind == Source.VIDEO }?.file?.takeIf { it.isNotEmpty() } ?: continue
            c.liveSurface(id, plan.width, plan.height)?.let { videos[id] = SceneVideo(File(SceneMedia.dir(context), file), it) }
        }
        c.setDocument(scenes, displayRotation())
    }

    /** Moves the running mirror from the encoder to a new compositor. Its first frame follows at once. */
    private fun upgrade(): Compositor? {
        val enc = video ?: return null
        val cap = capture ?: return null
        stopPreviewRoutes()
        cap.setOutput(null)
        val c = newCompositor(enc)
        if (c == null) {
            cap.setOutput(enc.surface)
            return null
        }
        startPreviewRoute()
        Log.i(TAG, "scene needs the compositor: upgraded")
        return c
    }

    private fun newCompositor(enc: VideoEncoder): Compositor? {
        val c = Compositor(context, enc.surface, plan.width, plan.height, plan.fps, ::fail)
        if (!c.start()) {
            c.stop()
            return null
        }
        compositor = c
        c.encoderPaused = pause.paused
        return c
    }

    private fun displayRotation(): Int =
        when (context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }

    /** Shows what is recorded in [surface]; null ends it. On `rk-ctl`. */
    fun setPreview(surface: Surface?, width: Int, height: Int, fps: Int = 0) {
        stopPreviewRoutes()
        previewSurface = surface
        previewW = width
        previewH = height
        previewFps = fps
        startPreviewRoute()
    }

    /**
     * The compositor when there is one. Without it the screen can be mirrored as it is; a task
     * can't, since a mirror would show more than the file does, so a preview of one brings the
     * compositor in for the rest of the session.
     */
    private fun startPreviewRoute() {
        val s = previewSurface ?: return
        val c = compositor
        when {
            c != null -> c.setPreview(s, previewW, previewH, previewFps)
            taskId >= 0 -> if (upgrade() != null) applyScene()
            else -> mirror = runCatching { ScreenCapture.previewMirror(context, previewW, previewH, previewFps, s) }
                .onFailure { Log.w(TAG, "preview", it) }.getOrNull()
        }
    }

    private fun stopPreviewRoutes() {
        compositor?.setPreview(null, 0, 0, 0)
        mirror?.release()
        mirror = null
    }

    fun setPaused(p: Boolean) {
        if (stopped || startUs == 0L || p == pause.paused) return
        if (p) {
            pause.pause(nowUs())
            compositor?.encoderPaused = true
            video?.setSuspended(true)
        } else {
            muxer?.resumed()
            pause.resume(nowUs())
            compositor?.encoderPaused = false
            video?.setSuspended(false)
        }
    }

    /** [bytes, durationUs, dropped, inFlight, failed]. */
    fun stats(): LongArray = muxer?.stats() ?: LongArray(5)

    fun failed(): Boolean = muxer?.failed == true

    /** Fills in what the stream is doing. */
    fun describeStream(s: RekamState) {
        val o = output ?: return
        s.streamPhase = o.phase
        s.streamKbps = o.bitrate / 1000
        s.streamDropped = o.dropped
        s.streamError = o.error
    }

    private fun fail(reason: String) {
        ctl.post {
            if (error == null) error = reason
            stop()
        }
    }

    /** Idempotent; must run on `rk-ctl`. */
    fun stop() {
        if (stopped) return
        stopped = true
        val recorded = recordedMs()
        previewSurface = null
        stopPreviewRoutes()
        camera.close()
        music.release()
        videos.values.forEach { it.release() }
        videos.clear()
        capture?.stop()
        compositor?.stop()
        compositor = null
        video?.stop()
        graph.attach(null)
        audio?.stop()
        graph.focus(null)
        graph.setSceneMutes(mic = false, game = false)
        muxer?.tap = null
        output?.stop()
        val m = muxer
        val u = uri
        val result = when {
            m == null -> error ?: "nothing was recorded"
            error != null -> { m.abandon(); error }
            else -> m.finish()
        }
        val kept = when {
            u == null -> null
            result == null -> u.also(storage::publish)
            m == null -> null.also { storage.discard(u) }
            else -> recoverNow(u)
        }
        onFinished(this, kept, result, recorded)
    }

    /** A failed session's file is repaired right away, the same way recovery would after a crash. */
    private fun recoverNow(u: Uri): Uri? {
        Log.w(TAG, "recording ended with an error; recovering $u")
        return u.takeIf { it in storage.recoverAll(live = null) }
    }

    companion object {
        private const val TAG = "Rekam"
        const val LIVE_CAPTURE = "live:capture"
        const val LIVE_CAMERA = "live:camera"
        /** CLOCK_MONOTONIC, the clock every capture timestamp uses. */
        private fun nowUs() = System.nanoTime() / 1000
    }
}
