/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.yasvara.rekam.core.scene

import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

private const val ASPECT = 16f / 9f

private fun built(): Collection {
    var c = Collection.default()
    c = SceneEditor.addScene(c, SceneStart.GAME_AND_CAMERA, c.liveId, ASPECT)
    c = SceneEditor.addScene(c, SceneStart.BE_RIGHT_BACK, c.liveId, ASPECT)
    return c
}

class JsonTest {
    @Test fun roundTrips() {
        val v = mapOf("a" to listOf(1.5, true, null, "x\"\n\\\u0001é"), "b" to mapOf("c" to 2.0))
        assertEquals(v, Json.parse(Json.write(v)))
    }

    @Test fun refusesMalformed() {
        for (bad in listOf("", "{", "[1,", "{\"a\"}", "{\"a\":1,}", "tru", "\"x", "\"\\q\"", "\"\\u12\"", "[1] 2", "1.2.3", "}")) {
            val failed = runCatching { Json.parse(bad) }.isFailure
            assertTrue("accepted: $bad", failed)
        }
    }

    @Test fun refusesDeepNesting() {
        assertTrue(runCatching { Json.parse("[".repeat(100_000)) }.isFailure)
    }

    @Test fun neverThrowsAnythingElseOnGarbage() {
        val r = Random(7)
        val alphabet = "{}[]\",:0123456789.eE+-tfn\\u a"
        repeat(20_000) {
            val s = String(CharArray(r.nextInt(40)) { alphabet[r.nextInt(alphabet.length)] })
            try {
                Json.parse(s)
            } catch (_: Json.Malformed) {
            }
        }
    }
}

class CollectionTest {
    @Test fun defaultIsOneDirectScene() {
        val c = Collection.default()
        assertEquals(1, c.scenes.size)
        assertTrue(ScenePlan.of(c, c.live).direct)
    }

    @Test fun encodesAndDecodes() {
        val c = built()
        assertEquals(c, Collection.decode(c.encode()))
    }

    @Test fun unreadableBecomesDefault() {
        for (bad in listOf(null, "", "nonsense", "[]", "{}", "{\"sources\":1,\"scenes\":2}")) {
            assertEquals(Collection.default(), Collection.decode(bad))
        }
    }

    @Test fun garbageNeverEscapes() {
        val base = built().encode()
        val r = Random(11)
        repeat(5000) {
            val b = StringBuilder(base)
            repeat(1 + r.nextInt(6)) { b.setCharAt(r.nextInt(b.length), "{}[]\",:0a-".random(kotlin.random.Random(r.nextInt())) ) }
            val c = Collection.decode(b.toString())
            assertTrue(c.scenes.isNotEmpty())
            assertTrue(c.scene(c.liveId) != null)
        }
    }

    @Test fun sanitizeClampsRects() {
        val c = Collection.default().let {
            it.copy(scenes = listOf(it.live.copy(layers = listOf(Layer("a", Collection.CAPTURE_ID, x = 5f, y = -3f, w = Float.NaN, h = 0f, opacity = 9f, shape = 44)))))
        }.sanitized()
        val l = c.live.layers.single()
        assertEquals(1f, l.w, 0f)
        assertEquals(Layer.MIN_SIZE, l.h, 0f)
        assertEquals(0f, l.x, 0f)
        assertEquals(0f, l.y, 0f)
        assertEquals(1f, l.opacity, 0f)
        assertEquals(Layer.SQUARE, l.shape)
    }

    @Test fun sanitizeDropsDanglingAndDuplicates() {
        val base = Collection.default()
        val c = base.copy(
            sources = base.sources + base.sources + Source("bad", 99, "x"),
            scenes = listOf(base.live.copy(layers = listOf(Layer("a", Collection.CAPTURE_ID), Layer("a", Collection.CAPTURE_ID), Layer("b", "ghost"), Layer("c", "bad")))),
        ).sanitized()
        assertEquals(1, c.sources.size)
        assertEquals(listOf("a"), c.live.layers.map { it.id })
    }

