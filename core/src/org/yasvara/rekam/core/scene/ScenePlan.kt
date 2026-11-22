/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.yasvara.rekam.core.scene

import kotlin.math.max
import kotlin.math.min

/** What drawing [scene] needs from the engine. */
data class ScenePlan(
    /** One full-frame capture: the mirror can go straight into the encoder. */
    val direct: Boolean,
    val capture: Boolean,
    /** The camera to open, if any: true front, false back, null none. */
    val cameraFront: Boolean?,
    /** Source ids of videos to run. */
    val videos: Set<String>,
    /** A timer is on screen: redraw once a second. */
    val ticking: Boolean,
) {
    companion object {
        fun of(c: Collection, scene: Scene): ScenePlan {
            val shown = scene.layers.filter { it.visible && it.opacity > 0f }.mapNotNull { l -> c.source(l.sourceId)?.let { l to it } }
            val only = shown.singleOrNull()
            return ScenePlan(
                direct = only != null && only.second.kind == Source.CAPTURE && only.first.opacity >= 1f && only.first.shape == Layer.SQUARE &&
                    only.first.x == 0f && only.first.y == 0f && only.first.w >= 1f && only.first.h >= 1f,
                capture = shown.any { it.second.kind == Source.CAPTURE },
                cameraFront = shown.firstOrNull { it.second.kind == Source.CAMERA }?.second?.front,
                videos = shown.filter { it.second.kind == Source.VIDEO }.mapTo(HashSet()) { it.second.id },
                ticking = shown.any { it.second.kind == Source.TIMER },
            )
        }
    }
}

/** The numbers one layer's quad needs, in output pixels and GL clip space. */
data class Quad(
    /** Column-major 4×4: the unit square (0..1, y down) to clip space. */
    val matrix: FloatArray,
    /** Half the quad's size in pixels and its corner radius, for the shape's distance field. */
    val halfW: Float,
    val halfH: Float,
    val radius: Float,
) {
    override fun equals(other: Any?) = other is Quad && matrix.contentEquals(other.matrix) && halfW == other.halfW && halfH == other.halfH && radius == other.radius
    override fun hashCode() = matrix.contentHashCode()

    companion object {
        /** [l] on an output of [outW]×[outH] pixels. */
        fun of(l: Layer, outW: Int, outH: Int): Quad {
            val w = l.w * outW
            val h = l.h * outH
            val m = FloatArray(16)
            m[0] = 2f * l.w
            m[5] = -2f * l.h
            m[10] = 1f
            m[12] = 2f * l.x - 1f
            m[13] = 1f - 2f * l.y
            m[15] = 1f
            val short = min(w, h)
            val radius = when (l.shape) {
                Layer.CIRCLE -> short / 2f
                Layer.ROUNDED -> short * ROUNDED
                else -> 0f
            }
            return Quad(m, w / 2f, h / 2f, radius)
        }

        private const val ROUNDED = 0.14f
    }
}

/** The part of a source to sample so it fills a layer without stretching: u, v offset and scale. */
data class Crop(val u0: Float, val v0: Float, val us: Float, val vs: Float) {
    companion object {
        fun cover(srcW: Int, srcH: Int, dstW: Float, dstH: Float): Crop {
            if (srcW <= 0 || srcH <= 0 || dstW <= 0f || dstH <= 0f) return Crop(0f, 0f, 1f, 1f)
            val src = srcW.toFloat() / srcH
            val dst = dstW / dstH
            return if (src > dst) {
                val s = dst / src
                Crop((1f - s) / 2f, 0f, s, 1f)
            } else {
                val s = src / dst
                Crop(0f, (1f - s) / 2f, 1f, s)
            }
        }

        /** The whole source inside the layer, for text: the scale of the quad on each axis. */
        fun fit(srcW: Int, srcH: Int, dstW: Float, dstH: Float): Pair<Float, Float> {
            if (srcW <= 0 || srcH <= 0 || dstW <= 0f || dstH <= 0f) return 1f to 1f
            val k = min(dstW / srcW, dstH / srcH)
            return max(0f, srcW * k / dstW) to max(0f, srcH * k / dstH)
        }
    }
}

/** A countdown that starts when its scene goes on air. */
class Countdown(private val seconds: Int, private val startNs: Long) {
    fun remaining(nowNs: Long): Int {
        val gone = ((nowNs - startNs).coerceAtLeast(0) / 1_000_000_000L).toInt()
        return (seconds - gone).coerceAtLeast(0)
    }

    companion object {
        /** m:ss, or h:mm:ss from an hour. */
        fun format(seconds: Int): String {
            val s = seconds.coerceAtLeast(0)
            fun two(v: Int) = v.toString().padStart(2, '0')
            return if (s >= 3600) "${s / 3600}:${two(s / 60 % 60)}:${two(s % 60)}" else "${two(s / 60)}:${two(s % 60)}"
        }
    }
}

/** How far a change of scene has come: the incoming scene's strength, 0 to 1. */
class Transition(private val kind: Int, private val startNs: Long) {
    fun strength(nowNs: Long): Float =
        if (kind != Scene.FADE) 1f else ((nowNs - startNs).toFloat() / FADE_NS).coerceIn(0f, 1f)

    fun done(nowNs: Long) = strength(nowNs) >= 1f

    companion object {
        const val FADE_NS = 300_000_000L
    }
}

/** What each mixer strip does on air in a scene. */
data class SceneMutes(val mic: Boolean, val game: Boolean, val music: Boolean) {
    companion object {
        fun of(a: SceneAudio) = SceneMutes(mic = !a.mic, game = !a.game, music = !a.music)
    }
}

/** The output's shape. */
object Canvas {
    /** A screen of [w]×[h] turned to what [canvas] asks; dynamic leaves it as the phone is held. */
    fun orient(w: Int, h: Int, canvas: Int): Pair<Int, Int> = when (canvas) {
        Collection.CANVAS_VERTICAL -> min(w, h) to max(w, h)
        Collection.CANVAS_HORIZONTAL -> max(w, h) to min(w, h)
        else -> w to h
    }

    /** What to capture for an output of [outW]×[outH]: as many pixels, shaped like the screen, so a layer crops it and nothing is letterboxed. */
    fun captureSize(outW: Int, outH: Int, screenW: Int, screenH: Int): Pair<Int, Int> =
        if ((screenW >= screenH) == (outW >= outH)) outW to outH else outH to outW

    /** What a start captures: what the caller [requested] wins, else the [saved] choice, else the screen. */
    fun startTarget(requested: String?, saved: String?): String? = requested ?: saved?.ifEmpty { null }
}

/** How a view that stretches the upright camera over itself must transform it to cover the view. */
data class CameraFit(val scaleX: Float, val scaleY: Float, val degrees: Float) {
    companion object {
        /** [rotation] is the display's, in degrees; [long] and [short] the camera's sides. */
        fun of(viewW: Float, viewH: Float, rotation: Int, long: Int, short: Int): CameraFit {
            if (viewW <= 0f || viewH <= 0f) return CameraFit(1f, 1f, 0f)
            val turned = rotation == 90 || rotation == 270
            val srcW = (if (turned) long else short).toFloat()
            val srcH = (if (turned) short else long).toFloat()
            val k = max(viewW / srcW, viewH / srcH)
            val w = srcW * k
            val h = srcH * k
            return if (turned) CameraFit(h / viewW, w / viewH, -rotation.toFloat()) else CameraFit(w / viewW, h / viewH, -rotation.toFloat())
        }
    }
}
