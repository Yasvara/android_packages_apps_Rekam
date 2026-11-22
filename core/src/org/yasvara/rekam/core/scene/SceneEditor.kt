/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.yasvara.rekam.core.scene

import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt

/** How a new scene starts. */
enum class SceneStart { EMPTY, DUPLICATE, GAME_AND_CAMERA, STARTING_SOON, BE_RIGHT_BACK, ENDING }

/** A rect after a drag, and which centre guides it snapped to. */
data class Moved(val x: Float, val y: Float, val guideX: Boolean, val guideY: Boolean)

/**
 * Every change a user can make to a [Collection], as pure functions. An unknown id or a change
 * that is not allowed returns the collection unchanged.
 */
object SceneEditor {
    fun setCanvas(c: Collection, canvas: Int): Collection = c.copy(canvas = canvas).sanitized()

    /** What recordings capture: [pkg], or the entire screen when it is empty. */
    fun setCaptureTarget(c: Collection, pkg: String, name: String): Collection =
        c.copy(target = pkg, targetName = if (pkg.isEmpty()) "" else name).sanitized()

    /**
     * Lays the layers out for an output of [aspect]: each keeps its centre, its share of the output
     * and its own proportions, so a round camera stays round. A layer that is most of the output
     * keeps its share instead: its content is cropped to it, and proportions would make it a strip.
     */
    fun reflow(c: Collection, aspect: Float): Collection {
        val from = if (c.aspect > 0f) c.aspect else UNKNOWN_ASPECT
        if (abs(from - aspect) < ASPECT_SLOP) return if (c.aspect > 0f) c else c.copy(aspect = aspect)
        val k = sqrt(from / aspect)
        fun moved(l: Layer): Layer {
            if (l.w >= FULL || l.h >= FULL || l.w * l.h >= LARGE) return l
            val fit = min(1f, min(1f / (l.w * k), k / l.h))
            val w = l.w * k * fit
            val h = l.h / k * fit
            return l.copy(
                x = (l.x + l.w / 2f - w / 2f).coerceIn(0f, 1f - w),
                y = (l.y + l.h / 2f - h / 2f).coerceIn(0f, 1f - h),
                w = w,
                h = h,
            )
        }
        return c.copy(aspect = aspect, scenes = c.scenes.map { s -> s.copy(layers = s.layers.map(::moved)) })
    }

    private const val UNKNOWN_ASPECT = 2f
    private const val ASPECT_SLOP = 0.01f
    private const val FULL = 0.999f
    private const val LARGE = 0.4f

    /** The layer over the whole output. */
    fun fill(c: Collection, sceneId: String, layerId: String): Collection = setRect(c, sceneId, layerId, 0f, 0f, 1f, 1f)

    /** Adds a scene after the rest; [aspect] is the output's width over height. */
    fun addScene(c: Collection, start: SceneStart, from: String, aspect: Float): Collection {
        if (c.scenes.size >= Collection.MAX_SCENES) return c
        val ids = Ids(c.next)
        val fallback = "Scene ${c.scenes.size + 1}"
        var sources = c.sources
        fun source(s: Source): String {
            val found = sources.firstOrNull { it.kind == s.kind && s.kind == Source.CAPTURE }
            if (found != null) return found.id
            val id = if (s.kind == Source.CAPTURE) Collection.CAPTURE_ID else ids.next("src")
            sources = sources + s.copy(id = id)
            return id
        }
        fun capture() = Layer(ids.next("l"), source(Source("", Source.CAPTURE, "Capture")))
        fun words(name: String, color: Int, bg: Int, seconds: Int?): List<Layer> {
            val out = ArrayList<Layer>()
            out += Layer(ids.next("l"), source(Source("", Source.COLOR, "Background", color = bg)))
            out += Layer(ids.next("l"), source(Source("", Source.TEXT, name, color = color, text = name)), 0.1f, 0.34f, 0.8f, 0.2f)
            if (seconds != null) out += Layer(ids.next("l"), source(Source("", Source.TIMER, "Timer", color = color, seconds = seconds)), 0.38f, 0.56f, 0.24f, 0.14f)
            return out
        }
        val made = when (start) {
            SceneStart.EMPTY -> Scene("", fallback, SceneAudio(mic = true, game = false))
            SceneStart.DUPLICATE -> {
                val o = c.scene(from) ?: return c
                o.copy(name = (o.name + " copy").take(Collection.MAX_NAME), layers = o.layers.map { it.copy(id = ids.next("l")) })
            }
            SceneStart.GAME_AND_CAMERA -> Scene(
                "", fallback,
                layers = listOf(
                    capture(),
                    circleCamera(ids.next("l"), source(Source("", Source.CAMERA, "Camera")), aspect),
                ),
            )
            SceneStart.STARTING_SOON -> Scene("", "Starting soon", SceneAudio(mic = false, game = false, music = true), Scene.FADE, words("Starting soon", INK, 0xFF26324A.toInt(), 300))
            SceneStart.BE_RIGHT_BACK -> Scene("", "Be right back", SceneAudio(mic = false, game = false, music = true), Scene.FADE, words("Be right back", INK, 0xFF3A2A3F.toInt(), 180))
            SceneStart.ENDING -> Scene("", "Ending", SceneAudio(mic = true, game = false, music = true), Scene.FADE, words("Thanks for watching", INK, 0xFF1E3B36.toInt(), null))
        }
        val id = ids.next("s")
        return c.copy(sources = sources, scenes = c.scenes + made.copy(id = id), next = ids.value)
    }