    @Test fun sanitizeEnforcesLimits() {
        val base = Collection.default()
        val many = (0 until 100).map { Scene("s$it", "n".repeat(500), layers = (0 until 100).map { j -> Layer("l$it-$j", Collection.CAPTURE_ID) }) }
        val c = base.copy(scenes = many, liveId = "s99").sanitized()
        assertEquals(Collection.MAX_SCENES, c.scenes.size)
        assertTrue(c.scenes.all { it.layers.size == Collection.MAX_LAYERS && it.name.length == Collection.MAX_NAME })
        assertEquals("s0", c.liveId)
    }

    @Test fun fileNamesCannotLeaveStorage() {
        for (bad in listOf("../../etc/passwd", "a/b", "..", ".hidden", "a\\b", "x".repeat(200))) {
            val c = Collection.default().copy(sources = listOf(Source(Collection.CAPTURE_ID, Source.CAPTURE, "c"), Source("i", Source.IMAGE, "i", file = bad)), music = bad).sanitized()
            assertEquals("", c.source("i")!!.file)
            assertEquals("", c.music)
        }
        assertEquals("a1.png", Collection.default().copy(music = "a1.png").sanitized().music)
    }

    @Test fun noScenesFallsBack() {
        assertEquals(Collection.default(), Collection.default().copy(scenes = emptyList()).sanitized())
    }

    @Test fun liveMustExist() {
        val c = built().copy(liveId = "ghost").sanitized()
        assertEquals(c.scenes.first().id, c.liveId)
    }
}

class SceneEditorTest {
    @Test fun newScenesGetUniqueIds() {
        var c = Collection.default()
        for (s in SceneStart.values()) c = SceneEditor.addScene(c, s, c.liveId, ASPECT)
        assertEquals(c.scenes.size, c.scenes.map { it.id }.toSet().size)
        val layers = c.scenes.flatMap { it.layers.map { l -> l.id } }
        assertEquals(layers.size, layers.toSet().size)
        assertEquals(c.sources.size, c.sources.map { it.id }.toSet().size)
        assertEquals(c, c.sanitized())
    }

    @Test fun duplicateCopiesLayersWithNewIds() {
        val c0 = built()
        val from = c0.scenes[1]
        val c = SceneEditor.addScene(c0, SceneStart.DUPLICATE, from.id, ASPECT)
        val copy = c.scenes.last()
        assertEquals(from.name + " copy", copy.name)
        assertEquals(from.layers.map { it.sourceId }, copy.layers.map { it.sourceId })
        assertTrue(copy.layers.map { it.id }.none { id -> from.layers.any { it.id == id } })
    }

    @Test fun duplicateOfUnknownIsNoOp() {
        val c = built()
        assertSame(c, SceneEditor.addScene(c, SceneStart.DUPLICATE, "ghost", ASPECT))
    }

    @Test fun sceneLimitHolds() {
        var c = Collection.default()
        repeat(Collection.MAX_SCENES + 5) { c = SceneEditor.addScene(c, SceneStart.EMPTY, c.liveId, ASPECT) }
        assertEquals(Collection.MAX_SCENES, c.scenes.size)
    }

    @Test fun captureSourceIsShared() {
        var c = Collection.default()
        repeat(3) { c = SceneEditor.addScene(c, SceneStart.GAME_AND_CAMERA, c.liveId, ASPECT) }
        assertEquals(1, c.sources.count { it.kind == Source.CAPTURE })
    }

    @Test fun liveSceneCannotBeDeleted() {
        val c = built()
        assertSame(c, SceneEditor.deleteScene(c, c.liveId))
    }

    @Test fun lastSceneCannotBeDeleted() {
        val c = Collection.default().copy(liveId = "ghost")
        assertEquals(c.scenes, SceneEditor.deleteScene(c, c.scenes[0].id).scenes)
    }

