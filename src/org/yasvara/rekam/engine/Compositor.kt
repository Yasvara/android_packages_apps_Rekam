/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.yasvara.rekam.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min
import org.yasvara.rekam.core.scene.Collection
import org.yasvara.rekam.core.scene.Countdown
import org.yasvara.rekam.core.scene.Crop
import org.yasvara.rekam.core.scene.Layer
import org.yasvara.rekam.core.scene.Quad
import org.yasvara.rekam.core.scene.Scene
import org.yasvara.rekam.core.scene.ScenePlan
import org.yasvara.rekam.core.scene.Source
import org.yasvara.rekam.core.scene.Transition

/**
 * Draws the live scene into the encoder's input surface, on `rk-gl`. Each layer is one quad; a
 * rounded-box distance field gives its shape. It draws when a source delivers a frame or the
 * document changes, at most at the session's rate: a static scene draws once and the encoder's
 * repeat frame fills the rest. There is no readback and the newest frame always wins.
 */
internal class Compositor(
    private val context: Context,
    private val encoderSurface: Surface,
    private val width: Int,
    private val height: Int,
    fps: Float,
    private val onError: (String) -> Unit,
) {
    /** A source that delivers frames through a texture: the capture, the camera, a video. */
    private class Live(val tex: Int, val st: SurfaceTexture, val surface: Surface, val w: Int, val h: Int) {
        val transform = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
        @Volatile var fresh = false
    }

    private class Baked(val tex: Int, val key: String, val w: Int, val h: Int)

    private val thread = HandlerThread("rk-gl").apply { start() }
    private val handler = Handler(thread.looper)
    private val periodMs = (1000f / fps).toLong().coerceAtLeast(1)

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var encoderEgl: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewEgl: EGLSurface = EGL14.EGL_NO_SURFACE
    private var previewW = 0
    private var previewH = 0
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE

    private val oes = Program(FRAGMENT_OES)
    private val tex2d = Program(FRAGMENT_2D)
    private val flat = Program(FRAGMENT_COLOR)
    private lateinit var quad: ByteBuffer

    private val lives = HashMap<String, Live>()
    private val baked = HashMap<String, Baked>()
    private val countdowns = HashMap<String, Countdown>()

    private var doc: Collection? = null
    private var liveScene: Scene? = null
    private var previous: Scene? = null
    private var transition: Transition? = null
    private var ticking = false
    private var displayRotation = 0

    private var dirty = false
    private var scheduled = false
    private var lastDrawMs = 0L
    private var lastPreviewMs = 0L
    private var previewPeriodMs = 33L
    private var dead = false
    @Volatile var encoderPaused = false
    /** Frames drawn into the encoder. */
    @Volatile var drawn = 0L
        private set

    /** Builds the context and connects to the encoder; false on failure. Blocks. */
    fun start(): Boolean = call {
        runCatching { setup() }.onFailure { Log.e(TAG, "compositor", it); teardown() }.isSuccess
    } == true

    /** The surface a live source writes to, with [id] as its key. Blocks. */
    fun liveSurface(id: String, w: Int, h: Int): Surface? = call {
        lives[id]?.surface ?: runCatching {
            val tex = IntArray(1).also { GLES20.glGenTextures(1, it, 0) }[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            val st = SurfaceTexture(tex)
            st.setDefaultBufferSize(w, h)
            val live = Live(tex, st, Surface(st), w, h)
            st.setOnFrameAvailableListener({
                live.fresh = true
                dirty = true
                schedule()
            }, handler)
            lives[id] = live
            live.surface
        }.onFailure { Log.w(TAG, "live source $id", it) }.getOrNull()
    }

    fun releaseLive(id: String) = post {
        lives.remove(id)?.let { l ->
            l.st.setOnFrameAvailableListener(null)
            l.surface.release()
            l.st.release()
            GLES20.glDeleteTextures(1, intArrayOf(l.tex), 0)
        }
        invalidate()
    }

    /** The document to draw; a new live scene starts its transition and its timers. */
    fun setDocument(c: Collection, rotation: Int) = post {
        val next = c.live
        val old = liveScene
        if (old != null && old.id != next.id) {
            previous = old
            transition = Transition(next.transition, System.nanoTime())
        }
        if (old == null || old.id != next.id) {
            val now = System.nanoTime()
            for (l in next.layers) {
                val s = c.source(l.sourceId) ?: continue
                if (s.kind == Source.TIMER) countdowns[s.id] = Countdown(s.seconds, now)
            }
        }
        doc = c
        liveScene = next
        displayRotation = rotation
        ticking = ScenePlan.of(c, next).ticking
        evict(c)
        invalidate()
    }

    /** Draws the scene into [surface] too, at most at [fps] (0: every frame); null ends it. */
    fun setPreview(surface: Surface?, w: Int, h: Int, fps: Int) = post {
        dropPreview()
        previewPeriodMs = if (fps > 0) 1000L / fps else 0
        if (surface != null && !dead) {
            previewEgl = runCatching {
                EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)
            }.getOrDefault(EGL14.EGL_NO_SURFACE)
            previewW = w
            previewH = h
        }
        invalidate()
    }

    /** Disconnects from the encoder and frees everything; the encoder gets no more frames. Blocks. */
    fun stop() {
        call { teardown(); true }
        thread.quitSafely()
    }

    private fun invalidate() {
        dirty = true
        schedule()
    }

    private fun schedule() {
        if (scheduled || dead) return
        scheduled = true
        val wait = (lastDrawMs + periodMs - SystemClock.uptimeMillis()).coerceAtLeast(0)
        handler.postDelayed(::tick, wait)
    }

    private fun tick() {
        scheduled = false
        if (dead) return
        val now = System.nanoTime()
        val fading = transition != null
        if (!dirty && !fading) return
        dirty = false
        draw(now)
        lastDrawMs = SystemClock.uptimeMillis()
        val t = transition
        if (t != null && t.done(now)) {
            transition = null
            previous = null
        }
        if (transition != null) schedule()
        if (ticking && !scheduledTick) {
            scheduledTick = true
            handler.postDelayed({
                scheduledTick = false
                invalidate()
            }, TICK_MS)
        }
    }

    private var scheduledTick = false

    private fun setup() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY) { "no EGL display" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize" }
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val count = IntArray(1)
        check(EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, count, 0) && count[0] > 0) { "no EGL config" }
        config = configs[0]
        eglContext = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        check(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext" }
        pbuffer = EGL14.eglCreatePbufferSurface(display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(display, pbuffer, pbuffer, eglContext)) { "eglMakeCurrent" }
        encoderEgl = connectEncoder()
        oes.build()
        tex2d.build()
        flat.build()
        quad = ByteBuffer.allocateDirect(QUAD.size * 4).order(ByteOrder.nativeOrder())
        quad.asFloatBuffer().put(QUAD)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
    }

    /**
     * The mirror lets go of the encoder asynchronously, in SurfaceFlinger: connecting right after
     * can fail for a moment, so it retries.
     */
    private fun connectEncoder(): EGLSurface {
        val deadline = SystemClock.uptimeMillis() + CONNECT_TIMEOUT_MS
        while (true) {
            val s = EGL14.eglCreateWindowSurface(display, config, encoderSurface, intArrayOf(EGL14.EGL_NONE), 0)
            if (s != EGL14.EGL_NO_SURFACE) return s
            val error = EGL14.eglGetError()
            check(SystemClock.uptimeMillis() < deadline) { "encoder surface busy: 0x${error.toString(16)}" }
            Thread.sleep(10)
        }
    }

    private fun draw(nowNs: Long) {
        for (l in lives.values) {
            if (l.fresh) {
                l.fresh = false
                runCatching {
                    l.st.updateTexImage()
                    l.st.getTransformMatrix(l.transform)
                }
            }
        }
        try {
            if (!encoderPaused) {
                check(EGL14.eglMakeCurrent(display, encoderEgl, encoderEgl, eglContext)) { "current: encoder" }
                render(width, height, nowNs)
                EGLExt.eglPresentationTimeANDROID(display, encoderEgl, nowNs)
                check(EGL14.eglSwapBuffers(display, encoderEgl)) { "swap: 0x${EGL14.eglGetError().toString(16)}" }
                drawn++
            }
            val ms = nowNs / 1_000_000
            if (previewEgl != EGL14.EGL_NO_SURFACE && ms - lastPreviewMs >= previewPeriodMs) {
                lastPreviewMs = ms
                if (EGL14.eglMakeCurrent(display, previewEgl, previewEgl, eglContext)) {
                    render(previewW, previewH, nowNs)
                    if (!EGL14.eglSwapBuffers(display, previewEgl)) dropPreview()
                } else {
                    dropPreview()
                }
            }
        } catch (e: IllegalStateException) {
            Log.e(TAG, "draw", e)
            dead = true
            onError(e.message ?: "compositor")
        }
    }

    private fun render(outW: Int, outH: Int, nowNs: Long) {
        val c = doc
        GLES20.glViewport(0, 0, outW, outH)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val scene = liveScene ?: return
        c ?: return
        val t = transition
        val p = previous
        if (t != null && p != null) {
            val k = t.strength(nowNs)
            if (k < 1f) drawScene(c, p, outW, outH, 1f, nowNs)
            drawScene(c, scene, outW, outH, k, nowNs)
        } else {
            drawScene(c, scene, outW, outH, 1f, nowNs)
        }
    }

    private fun drawScene(c: Collection, scene: Scene, outW: Int, outH: Int, strength: Float, nowNs: Long) {
        for (l in scene.layers) {
            if (!l.visible || l.opacity <= 0f) continue
            val s = c.source(l.sourceId) ?: continue
            val alpha = l.opacity * strength
            when (s.kind) {
                Source.COLOR -> drawColor(l, s.color, alpha, outW, outH)
                Source.CAPTURE -> drawLive(l, lives[Session.LIVE_CAPTURE], alpha, outW, outH, 0)
                Source.CAMERA -> drawLive(l, lives[Session.LIVE_CAMERA], alpha, outW, outH, displayRotation)
                Source.VIDEO -> drawLive(l, lives[s.id], alpha, outW, outH, 0)
                Source.IMAGE -> image(s)?.let { drawBaked(l, it, alpha, outW, outH, cover = true) }
                Source.TEXT -> text(s, s.text, l, outW, outH)?.let { drawBaked(l, it, alpha, outW, outH, cover = false) }
                Source.TIMER -> {
                    val left = countdowns[s.id]?.remaining(nowNs) ?: s.seconds
                    text(s, Countdown.format(left), l, outW, outH)?.let { drawBaked(l, it, alpha, outW, outH, cover = false) }
                }
            }
        }
    }

    private fun drawColor(l: Layer, color: Int, alpha: Float, outW: Int, outH: Int) {
        val p = flat
        p.use(quad)
        setCommon(p, l, alpha, outW, outH)
        GLES20.glUniform4f(p.color, (color ushr 16 and 0xff) / 255f, (color ushr 8 and 0xff) / 255f, (color and 0xff) / 255f, 1f)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun drawLive(l: Layer, live: Live?, alpha: Float, outW: Int, outH: Int, rotation: Int) {
        if (live == null) return
        val p = oes
        p.use(quad)
        setCommon(p, l, alpha, outW, outH)
        val turned = rotation == 90 || rotation == 270
        val q = Quad.of(l, outW, outH)
        // The camera's transform gives its image upright for the natural orientation: taller than
        // wide on a phone, whichever way the buffer is stored.
        val camera = live === lives[Session.LIVE_CAMERA]
        val srcW = if (!camera) live.w else if (turned) max(live.w, live.h) else min(live.w, live.h)
        val srcH = if (!camera) live.h else if (turned) min(live.w, live.h) else max(live.w, live.h)
        val crop = Crop.cover(srcW, srcH, q.halfW * 2, q.halfH * 2)
        val uv = uvMatrix(crop)
        if (rotation != 0) {
            Matrix.translateM(TMP_ROT, 0, IDENTITY, 0, 0.5f, 0.5f, 0f)
            Matrix.rotateM(TMP_ROT, 0, -rotation.toFloat(), 0f, 0f, 1f)
            Matrix.translateM(TMP_ROT, 0, -0.5f, -0.5f, 0f)
            Matrix.multiplyMM(TMP_A, 0, TMP_ROT, 0, uv, 0)
            System.arraycopy(TMP_A, 0, uv, 0, 16)
        }
        Matrix.multiplyMM(TMP_B, 0, live.transform, 0, uv, 0)
        GLES20.glUniformMatrix4fv(p.uv, 1, false, TMP_B, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, live.tex)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun drawBaked(l: Layer, b: Baked, alpha: Float, outW: Int, outH: Int, cover: Boolean) {
        val p = tex2d
        p.use(quad)
        setCommon(p, l, alpha, outW, outH)
        val q = Quad.of(l, outW, outH)
        val crop = if (cover) Crop.cover(b.w, b.h, q.halfW * 2, q.halfH * 2) else Crop(0f, 0f, 1f, 1f)
        val m = FloatArray(16)
        Matrix.setIdentityM(m, 0)
        m[0] = crop.us
        m[5] = crop.vs
        m[12] = crop.u0
        m[13] = crop.v0
        GLES20.glUniformMatrix4fv(p.uv, 1, false, m, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, b.tex)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    /** From the quad's (u, v down) to a texture whose v runs up: crop first, then flip. */
    private fun uvMatrix(c: Crop): FloatArray {
        val m = FloatArray(16)
        Matrix.setIdentityM(m, 0)
        m[0] = c.us
        m[5] = -c.vs
        m[12] = c.u0
        m[13] = 1f - c.v0
        return m
    }

    private fun setCommon(p: Program, l: Layer, alpha: Float, outW: Int, outH: Int) {
        val q = Quad.of(l, outW, outH)
        GLES20.glUniformMatrix4fv(p.mvp, 1, false, q.matrix, 0)
        GLES20.glUniform2f(p.half, q.halfW, q.halfH)
        GLES20.glUniform1f(p.radius, q.radius)
        GLES20.glUniform1f(p.alpha, alpha)
    }

    private fun image(s: Source): Baked? {
        val key = s.file
        baked[s.id]?.takeIf { it.key == key }?.let { return it }
        val file = File(SceneMedia.dir(context), s.file)
        val bitmap = runCatching { decode(file) }.getOrNull() ?: return null
        return upload(s.id, key, bitmap)
    }

    private fun decode(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / sample > MAX_IMAGE) sample *= 2
        return BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    /** The words, fitted to the layer's size in the output. One texture per layer of a source. */
    private fun text(s: Source, words: String, l: Layer, outW: Int, outH: Int): Baked? {
        val w = (l.w * width).toInt().coerceIn(1, MAX_IMAGE)
        val h = (l.h * height).toInt().coerceIn(1, MAX_IMAGE)
        val id = s.id + "/" + l.id
        val key = "$words|${s.color}|$w|$h"
        baked[id]?.takeIf { it.key == key }?.let { return it }
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = s.color or (0xFF shl 24)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            textSize = h * 0.8f
            textAlign = Paint.Align.CENTER
        }
        val measured = paint.measureText(words)
        if (measured > w * 0.96f) paint.textSize *= w * 0.96f / measured
        val fm = paint.fontMetrics
        Canvas(bitmap).drawText(words, w / 2f, h / 2f - (fm.ascent + fm.descent) / 2, paint)
        return upload(id, key, bitmap)
    }

    private fun upload(id: String, key: String, bitmap: Bitmap): Baked {
        baked.remove(id)?.let { GLES20.glDeleteTextures(1, intArrayOf(it.tex), 0) }
        val tex = IntArray(1).also { GLES20.glGenTextures(1, it, 0) }[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
        val b = Baked(tex, key, bitmap.width, bitmap.height)
        bitmap.recycle()
        baked[id] = b
        return b
    }

    /** Textures and timers of what the document no longer uses. */
    private fun evict(c: Collection) {
        val wanted = HashSet<String>()
        for (s in c.scenes) for (l in s.layers) {
            wanted += l.sourceId
            wanted += l.sourceId + "/" + l.id
        }
        val it = baked.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.key !in wanted) {
                GLES20.glDeleteTextures(1, intArrayOf(e.value.tex), 0)
                it.remove()
            }
        }
        countdowns.keys.retainAll(wanted)
    }

    private fun dropPreview() {
        if (previewEgl != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(display, pbuffer, pbuffer, eglContext)
            EGL14.eglDestroySurface(display, previewEgl)
            previewEgl = EGL14.EGL_NO_SURFACE
        }
    }

    private fun teardown() {
        dead = true
        if (display == EGL14.EGL_NO_DISPLAY) return
        dropPreview()
        for (l in lives.values) {
            l.st.setOnFrameAvailableListener(null)
            l.surface.release()
            l.st.release()
        }
        lives.clear()
        baked.clear()
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        if (encoderEgl != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, encoderEgl)
        if (pbuffer != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, pbuffer)
        if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, eglContext)
        EGL14.eglTerminate(display)
        encoderEgl = EGL14.EGL_NO_SURFACE
        pbuffer = EGL14.EGL_NO_SURFACE
        eglContext = EGL14.EGL_NO_CONTEXT
        display = EGL14.EGL_NO_DISPLAY
    }

    private fun post(block: () -> Unit) {
        handler.post {
            if (display != EGL14.EGL_NO_DISPLAY && !dead) block()
        }
    }

    /** Runs [block] on `rk-gl` and waits for it; null if it didn't finish in time. */
    private fun <T> call(block: () -> T): T? {
        val done = CountDownLatch(1)
        var out: T? = null
        handler.post {
            out = block()
            done.countDown()
        }
        return if (done.await(CALL_TIMEOUT_S, TimeUnit.SECONDS)) out else null
    }

    private class Program(private val fragment: String) {
        var id = 0
        var mvp = 0
        var uv = 0
        var half = 0
        var radius = 0
        var alpha = 0
        var color = 0
        private var pos = 0

        fun build() {
            id = GLES20.glCreateProgram()
            GLES20.glAttachShader(id, compile(GLES20.GL_VERTEX_SHADER, VERTEX))
            GLES20.glAttachShader(id, compile(GLES20.GL_FRAGMENT_SHADER, fragment))
            GLES20.glLinkProgram(id)
            val ok = IntArray(1)
            GLES20.glGetProgramiv(id, GLES20.GL_LINK_STATUS, ok, 0)
            check(ok[0] != 0) { "link: " + GLES20.glGetProgramInfoLog(id) }
            pos = GLES20.glGetAttribLocation(id, "aPos")
            mvp = GLES20.glGetUniformLocation(id, "uMvp")
            uv = GLES20.glGetUniformLocation(id, "uUv")
            half = GLES20.glGetUniformLocation(id, "uHalf")
            radius = GLES20.glGetUniformLocation(id, "uRadius")
            alpha = GLES20.glGetUniformLocation(id, "uAlpha")
            color = GLES20.glGetUniformLocation(id, "uColor")
        }

        fun use(quad: ByteBuffer) {
            GLES20.glUseProgram(id)
            quad.position(0)
            GLES20.glEnableVertexAttribArray(pos)
            GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, quad)
            if (uv >= 0 && color >= 0) GLES20.glUniformMatrix4fv(uv, 1, false, IDENTITY, 0)
        }

        private fun compile(type: Int, source: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, source)
            GLES20.glCompileShader(s)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "shader: " + GLES20.glGetShaderInfoLog(s) }
            return s
        }
    }

    private companion object {
        const val TAG = "Rekam"
        const val EGL_RECORDABLE_ANDROID = 0x3142
        const val CONNECT_TIMEOUT_MS = 1000L
        const val CALL_TIMEOUT_S = 3L
        const val TICK_MS = 500L
        const val MAX_IMAGE = 2048
        val QUAD = floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)
        val IDENTITY = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
        val TMP_ROT = FloatArray(16)
        val TMP_A = FloatArray(16)
        val TMP_B = FloatArray(16)

        const val VERTEX = """
            attribute vec2 aPos;
            uniform mat4 uMvp;
            uniform mat4 uUv;
            uniform vec2 uHalf;
            varying vec2 vUv;
            varying vec2 vP;
            void main() {
                gl_Position = uMvp * vec4(aPos, 0.0, 1.0);
                vUv = (uUv * vec4(aPos, 0.0, 1.0)).xy;
                vP = (aPos - 0.5) * 2.0 * uHalf;
            }
        """
        const val MASK = """
            uniform vec2 uHalf;
            uniform float uRadius;
            uniform float uAlpha;
            varying vec2 vUv;
            varying vec2 vP;
            float mask() {
                vec2 q = abs(vP) - (uHalf - vec2(uRadius));
                float d = length(max(q, vec2(0.0))) + min(max(q.x, q.y), 0.0) - uRadius;
                return clamp(0.5 - d, 0.0, 1.0) * uAlpha;
            }
        """
        const val FRAGMENT_OES = """
            #extension GL_OES_EGL_image_external : require
            precision highp float;
            uniform samplerExternalOES uTex;
            $MASK
            void main() {
                vec4 c = texture2D(uTex, vUv);
                gl_FragColor = vec4(c.rgb, 1.0) * mask();
            }
        """
        const val FRAGMENT_2D = """
            precision highp float;
            uniform sampler2D uTex;
            $MASK
            void main() { gl_FragColor = texture2D(uTex, vUv) * mask(); }
        """
        const val FRAGMENT_COLOR = """
            precision highp float;
            uniform vec4 uColor;
            $MASK
            void main() { gl_FragColor = uColor * mask(); }
        """
    }
}
