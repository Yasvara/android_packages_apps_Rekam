/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.yasvara.rekam.core.scene

/** What a layer shows. One source can sit in many scenes: changing it changes them all. */
data class Source(
    val id: String,
    val kind: Int,
    val name: String,
    /** [TEXT] and [TIMER] ink, [COLOR] fill; ARGB. */
    val color: Int = DEFAULT_INK,
    /** [TEXT]'s words. */
    val text: String = "",
    /** [TIMER]'s length. */
    val seconds: Int = 300,
    /** [IMAGE] and [VIDEO]: a file name in Rekam's scene storage. */
    val file: String = "",
    /** [CAMERA]: the front one, else the back one. */
    val front: Boolean = true,
) {
    companion object {
        const val CAPTURE = 0
        const val CAMERA = 1
        const val IMAGE = 2
        const val VIDEO = 3
        const val TEXT = 4
        const val TIMER = 5
        const val COLOR = 6
        const val DEFAULT_INK = -0x1c1d1a // #E3E2E6
    }
}

/** One source placed on the output. The rect is a fraction of the output on each axis. */
data class Layer(
    val id: String,
    val sourceId: String,
    val x: Float = 0f,
    val y: Float = 0f,
    val w: Float = 1f,
    val h: Float = 1f,
    val opacity: Float = 1f,
    val shape: Int = SQUARE,
    val visible: Boolean = true,
) {
    companion object {
        const val SQUARE = 0
        const val ROUNDED = 1
        const val CIRCLE = 2
        const val MIN_SIZE = 0.04f
    }
}

/** What viewers hear in a scene, on top of the user's own strips. */
data class SceneAudio(val mic: Boolean = true, val game: Boolean = true, val music: Boolean = false)

/** [layers] bottom to top. */
data class Scene(
    val id: String,
    val name: String,
    val audio: SceneAudio = SceneAudio(),
    val transition: Int = CUT,
    val layers: List<Layer> = emptyList(),
) {
    companion object {
        const val CUT = 0
        const val FADE = 1
    }
}