    @Test fun deletingDropsItsOwnSources() {
        val c0 = built()
        val brb = c0.scenes.last()
        val c = SceneEditor.deleteScene(c0, brb.id)
        assertEquals(2, c.scenes.size)
        assertTrue(c.sources.none { it.kind == Source.TIMER })
        assertTrue(c.sources.any { it.kind == Source.CAPTURE })
    }

    @Test fun sharedSourceSurvivesDeletingOneUser() {
        val c0 = built()
        val dup = SceneEditor.addScene(c0, SceneStart.DUPLICATE, c0.scenes.last().id, ASPECT)
        val c = SceneEditor.deleteScene(dup, c0.scenes.last().id)
        assertTrue(c.sources.any { it.kind == Source.TIMER })
    }

    @Test fun movingStopsAtTheEnds() {
        val c = built()
        val first = c.scenes[0].id
        assertSame(c, SceneEditor.moveScene(c, first, -1))
        assertEquals(first, SceneEditor.moveScene(c, first, 99).scenes.last().id)
        assertEquals(first, SceneEditor.moveScene(c, first, 1).scenes[1].id)
    }

    @Test fun renameIsBounded() {
        val c = built()
        val id = c.scenes[1].id
        assertEquals("BRB", SceneEditor.renameScene(c, id, "BRB").scene(id)!!.name)
        assertEquals(Collection.MAX_NAME, SceneEditor.renameScene(c, id, "x".repeat(99)).scene(id)!!.name.length)
    }

    @Test fun setLiveNeedsAKnownScene() {
        val c = built()
        assertEquals(c.scenes[1].id, SceneEditor.setLive(c, c.scenes[1].id).liveId)
        assertEquals(c.liveId, SceneEditor.setLive(c, "ghost").liveId)
    }

    @Test fun audioAndTransitionApplyToOneScene() {
        val c0 = built()
        val id = c0.scenes[1].id
        val c = SceneEditor.setTransition(SceneEditor.setAudio(c0, id, SceneAudio(false, false, true)), id, Scene.FADE)
        assertEquals(SceneAudio(false, false, true), c.scene(id)!!.audio)
        assertEquals(Scene.FADE, c.scene(id)!!.transition)
        assertEquals(c0.scenes[0], c.scenes[0])
        assertEquals(Scene.CUT, SceneEditor.setTransition(c, id, 77).scene(id)!!.transition)
    }

    @Test fun addLayerGoesOnTopAndStaysInside() {
        val c0 = Collection.default()
        for (kind in Source.CAPTURE..Source.COLOR) {
            val c = SceneEditor.addLayer(c0, c0.liveId, Source("", kind, "n"), ASPECT)
            val l = c.live.layers.last()
            assertEquals(l, c.sanitized().live.layers.last())
            assertEquals(kind, c.source(l.sourceId)!!.kind)
        }
    }

    @Test fun addingAnExistingSourceReusesIt() {
        val c0 = SceneEditor.addLayer(Collection.default(), "s0", Source("", Source.TEXT, "t", text = "hi"), ASPECT)
        val src = c0.sources.first { it.kind == Source.TEXT }
        val c = SceneEditor.addLayer(c0, "s0", src, ASPECT)
        assertEquals(c0.sources.size, c.sources.size)
        assertEquals(src.id, c.live.layers.last().sourceId)
    }

    @Test fun layerLimitHolds() {
        var c = Collection.default()
        repeat(40) { c = SceneEditor.addLayer(c, "s0", Source("", Source.COLOR, "c"), ASPECT) }
        assertEquals(Collection.MAX_LAYERS, c.live.layers.size)
    }

    @Test fun cameraIsARoundCircleAtAnyAspect() {
        val c = SceneEditor.addLayer(Collection.default(), "s0", Source("", Source.CAMERA, "c"), ASPECT)
        val l = c.live.layers.last()
        val q = Quad.of(l, 1920, 1080)
        assertEquals(q.halfW, q.halfH, 0.5f)
        assertEquals(Layer.CIRCLE, l.shape)
    }