    /** The live scene and the last one stay; the sources only it used go with it. */
    fun deleteScene(c: Collection, id: String): Collection {
        if (id == c.liveId || c.scenes.size <= 1 || c.scene(id) == null) return c
        return prune(c.copy(scenes = c.scenes.filter { it.id != id }))
    }

    fun renameScene(c: Collection, id: String, name: String) = scene(c, id) { it.copy(name = name.take(Collection.MAX_NAME)) }

    fun setTransition(c: Collection, id: String, transition: Int) =
        scene(c, id) { it.copy(transition = if (transition == Scene.FADE) Scene.FADE else Scene.CUT) }

    fun setAudio(c: Collection, id: String, audio: SceneAudio) = scene(c, id) { it.copy(audio = audio) }

    fun setLive(c: Collection, id: String) = if (c.scene(id) == null) c else c.copy(liveId = id)

    /** Moves a scene [by] places, stopping at the ends. */
    fun moveScene(c: Collection, id: String, by: Int): Collection {
        val i = c.scenes.indexOfFirst { it.id == id }
        if (i < 0) return c
        val j = (i + by).coerceIn(0, c.scenes.size - 1)
        if (i == j) return c
        val l = c.scenes.toMutableList()
        l.add(j, l.removeAt(i))
        return c.copy(scenes = l)
    }

    /**
     * Places [source] on top of the scene: a new source when its id is blank, an existing one
     * otherwise. It starts centred at a size that suits its kind, and a capture or a colour fills.
     */
    fun addLayer(c: Collection, sceneId: String, source: Source, aspect: Float): Collection {
        val s = c.scene(sceneId) ?: return c
        if (s.layers.size >= Collection.MAX_LAYERS) return c
        val ids = Ids(c.next)
        var sources = c.sources
        val known = if (source.kind == Source.CAPTURE) sources.firstOrNull { it.kind == Source.CAPTURE } else sources.firstOrNull { it.id == source.id }
        val id = known?.id ?: run {
            if (sources.size >= Collection.MAX_SOURCES) return c
            val n = if (source.kind == Source.CAPTURE) Collection.CAPTURE_ID else ids.next("src")
            sources = sources + source.copy(id = n)
            n
        }
        val layer = when (source.kind) {
            Source.CAPTURE, Source.COLOR -> Layer(ids.next("l"), id)
            Source.CAMERA -> circleCamera(ids.next("l"), id, aspect)
            Source.TEXT -> Layer(ids.next("l"), id, 0.2f, 0.42f, 0.6f, 0.16f)
            Source.TIMER -> Layer(ids.next("l"), id, 0.38f, 0.43f, 0.24f, 0.14f)
            else -> {
                val w = 0.3f
                val h = (w * aspect).coerceAtMost(0.6f)
                Layer(ids.next("l"), id, (1f - w) / 2, (1f - h) / 2, w, h, shape = Layer.ROUNDED)
            }
        }
        return c.copy(sources = sources, next = ids.value, scenes = c.scenes.map { if (it.id == sceneId) it.copy(layers = it.layers + layer) else it })
    }

    fun removeLayer(c: Collection, sceneId: String, layerId: String) =
        prune(scene(c, sceneId) { s -> s.copy(layers = s.layers.filter { it.id != layerId }) })

    fun setVisible(c: Collection, sceneId: String, layerId: String, visible: Boolean) = layer(c, sceneId, layerId) { it.copy(visible = visible) }

    fun setOpacity(c: Collection, sceneId: String, layerId: String, opacity: Float) = layer(c, sceneId, layerId) { it.copy(opacity = opacity.coerceIn(0f, 1f)) }

    fun setShape(c: Collection, sceneId: String, layerId: String, shape: Int) =
        layer(c, sceneId, layerId) { it.copy(shape = if (shape in Layer.SQUARE..Layer.CIRCLE) shape else it.shape) }

    /** Sets where a layer sits, as a drag or a resize left it. */
    fun setRect(c: Collection, sceneId: String, layerId: String, x: Float, y: Float, w: Float, h: Float) =
        layer(c, sceneId, layerId) { it.copy(x = x, y = y, w = w, h = h) }