/** The user's scenes and sources; the engine owns it. */
data class Collection(
    val sources: List<Source>,
    val scenes: List<Scene>,
    /** The scene on air, or the one a recording starts on. */
    val liveId: String,
    /** The file [SceneAudio.music] plays; empty for none. */
    val music: String = "",
    /** Next number for a new id. */
    val next: Int = 1,
    /** The output's shape: one of [CANVAS_DYNAMIC], [CANVAS_VERTICAL], [CANVAS_HORIZONTAL]. */
    val canvas: Int = CANVAS_DYNAMIC,
    /** The width over height that the layers' rects were laid out for; 0 when unknown. */
    val aspect: Float = 0f,
    /** The app a recording captures, by package; empty for the entire screen. */
    val target: String = "",
    /** What to call [target] while it isn't running. */
    val targetName: String = "",
) {
    val live: Scene get() = scenes.first { it.id == liveId }

    fun scene(id: String): Scene? = scenes.firstOrNull { it.id == id }

    fun source(id: String): Source? = sources.firstOrNull { it.id == id }

    /** Encodes for storage and for clients. */
    fun encode(): String = Json.write(
        mapOf(
            "v" to VERSION,
            "next" to next,
            "live" to liveId,
            "music" to music,
            "canvas" to canvas,
            "aspect" to aspect,
            "target" to target,
            "targetName" to targetName,
            "sources" to sources.map {
                mapOf(
                    "id" to it.id, "kind" to it.kind, "name" to it.name, "color" to it.color, "text" to it.text,
                    "seconds" to it.seconds, "file" to it.file, "front" to it.front,
                )
            },
            "scenes" to scenes.map { s ->
                mapOf(
                    "id" to s.id, "name" to s.name, "transition" to s.transition,
                    "mic" to s.audio.mic, "game" to s.audio.game, "musicOn" to s.audio.music,
                    "layers" to s.layers.map {
                        mapOf(
                            "id" to it.id, "source" to it.sourceId, "x" to it.x, "y" to it.y, "w" to it.w, "h" to it.h,
                            "opacity" to it.opacity, "shape" to it.shape, "visible" to it.visible,
                        )
                    },
                )
            },
        ),
    )

    /**
     * What the engine accepts: within the limits, every rect and value in range, ids unique, every
     * layer on a known source, at least one scene, and a live scene that exists.
     */
    fun sanitized(): Collection {
        val kept = sources.filter { it.kind in Source.CAPTURE..Source.COLOR }.distinctBy { it.id }.take(MAX_SOURCES).map {
            it.copy(
                name = it.name.take(MAX_NAME),
                text = it.text.take(MAX_TEXT),
                seconds = it.seconds.coerceIn(1, MAX_TIMER),
                file = safeFile(it.file),
            )
        }
        val known = kept.mapTo(HashSet()) { it.id }
        val seenLayers = HashSet<String>()
        val cleaned = scenes.distinctBy { it.id }.take(MAX_SCENES).map { s ->
            s.copy(
                name = s.name.take(MAX_NAME),
                transition = if (s.transition == Scene.FADE) Scene.FADE else Scene.CUT,
                layers = s.layers.filter { it.sourceId in known && seenLayers.add(it.id) }.take(MAX_LAYERS).map { it.clamped() },
            )
        }
        if (cleaned.isEmpty()) return default()
        return copy(
            sources = kept,
            scenes = cleaned,
            liveId = if (cleaned.any { it.id == liveId }) liveId else cleaned.first().id,
            music = safeFile(music),
            next = next.coerceAtLeast(1),
            canvas = if (canvas in CANVAS_DYNAMIC..CANVAS_HORIZONTAL) canvas else CANVAS_DYNAMIC,
            aspect = if (aspect.isNaN() || aspect.isInfinite() || aspect < 0f) 0f else aspect.coerceAtMost(MAX_ASPECT),
            target = if (target.length <= MAX_PACKAGE && target.all { it.isLetterOrDigit() || it == '.' || it == '_' }) target else "",
            targetName = targetName.take(MAX_NAME),
        )
    }

    companion object {
        const val VERSION = 1
        const val MAX_SCENES = 32
        const val MAX_LAYERS = 16
        const val MAX_SOURCES = 64
        const val MAX_NAME = 48
        const val MAX_TEXT = 200
        const val MAX_TIMER = 24 * 3600
        const val CAPTURE_ID = "capture"
        const val CANVAS_DYNAMIC = 0
        const val CANVAS_VERTICAL = 1
        const val CANVAS_HORIZONTAL = 2
        private const val MAX_ASPECT = 8f
        private const val MAX_PACKAGE = 128

        /** A first run: one scene, the capture alone, which records in direct mode. */
        fun default() = Collection(
            sources = listOf(Source(CAPTURE_ID, Source.CAPTURE, "Capture")),
            scenes = listOf(Scene("s0", "Gameplay", layers = listOf(Layer("l0", CAPTURE_ID)))),
            liveId = "s0",
        )

        /** Parses and sanitizes [text]; the default for anything unreadable. */
        fun decode(text: String?): Collection = runCatching { read(Json.parse(text ?: return default())) }.getOrNull()?.sanitized() ?: default()

        private fun read(v: Any?): Collection {
            val m = v as Map<*, *>
            return Collection(
                sources = (m["sources"] as List<*>).map { e ->
                    val s = e as Map<*, *>
                    Source(
                        id = s["id"] as String,
                        kind = s.int("kind", -1),
                        name = s.str("name"),
                        color = s.int("color", Source.DEFAULT_INK),
                        text = s.str("text"),
                        seconds = s.int("seconds", 300),
                        file = s.str("file"),
                        front = s.bool("front", true),
                    )
                },
                scenes = (m["scenes"] as List<*>).map { e ->
                    val s = e as Map<*, *>
                    Scene(
                        id = s["id"] as String,
                        name = s.str("name"),
                        audio = SceneAudio(s.bool("mic", true), s.bool("game", true), s.bool("musicOn", false)),
                        transition = s.int("transition", Scene.CUT),
                        layers = (s["layers"] as List<*>).map { l ->
                            val a = l as Map<*, *>
                            Layer(
                                id = a["id"] as String,
                                sourceId = a["source"] as String,
                                x = a.float("x", 0f),
                                y = a.float("y", 0f),
                                w = a.float("w", 1f),
                                h = a.float("h", 1f),
                                opacity = a.float("opacity", 1f),
                                shape = a.int("shape", Layer.SQUARE),
                                visible = a.bool("visible", true),
                            )
                        },
                    )
                },
                liveId = m["live"] as? String ?: "",
                music = m.str("music"),
                next = m.int("next", 1),
                canvas = m.int("canvas", CANVAS_DYNAMIC),
                aspect = m.float("aspect", 0f),
                target = m.str("target"),
                targetName = m.str("targetName"),
            )
        }

        /** A bare name: never a way out of the scene storage. */
        private fun safeFile(name: String) =
            if (name.isEmpty() || name.length > 128 || name.startsWith(".") || name.any { it == '/' || it == '\\' || it == '\u0000' }) "" else name

        private fun Layer.clamped(): Layer {
            fun finite(v: Float, d: Float) = if (v.isNaN() || v.isInfinite()) d else v
            val nw = finite(w, 1f).coerceIn(Layer.MIN_SIZE, 1f)
            val nh = finite(h, 1f).coerceIn(Layer.MIN_SIZE, 1f)
            return copy(
                w = nw,
                h = nh,
                x = finite(x, 0f).coerceIn(0f, 1f - nw),
                y = finite(y, 0f).coerceIn(0f, 1f - nh),
                opacity = finite(opacity, 1f).coerceIn(0f, 1f),
                shape = if (shape in Layer.SQUARE..Layer.CIRCLE) shape else Layer.SQUARE,
            )
        }

        private fun Map<*, *>.str(k: String) = this[k] as? String ?: ""
        private fun Map<*, *>.bool(k: String, d: Boolean) = this[k] as? Boolean ?: d
        private fun Map<*, *>.int(k: String, d: Int) = (this[k] as? Number)?.toDouble()?.takeIf { it.isFinite() }?.toLong()?.toInt() ?: d
        private fun Map<*, *>.float(k: String, d: Float) = (this[k] as? Number)?.toFloat() ?: d
    }
}