    @Test fun replaceKeepsPlaceAndPrunesTheOld() {
        val c0 = SceneEditor.addLayer(Collection.default(), "s0", Source("", Source.TEXT, "t"), ASPECT)
        val before = c0.live.layers.last()
        val c = SceneEditor.replaceSource(c0, "s0", before.id, Source("", Source.IMAGE, "i", file = "a.png"))
        val after = c.live.layers.last()
        assertEquals(before.copy(sourceId = after.sourceId), after)
        assertEquals(Source.IMAGE, c.source(after.sourceId)!!.kind)
        assertTrue(c.sources.none { it.kind == Source.TEXT })
    }

    @Test fun updatingASourceChangesEveryUser() {
        val c0 = built()
        val brb = c0.scenes.last()
        val dup = SceneEditor.addScene(c0, SceneStart.DUPLICATE, brb.id, ASPECT)
        val text = dup.sources.first { it.kind == Source.TEXT }
        val c = SceneEditor.updateSource(dup, text.copy(text = "Back soon", kind = Source.COLOR))
        assertEquals("Back soon", c.source(text.id)!!.text)
        assertEquals(Source.TEXT, c.source(text.id)!!.kind)
    }

    @Test fun removeVisibleOpacityShapeReorder() {
        val c0 = SceneEditor.addLayer(SceneEditor.addLayer(Collection.default(), "s0", Source("", Source.TEXT, "a"), ASPECT), "s0", Source("", Source.TIMER, "b"), ASPECT)
        val top = c0.live.layers.last().id
        assertFalse(SceneEditor.setVisible(c0, "s0", top, false).live.layers.last().visible)
        assertEquals(1f, SceneEditor.setOpacity(c0, "s0", top, 4f).live.layers.last().opacity, 0f)
        assertEquals(Layer.CIRCLE, SceneEditor.setShape(c0, "s0", top, Layer.CIRCLE).live.layers.last().shape)
        assertEquals(Layer.SQUARE, SceneEditor.setShape(c0, "s0", top, 9).live.layers.last().shape)
        assertEquals(top, SceneEditor.reorder(c0, "s0", top, -1).live.layers[1].id)
        assertEquals(top, SceneEditor.reorder(c0, "s0", top, 5).live.layers.last().id)
        val removed = SceneEditor.removeLayer(c0, "s0", top)
        assertEquals(2, removed.live.layers.size)
        assertTrue(removed.sources.none { it.kind == Source.TIMER })
    }

    @Test fun dragStaysInsideTheOutput() {
        val l = Layer("a", "s", 0.4f, 0.4f, 0.2f, 0.2f)
        val far = SceneEditor.drag(l, 9f, 9f)
        assertEquals(0.8f, far.x, 1e-5f)
        assertEquals(0.8f, far.y, 1e-5f)
        val back = SceneEditor.drag(l, -9f, -9f)
        assertEquals(0f, back.x, 0f)
        assertEquals(0f, back.y, 0f)
    }

    @Test fun dragSnapsToCentreAndEdges() {
        val l = Layer("a", "s", 0.1f, 0.1f, 0.2f, 0.2f)
        val c = SceneEditor.drag(l, 0.31f, 0.29f)
        assertTrue(c.guideX && c.guideY)
        assertEquals(0.4f, c.x, 1e-5f)
        assertEquals(0.4f, c.y, 1e-5f)
        val e = SceneEditor.drag(l, -0.09f, 0.1f)
        assertFalse(e.guideX)
        assertEquals(0f, e.x, 0f)
        assertEquals(0.2f, e.y, 1e-5f)
        val far = SceneEditor.drag(l, 0.69f, 0f)
        assertEquals(0.8f, far.x, 1e-5f)
    }