    /** Moves a layer [by] places in the stack; positive is towards the viewer. */
    fun reorder(c: Collection, sceneId: String, layerId: String, by: Int) = scene(c, sceneId) { s ->
        val i = s.layers.indexOfFirst { it.id == layerId }
        if (i < 0) return@scene s
        val l = s.layers.toMutableList()
        l.add((i + by).coerceIn(0, l.size - 1), l.removeAt(i))
        s.copy(layers = l)
    }

    /** Points the layer at another source (blank id: a new one); rect, opacity and shape stay. */
    fun replaceSource(c: Collection, sceneId: String, layerId: String, source: Source): Collection {
        val ids = Ids(c.next)
        var sources = c.sources
        val known = if (source.kind == Source.CAPTURE) sources.firstOrNull { it.kind == Source.CAPTURE } else sources.firstOrNull { it.id == source.id }
        val id = known?.id ?: run {
            val n = if (source.kind == Source.CAPTURE) Collection.CAPTURE_ID else ids.next("src")
            sources = sources + source.copy(id = n)
            n
        }
        return prune(layer(c.copy(sources = sources, next = ids.value), sceneId, layerId) { it.copy(sourceId = id) })
    }

    /** Changes a source everywhere it is used; its id and kind stay. */
    fun updateSource(c: Collection, source: Source) = c.copy(sources = c.sources.map { if (it.id == source.id) source.copy(kind = it.kind) else it })

    fun setMusic(c: Collection, file: String) = c.copy(music = file)

    /**
     * [l] dragged from its start by ([dx], [dy]): held inside the output, and snapped within
     * [SNAP] to the centre lines and to the edges.
     */
    fun drag(l: Layer, dx: Float, dy: Float): Moved {
        var x = (l.x + dx).coerceIn(0f, 1f - l.w)
        var y = (l.y + dy).coerceIn(0f, 1f - l.h)
        val cx = abs(x + l.w / 2 - 0.5f) < SNAP
        val cy = abs(y + l.h / 2 - 0.5f) < SNAP
        when {
            cx -> x = 0.5f - l.w / 2
            x < SNAP -> x = 0f
            1f - (x + l.w) < SNAP -> x = 1f - l.w
        }
        when {
            cy -> y = 0.5f - l.h / 2
            y < SNAP -> y = 0f
            1f - (y + l.h) < SNAP -> y = 1f - l.h
        }
        return Moved(x, y, cx, cy)
    }

    /** [l] with its corner pulled by [dx]: keeps its shape's proportions and stays in the output. */
    fun resize(l: Layer, dx: Float): Layer {
        val ratio = l.h / l.w
        var w = (l.w + dx).coerceAtLeast(Layer.MIN_SIZE)
        w = min(w, 1f - l.x)
        w = min(w, (1f - l.y) / ratio)
        return l.copy(w = w, h = (w * ratio).coerceAtLeast(Layer.MIN_SIZE))
    }

    /** Sources no layer uses are dropped, except the capture, which always exists. */
    fun prune(c: Collection): Collection {
        val used = c.scenes.flatMapTo(HashSet()) { s -> s.layers.map { it.sourceId } }
        return c.copy(sources = c.sources.filter { it.id in used || it.kind == Source.CAPTURE })
    }

    private inline fun scene(c: Collection, id: String, f: (Scene) -> Scene) = c.copy(scenes = c.scenes.map { if (it.id == id) f(it) else it })

    private inline fun layer(c: Collection, sceneId: String, layerId: String, f: (Layer) -> Layer) =
        scene(c, sceneId) { s -> s.copy(layers = s.layers.map { if (it.id == layerId) f(it) else it }) }

    /** A true circle at the top right whatever the output's shape. */
    private fun circleCamera(id: String, sourceId: String, aspect: Float): Layer {
        val w = 0.22f
        return Layer(id, sourceId, 0.74f, 0.06f, w, (w * aspect).coerceAtMost(0.9f), shape = Layer.CIRCLE)
    }

    private class Ids(var value: Int) {
        fun next(prefix: String) = prefix + value++
    }

    const val SNAP = 0.02f
    private const val INK = Source.DEFAULT_INK
}

/** Undo for an editor: every committed state, newest last, up to [limit]. */
class SceneHistory(private val limit: Int = 20) {
    private val past = ArrayDeque<Collection>()

    val canUndo: Boolean get() = past.isNotEmpty()

    /** Remembers [before] the change that is about to be made. */
    fun push(before: Collection) {
        if (past.lastOrNull() == before) return
        past.addLast(before)
        while (past.size > limit) past.removeFirst()
    }

    /** The state to return to, keeping what is on air and never pointing at a gone scene. */
    fun undo(current: Collection): Collection {
        val p = past.removeLastOrNull() ?: return current
        return p.copy(liveId = if (p.scene(current.liveId) != null) current.liveId else p.liveId)
    }
}