    @Test fun resizeKeepsProportionsAndStaysInside() {
        val l = Layer("a", "s", 0.5f, 0.5f, 0.2f, 0.4f)
        val big = SceneEditor.resize(l, 9f)
        assertEquals(2f, big.h / big.w, 1e-4f)
        assertTrue(big.x + big.w <= 1f + 1e-5f && big.y + big.h <= 1f + 1e-5f)
        val small = SceneEditor.resize(l, -9f)
        assertTrue(small.w >= Layer.MIN_SIZE && small.h >= Layer.MIN_SIZE)
    }

    @Test fun setRectMovesOneLayer() {
        val c0 = SceneEditor.addLayer(Collection.default(), "s0", Source("", Source.TEXT, "t"), ASPECT)
        val top = c0.live.layers.last()
        val c = SceneEditor.setRect(c0, "s0", top.id, 0.1f, 0.2f, 0.3f, 0.4f)
        assertEquals(top.copy(x = 0.1f, y = 0.2f, w = 0.3f, h = 0.4f), c.live.layers.last())
        assertEquals(c0.live.layers.first(), c.live.layers.first())
    }

    @Test fun unknownIdsChangeNothing() {
        val c = built()
        assertEquals(c, SceneEditor.setOpacity(c, "ghost", "ghost", 0.5f))
        assertEquals(c, SceneEditor.setVisible(c, c.liveId, "ghost", false))
        assertEquals(c, SceneEditor.reorder(c, c.liveId, "ghost", 1))
        assertEquals(c, SceneEditor.renameScene(c, "ghost", "x"))
    }
}

class SceneHistoryTest {
    @Test fun undoReturnsToThePast() {
        val h = SceneHistory()
        val a = built()
        h.push(a)
        val b = SceneEditor.renameScene(a, a.scenes[1].id, "other")
        assertTrue(h.canUndo)
        assertEquals(a, h.undo(b))
        assertFalse(h.canUndo)
        assertSame(b, h.undo(b))
    }

    @Test fun limitDropsTheOldest() {
        val h = SceneHistory(limit = 2)
        var c = built()
        val states = ArrayList<Collection>()
        repeat(4) { i ->
            h.push(c)
            states += c
            c = SceneEditor.renameScene(c, c.scenes[1].id, "n$i")
        }
        c = h.undo(c)
        assertEquals(states[3], c)
        c = h.undo(c)
        assertEquals(states[2], c)
        assertFalse(h.canUndo)
    }

    @Test fun sameStateIsNotPushedTwice() {
        val h = SceneHistory()
        val a = built()
        h.push(a)
        h.push(a)
        h.undo(a)
        assertFalse(h.canUndo)
    }

    @Test fun undoKeepsWhatIsOnAir() {
        val h = SceneHistory()
        val a = built()
        h.push(a)
        val onAir = SceneEditor.setLive(a, a.scenes[2].id)
        assertEquals(a.scenes[2].id, h.undo(onAir).liveId)
    }

    @Test fun undoNeverPointsAtAGoneScene() {
        val h = SceneHistory()
        val a = built()
        h.push(a)
        val more = SceneEditor.addScene(a, SceneStart.EMPTY, a.liveId, ASPECT)
        val onNew = SceneEditor.setLive(more, more.scenes.last().id)
        assertEquals(a.liveId, h.undo(onNew).liveId)
    }
}

class ScenePlanTest {
    @Test fun fullFrameCaptureIsDirect() {
        val c = Collection.default()
        val p = ScenePlan.of(c, c.live)
        assertTrue(p.direct && p.capture)
        assertNull(p.cameraFront)
        assertFalse(p.ticking)
    }

    @Test fun anythingElseIsComposited() {
        val c = Collection.default()
        val l = c.live.layers[0]
        fun plan(n: Layer) = ScenePlan.of(c, c.live.copy(layers = listOf(n)))
        assertFalse(plan(l.copy(opacity = 0.9f)).direct)
        assertFalse(plan(l.copy(w = 0.5f)).direct)
        assertFalse(plan(l.copy(shape = Layer.ROUNDED)).direct)
        assertFalse(ScenePlan.of(c, c.live.copy(layers = emptyList())).direct)
        val more = SceneEditor.addLayer(c, c.liveId, Source("", Source.TEXT, "t"), ASPECT)
        assertFalse(ScenePlan.of(more, more.live).direct)
    }

    @Test fun hiddenLayersDoNotCount() {
        val c0 = SceneEditor.addLayer(Collection.default(), "s0", Source("", Source.CAMERA, "c", front = false), ASPECT)
        val camera = c0.live.layers.last().id
        assertEquals(false, ScenePlan.of(c0, c0.live).cameraFront)
        val c = SceneEditor.setVisible(c0, "s0", camera, false)
        val p = ScenePlan.of(c, c.live)
        assertNull(p.cameraFront)
        assertTrue(p.direct)
    }

    @Test fun sceneWithoutCaptureReleasesIt() {
        val c = built()
        val p = ScenePlan.of(c, c.scenes.last())
        assertFalse(p.capture)
        assertTrue(p.ticking)
    }

    @Test fun videosAreListed() {
        val c = SceneEditor.addLayer(Collection.default(), "s0", Source("", Source.VIDEO, "v", file = "v.mp4"), ASPECT)
        assertEquals(setOf(c.live.layers.last().sourceId), ScenePlan.of(c, c.live).videos)
    }
}

class GeometryTest {
    @Test fun quadMapsCornersToClipSpace() {
        val q = Quad.of(Layer("a", "s", 0.25f, 0.5f, 0.5f, 0.25f), 100, 100)
        fun map(x: Float, y: Float) = q.matrix[0] * x + q.matrix[12] to q.matrix[5] * y + q.matrix[13]
        assertEquals(-0.5f to 0f, map(0f, 0f))
        assertEquals(0.5f to -0.5f, map(1f, 1f))
    }

    @Test fun fullFrameIsWholeClipSpace() {
        val q = Quad.of(Layer("a", "s"), 1920, 1080)
        assertEquals(2f, q.matrix[0], 0f)
        assertEquals(-2f, q.matrix[5], 0f)
        assertEquals(-1f, q.matrix[12], 0f)
        assertEquals(1f, q.matrix[13], 0f)
        assertEquals(0f, q.radius, 0f)
        assertEquals(960f, q.halfW, 0f)
    }

    @Test fun shapesSetTheRadius() {
        val l = Layer("a", "s", w = 0.5f, h = 0.5f, shape = Layer.CIRCLE)
        assertEquals(50f, Quad.of(l, 200, 400).radius, 0f)
        assertEquals(14f, Quad.of(l.copy(shape = Layer.ROUNDED), 200, 400).radius, 1e-3f)
    }

    @Test fun coverCropsTheLongerAxis() {
        val wide = Crop.cover(200, 100, 100f, 100f)
        assertEquals(0.5f, wide.us, 1e-5f)
        assertEquals(0.25f, wide.u0, 1e-5f)
        assertEquals(1f, wide.vs, 0f)
        val tall = Crop.cover(100, 200, 100f, 100f)
        assertEquals(0.5f, tall.vs, 1e-5f)
        assertEquals(0.25f, tall.v0, 1e-5f)
        assertEquals(Crop(0f, 0f, 1f, 1f), Crop.cover(0, 0, 1f, 1f))
    }

    @Test fun fitKeepsAspectInside() {
        val (w, h) = Crop.fit(200, 100, 100f, 100f)
        assertEquals(1f, w, 1e-5f)
        assertEquals(0.5f, h, 1e-5f)
    }
}

class SceneClocksTest {
    @Test fun countdownRunsToZero() {
        val c = Countdown(90, 1_000_000_000L)
        assertEquals(90, c.remaining(0))
        assertEquals(90, c.remaining(1_000_000_000L))
        assertEquals(60, c.remaining(31_000_000_000L))
        assertEquals(0, c.remaining(999_000_000_000L))
    }

    @Test fun formats() {
        assertEquals("05:00", Countdown.format(300))
        assertEquals("00:09", Countdown.format(9))
        assertEquals("1:01:05", Countdown.format(3665))
        assertEquals("00:00", Countdown.format(-3))
    }

    @Test fun cutIsInstantFadeTakesItsTime() {
        assertEquals(1f, Transition(Scene.CUT, 0).strength(0), 0f)
        val f = Transition(Scene.FADE, 100)
        assertEquals(0f, f.strength(50), 0f)
        assertEquals(0.5f, f.strength(100 + Transition.FADE_NS / 2), 1e-3f)
        assertTrue(f.done(100 + Transition.FADE_NS))
        assertNotEquals(true, f.done(100))
    }

    @Test fun sceneMutes() {
        assertEquals(SceneMutes(mic = true, game = false, music = true), SceneMutes.of(SceneAudio(mic = false, game = true, music = false)))
    }
}

class CanvasTest {
    private fun camera(c: Collection) = c.scenes[1].layers[1]

    @Test fun orientFollowsTheChoice() {
        assertEquals(1080 to 2400, Canvas.orient(2400, 1080, Collection.CANVAS_VERTICAL))
        assertEquals(2400 to 1080, Canvas.orient(1080, 2400, Collection.CANVAS_HORIZONTAL))
        assertEquals(1080 to 2400, Canvas.orient(1080, 2400, Collection.CANVAS_DYNAMIC))
        assertEquals(2400 to 1080, Canvas.orient(2400, 1080, Collection.CANVAS_DYNAMIC))
    }

    @Test fun aRequestedAppWinsOverTheSavedChoice() {
        assertEquals("game", Canvas.startTarget("game", ""))
        assertEquals("game", Canvas.startTarget("game", "other"))
    }

    @Test fun aStartWithoutChoiceUsesTheSavedOne() {
        assertEquals("other", Canvas.startTarget(null, "other"))
        assertNull(Canvas.startTarget(null, ""))
        assertNull(Canvas.startTarget(null, null))
    }

    @Test fun captureIsShapedLikeTheScreen() {
        assertEquals(2400 to 1080, Canvas.captureSize(1080, 2400, 2772, 1280))
        assertEquals(1080 to 2400, Canvas.captureSize(1080, 2400, 1280, 2772))
        assertEquals(2400 to 1080, Canvas.captureSize(2400, 1080, 2772, 1280))
    }

    @Test fun reflowKeepsARoundLayerRound() {
        val c = built().copy(aspect = ASPECT)
        val before = camera(c)
        val after = camera(SceneEditor.reflow(c, 9f / 16f))
        assertEquals(before.w * ASPECT / before.h, after.w * (9f / 16f) / after.h, 0.001f)
    }

    @Test fun reflowThereAndBackReturns() {
        var c = built().copy(aspect = ASPECT)
        c = SceneEditor.setRect(c, c.scenes[1].id, camera(c).id, 0.4f, 0.4f, 0.1f, 0.1f)
        val back = camera(SceneEditor.reflow(SceneEditor.reflow(c, 9f / 16f), ASPECT))
        val first = camera(c)
        assertEquals(first.w, back.w, 0.001f)
        assertEquals(first.h, back.h, 0.001f)
        assertEquals(first.x, back.x, 0.001f)
        assertEquals(first.y, back.y, 0.001f)
    }

    @Test fun reflowLeavesWhatFillsASide() {
        val c = built().copy(aspect = ASPECT)
        val full = SceneEditor.reflow(c, 9f / 16f).scenes[1].layers[0]
        assertEquals(1f, full.w, 0f)
        assertEquals(1f, full.h, 0f)
    }

    @Test fun reflowNeverMakesAStripOfALargeLayer() {
        var c = built().copy(aspect = 2.16f)
        val game = c.scenes[1].layers[0]
        c = SceneEditor.setRect(c, c.scenes[1].id, game.id, 0.02f, 0.02f, 0.95f, 0.95f)
        val l = SceneEditor.reflow(c, 0.46f).scenes[1].layers[0]
        assertEquals(0.95f, l.w, 0.001f)
        assertEquals(0.95f, l.h, 0.001f)
    }

    @Test fun fillCoversTheOutput() {
        var c = built()
        val game = c.scenes[1].layers[0]
        c = SceneEditor.setRect(c, c.scenes[1].id, game.id, 0f, 0.38f, 1f, 0.23f)
        val l = SceneEditor.fill(c, c.scenes[1].id, game.id).scenes[1].layers[0]
        assertEquals(listOf(0f, 0f, 1f, 1f), listOf(l.x, l.y, l.w, l.h))
    }

    @Test fun reflowStaysInside() {
        var c = built().copy(aspect = ASPECT)
        c = SceneEditor.setRect(c, c.scenes[1].id, camera(c).id, 0.1f, 0.1f, 0.8f, 0.8f)
        val l = camera(SceneEditor.reflow(c, 9f / 16f))
        assertTrue(l.x >= 0f && l.y >= 0f && l.x + l.w <= 1.0001f && l.y + l.h <= 1.0001f)
    }

    @Test fun reflowIsIdempotent() {
        val c = SceneEditor.reflow(built().copy(aspect = ASPECT), 0.5f)
        assertSame(c, SceneEditor.reflow(c, 0.5f))
    }

    @Test fun unknownAspectIsStampedWhenItMatches() {
        val c = SceneEditor.reflow(built(), 2f)
        assertEquals(2f, c.aspect, 0f)
        assertEquals(built().scenes, c.scenes)
    }

    @Test fun canvasAndTargetSurviveTheDocument() {
        val c = SceneEditor.setCaptureTarget(SceneEditor.setCanvas(built(), Collection.CANVAS_VERTICAL), "com.miHoYo.GenshinImpact", "Genshin Impact")
        val back = Collection.decode(c.encode())
        assertEquals(Collection.CANVAS_VERTICAL, back.canvas)
        assertEquals("com.miHoYo.GenshinImpact", back.target)
        assertEquals("Genshin Impact", back.targetName)
    }

    @Test fun oldDocumentsReadAsDynamicAndEntireScreen() {
        val c = Collection.decode(built().encode().replace("\"canvas\"", "\"x\"").replace("\"target\"", "\"y\""))
        assertEquals(Collection.CANVAS_DYNAMIC, c.canvas)
        assertEquals("", c.target)
    }

    @Test fun entireScreenForgetsTheName() {
        val c = SceneEditor.setCaptureTarget(SceneEditor.setCaptureTarget(built(), "a.b", "A"), "", "A")
        assertEquals("", c.target)
        assertEquals("", c.targetName)
    }

    @Test fun hostileValuesAreDropped() {
        val c = built().copy(canvas = 99, aspect = Float.NaN, target = "../../evil pkg").sanitized()
        assertEquals(Collection.CANVAS_DYNAMIC, c.canvas)
        assertEquals(0f, c.aspect, 0f)
        assertEquals("", c.target)
    }

    @Test fun cameraCoversUpright() {
        val f = CameraFit.of(100f, 100f, 0, 1280, 720)
        assertEquals(1f, f.scaleX, 0.001f)
        assertEquals(1280f / 720f, f.scaleY, 0.001f)
        assertEquals(0f, f.degrees, 0f)
    }

    @Test fun cameraTurnsAgainstTheDisplay() {
        val f = CameraFit.of(200f, 100f, 90, 1280, 720)
        assertEquals(-90f, f.degrees, 0f)
        // Upright on screen it is 200 wide and 112.5 high; before the turn its sides swap.
        assertEquals(112.5f / 200f, f.scaleX, 0.01f)
        assertEquals(200f / 100f, f.scaleY, 0.01f)
    }

    @Test fun cameraIgnoresAnEmptyView() {
        assertEquals(CameraFit(1f, 1f, 0f), CameraFit.of(0f, 0f, 90, 1280, 720))
    }
}
