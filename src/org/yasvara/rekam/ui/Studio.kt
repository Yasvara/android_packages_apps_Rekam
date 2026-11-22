/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.yasvara.rekam.ui

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import android.view.TextureView
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import java.io.File
import java.util.UUID
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.yasvara.rekam.R
import org.yasvara.rekam.RekamState
import org.yasvara.rekam.client.RekamClient
import org.yasvara.rekam.controls.HideFromCapture
import org.yasvara.rekam.controls.OverlayOwner
import org.yasvara.rekam.controls.ProgramView
import org.yasvara.rekam.controls.ShowInCapture
import org.yasvara.rekam.core.InterfaceSettings
import org.yasvara.rekam.core.scene.CameraFit
import org.yasvara.rekam.core.scene.Canvas
import org.yasvara.rekam.core.scene.Collection
import org.yasvara.rekam.core.scene.Countdown
import org.yasvara.rekam.core.scene.Layer
import org.yasvara.rekam.core.scene.Scene
import org.yasvara.rekam.core.scene.SceneAudio
import org.yasvara.rekam.core.scene.SceneEditor
import org.yasvara.rekam.core.scene.SceneHistory
import org.yasvara.rekam.core.scene.ScenePlan
import org.yasvara.rekam.core.scene.SceneStart
import org.yasvara.rekam.core.scene.Source
import org.yasvara.rekam.engine.SceneCamera
import org.yasvara.rekam.engine.SceneMedia

/** Text fields ask for the keyboard through this: the window takes focus only while one has it. */
private val LocalTextFocus = staticCompositionLocalOf<(Boolean) -> Unit> { {} }

@Composable
private fun Modifier.typing(): Modifier {
    val report = LocalTextFocus.current
    return onFocusChanged { report(it.isFocused) }
}

/**
 * Builds scenes with a thumb, live. An overlay window that takes no focus, so the app below stays
 * resumed and a game keeps running into the preview. The engine owns the collection; this edits a
 * working copy and writes it back as it changes, so what is on air follows at once. Tapping a scene
 * only opens it: nothing reaches viewers from another scene until Go live.
 */
class StudioService : Service() {
    private lateinit var client: RekamClient
    private lateinit var wm: WindowManager
    private var view: ComposeView? = null
    private lateinit var params: WindowManager.LayoutParams

    override fun onBind(intent: Intent): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WindowManager::class.java)
        client = RekamClient(this).also { it.connect() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (view == null) show()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        view?.let { runCatching { wm.removeViewImmediate(it) } }
        view = null
        client.disconnect()
        super.onDestroy()
    }

    private fun show() {
        params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            setSystemApplicationOverlay(true)
        }
        val owner = OverlayOwner()
        val compose = ComposeView(this).apply {
            setViewTreeLifecycleOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool)
            setContent {
                CompositionLocalProvider(LocalOnBackPressedDispatcherOwner provides owner, LocalTextFocus provides ::setTyping) {
                    val ctx = LocalContext.current
                    val dark = (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
                    MaterialTheme(colorScheme = if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)) {
                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
                            HideFromCapture()
                            Studio(client, ::stopSelf)
                        }
                    }
                }
            }
        }
        wm.addView(compose, params)
        view = compose
    }

    private fun setTyping(typing: Boolean) {
        val v = view ?: return
        val f = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        params.flags = if (typing) params.flags and f.inv() else params.flags or f
        runCatching { wm.updateViewLayout(v, params) }
    }
}

/** Hosts the system's file picker, which needs an activity, and copies the choice into scene storage. */
class PickerActivity : ComponentActivity() {
    private val scope = MainScope()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val kind = intent.getIntExtra(EXTRA_KIND, KIND_IMAGE)
        fun done(uri: Uri?, ext: String) {
            if (uri == null) {
                finishWith(null)
                return
            }
            scope.launch { finishWith(importFile(this@PickerActivity, uri, ext)) }
        }
        if (kind == KIND_AUDIO) {
            registerForActivityResult(ActivityResultContracts.OpenDocument()) { done(it, "m4a") }.launch(arrayOf("audio/*"))
        } else {
            val only = if (kind == KIND_VIDEO) ActivityResultContracts.PickVisualMedia.VideoOnly else ActivityResultContracts.PickVisualMedia.ImageOnly
            registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { done(it, if (kind == KIND_VIDEO) "mp4" else "img") }
                .launch(PickVisualMediaRequest(only))
        }
    }

    private fun finishWith(name: String?) {
        pending?.invoke(name)
        pending = null
        finish()
    }

    companion object {
        private const val EXTRA_KIND = "kind"
        const val KIND_IMAGE = 0
        const val KIND_VIDEO = 1
        const val KIND_AUDIO = 2
        /** The window waiting for a choice; one at a time, in this process. */
        private var pending: ((String?) -> Unit)? = null

        /** [done] gets the stored file's name, or null if nothing was chosen. */
        fun pick(context: Context, kind: Int, done: (String?) -> Unit) {
            pending = done
            context.startActivity(Intent(context, PickerActivity::class.java).putExtra(EXTRA_KIND, kind).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}

/** The editor's state: a working copy of the engine's collection, and undo. */
private class StudioModel(private val client: RekamClient) {
    var doc by mutableStateOf<Collection?>(null)
    var editId by mutableStateOf("")
    var selected by mutableStateOf<String?>(null)
    var guideX by mutableStateOf(false)
    var guideY by mutableStateOf(false)
    var canUndo by mutableStateOf(false)
    /** While a finger is on a layer: the engine's echoes must not move it back. */
    var dragging = false
    private val history = SceneHistory()
    private var lastWriteMs = 0L

    val scene: Scene? get() = doc?.let { it.scene(editId) ?: it.scenes.firstOrNull() }

    /** Takes the engine's copy unless it is what this editor already holds. */
    fun adopt(c: Collection) {
        // An echo of a write still under way is older than what this editor holds.
        if (dragging || c == doc || SystemClock.uptimeMillis() - lastWriteMs < ECHO_MS) return
        doc = c
        if (c.scene(editId) == null) {
            editId = c.liveId
            selected = null
        }
    }

    /** Lays the document out for the output's [aspect]; the shape follows the canvas, so no undo entry. */
    fun fit(aspect: Float) {
        val d = doc ?: return
        if (dragging) return
        val n = SceneEditor.reflow(d, aspect)
        if (n == d) return
        doc = n
        write(n)
    }

    /** One undoable edit. */
    fun edit(change: (Collection) -> Collection) {
        val d = doc ?: return
        val n = change(d)
        if (n == d) return
        history.push(d)
        canUndo = history.canUndo
        doc = n
        write(n)
    }

    fun startDrag() {
        doc?.let { history.push(it) }
        canUndo = history.canUndo
        dragging = true
    }

    /** A step of a drag: no undo entry, and at most one write per frame. */
    fun dragTo(change: (Collection) -> Collection) {
        val d = doc ?: return
        val n = change(d)
        doc = n
        val now = SystemClock.uptimeMillis()
        if (now - lastWriteMs >= PUSH_MS) write(n)
    }

    /** A slider's step: its first one is what undo returns to. */
    fun slide(change: (Collection) -> Collection) {
        if (!dragging) startDrag()
        dragTo(change)
    }

    fun endDrag() {
        dragging = false
        guideX = false
        guideY = false
        doc?.let(::write)
    }

    private fun write(c: Collection) {
        lastWriteMs = SystemClock.uptimeMillis()
        client.setScenes(c)
    }

    fun undo() {
        val d = doc ?: return
        val n = history.undo(d)
        canUndo = history.canUndo
        doc = n
        selected = null
        if (n.scene(editId) == null) editId = n.liveId
        write(n)
    }

    private companion object {
        const val PUSH_MS = 33L
        const val ECHO_MS = 1000L
    }
}

private enum class Tab(val label: Int) { LAYERS(R.string.layers), AUDIO(R.string.audio), SCENE(R.string.scene), STREAM(R.string.stream) }

private enum class Sheet { ADD, REPLACE, NEW_SCENE }

/** The output's width over height: the real one while recording; what [canvas] will give otherwise. */
private fun outputAspect(ctx: android.content.Context, canvas: Int, state: RekamState): Float {
    if (state.phase == RekamState.RECORDING && state.planHeight > 0) return state.planWidth.toFloat() / state.planHeight
    val m = DisplayMetrics()
    ctx.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(m)
    val (w, h) = Canvas.orient(m.widthPixels, m.heightPixels, canvas)
    return w.toFloat() / h
}

@Composable
private fun Studio(client: RekamClient, onClose: () -> Unit) {
    val state by client.state.collectAsState()
    val model = remember { StudioModel(client) }
    val ctx = LocalContext.current
    val recording = state.phase == RekamState.RECORDING
    LaunchedEffect(state.sceneRevision) {
        while (true) {
            val c = withContext(Dispatchers.IO) { client.scenes() }
            if (c != null) {
                model.adopt(c)
                break
            }
            delay(100)
        }
    }
    val doc = model.doc ?: return
    val scene = model.scene ?: return
    val turned = LocalConfiguration.current.orientation
    val aspect = remember(doc.canvas, state.phase, state.planWidth, state.planHeight, turned) { outputAspect(ctx, doc.canvas, state) }
    LaunchedEffect(aspect, doc.aspect) { model.fit(aspect) }
    var tab by remember { mutableStateOf(Tab.LAYERS) }
    var sheet by remember { mutableStateOf<Sheet?>(null) }
    val landscape = LocalConfiguration.current.screenWidthDp > LocalConfiguration.current.screenHeightDp
    val onAir = scene.id == doc.liveId

    val canvas: @Composable (Modifier) -> Unit = { m ->
        Column(m) {
            Stage(client, model, doc, scene, aspect, onAir && recording, idle = state.phase == RekamState.IDLE)
            StatusRow(model, onAir)
            CanvasChoice(model, doc, enabled = state.phase == RekamState.IDLE)
        }
    }
    val panel: @Composable (Modifier) -> Unit = { m ->
        Column(m.padding(top = 8.dp)) {
            SceneStrip(model, doc) { sheet = Sheet.NEW_SCENE }
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
                Tab.entries.forEachIndexed { i, t ->
                    SegmentedButton(tab == t, { tab = t }, SegmentedButtonDefaults.itemShape(i, Tab.entries.size), label = { Text(stringResource(t.label), maxLines = 1) })
                }
            }
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when (tab) {
                    Tab.LAYERS -> LayersTab(model, doc, scene, state.phase == RekamState.IDLE, onAdd = { sheet = Sheet.ADD }, onReplace = { sheet = Sheet.REPLACE })
                    Tab.AUDIO -> AudioTab(model, doc, scene)
                    Tab.SCENE -> {
                        SceneTab(model, doc, scene, aspect)
                        ShowInCapture(InterfaceSettings.unpack(state.interfaceSettings)) { client.setInterface(it) }
                    }
                    Tab.STREAM -> StreamTab(client, state)
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }

    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        TopBar(state, onClose)
        if (landscape) {
            Row(Modifier.fillMaxSize()) {
                canvas(Modifier.weight(1.2f).padding(horizontal = 12.dp))
                panel(Modifier.weight(1f).fillMaxHeight())
            }
        } else {
            canvas(Modifier.fillMaxWidth().padding(horizontal = 12.dp))
            panel(Modifier.fillMaxWidth().weight(1f))
        }
    }

    sheet?.let { kind ->
        SourceSheet(kind, model, doc, scene, aspect, state.phase == RekamState.IDLE) { sheet = null }
    }
}

@Composable
private fun TopBar(state: RekamState, onClose: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.studio), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
        TextButton(onClick = onClose) { Text(stringResource(R.string.close)) }
        if (state.phase == RekamState.RECORDING) {
            var now by remember { mutableStateOf(SystemClock.elapsedRealtime()) }
            LaunchedEffect(Unit) {
                while (true) {
                    now = SystemClock.elapsedRealtime()
                    delay(500)
                }
            }
            val ms = if (state.paused) state.recordedMs else now - state.sinceMs
            Surface(shape = CircleShape, color = cs.errorContainer) {
                Text(
                    Countdown.format((ms / 1000).toInt()),
                    Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    style = MaterialTheme.typography.labelLarge,
                    color = cs.onErrorContainer,
                )
            }
        }
    }
}

/** The output. On air and recording it shows the real program under the handles. */
@Composable
private fun Stage(client: RekamClient, model: StudioModel, doc: Collection, scene: Scene, aspect: Float, program: Boolean, idle: Boolean) {
    val cs = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val latestScene by rememberUpdatedState(scene)
    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        val config = LocalConfiguration.current
        val tallest = config.screenHeightDp.dp * (if (config.screenWidthDp > config.screenHeightDp) 0.5f else 0.42f)
        val width: Dp = minOf(maxWidth, tallest * aspect)
        val high = width / aspect
        val onAir = scene.id == doc.liveId
        Box(
            Modifier.width(width).height(high)
                .clip(RoundedCornerShape(14.dp))
                .border(BorderStroke(2.dp, if (onAir) cs.error else cs.outlineVariant), RoundedCornerShape(14.dp))
                .background(Color.Black)
                .pointerInput(Unit) {
                    val handlePx = 28.dp.toPx()
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val outW = size.width.toFloat()
                        val outH = size.height.toFloat()
                        val s = latestScene
                        val sel = s.layers.firstOrNull { it.id == model.selected && it.visible }
                        val sizing = sel != null && hypot((sel.x + sel.w) * outW - down.position.x, (sel.y + sel.h) * outH - down.position.y) <= handlePx
                        val hit = if (sizing) sel else s.layers.lastOrNull { l ->
                            l.visible && down.position.x / outW in l.x..(l.x + l.w) && down.position.y / outH in l.y..(l.y + l.h)
                        }
                        model.selected = hit?.id
                        if (hit == null) return@awaitEachGesture
                        var moved = false
                        while (true) {
                            val e = awaitPointerEvent()
                            val c = e.changes.firstOrNull { it.id == down.id } ?: break
                            if (!c.pressed) break
                            val dx = (c.position.x - down.position.x) / outW
                            val dy = (c.position.y - down.position.y) / outH
                            if (!moved && (abs(dx) * outW > SLOP || abs(dy) * outH > SLOP)) {
                                moved = true
                                model.startDrag()
                            }
                            if (moved) {
                                c.consume()
                                if (sizing) {
                                    val r = SceneEditor.resize(hit, dx)
                                    model.dragTo { SceneEditor.setRect(it, s.id, hit.id, r.x, r.y, r.w, r.h) }
                                } else {
                                    val m = SceneEditor.drag(hit, dx, dy)
                                    model.guideX = m.guideX
                                    model.guideY = m.guideY
                                    model.dragTo { SceneEditor.setRect(it, s.id, hit.id, m.x, m.y, hit.w, hit.h) }
                                }
                            }
                        }
                        if (moved) model.endDrag()
                    }
                },
        ) {
            if (program) {
                ProgramView(client, Modifier.fillMaxSize())
            } else {
                // One mirror to go round: the first capture layer shows the screen as it is now.
                val mirrored = if (idle) scene.layers.firstOrNull { it.visible && doc.source(it.sourceId)?.kind == Source.CAPTURE }?.id else null
                // The camera has one owner: while the engine shows it, this editor can't.
                val camera = if (idle || ScenePlan.of(doc, doc.live).cameraFront == null) {
                    scene.layers.firstOrNull { it.visible && doc.source(it.sourceId)?.kind == Source.CAMERA }?.id
                } else {
                    null
                }
                for (l in scene.layers) {
                    if (!l.visible) continue
                    val src = doc.source(l.sourceId) ?: continue
                    LayerView(client, l, src, width, high, l.id == mirrored, l.id == camera, doc.targetName)
                }
            }
            if (model.guideX) Box(Modifier.fillMaxHeight().width(1.dp).align(Alignment.TopCenter).background(cs.primary))
            if (model.guideY) Box(Modifier.fillMaxWidth().height(1.dp).align(Alignment.CenterStart).background(cs.primary))
            scene.layers.firstOrNull { it.id == model.selected && it.visible }?.let { l ->
                val shape = layerShape(l, width, high)
                Box(
                    Modifier.offset(width * l.x, high * l.y).size(width * l.w, high * l.h)
                        .border(BorderStroke(2.dp, cs.primary), shape),
                )
                val dot = 16.dp
                val cx = (width * (l.x + l.w) - dot / 2).coerceIn(0.dp, width - dot)
                val cy = (high * (l.y + l.h) - dot / 2).coerceIn(0.dp, high - dot)
                with(density) {
                    Box(Modifier.offset(cx, cy).size(dot).clip(CircleShape).background(cs.primary).border(2.dp, cs.onPrimary, CircleShape))
                }
            }
        }
    }
}

private fun layerShape(l: Layer, outW: Dp, outH: Dp): Shape = when (l.shape) {
    Layer.CIRCLE -> CircleShape
    Layer.ROUNDED -> RoundedCornerShape(min((outW * l.w).value, (outH * l.h).value).dp * 0.14f)
    else -> RoundedCornerShape(0.dp)
}

/** A layer as this editor can show it: real images and words, a stand-in for what is live. */
@Composable
private fun LayerView(client: RekamClient, l: Layer, s: Source, outW: Dp, outH: Dp, mirrored: Boolean, camera: Boolean, targetName: String) {
    val cs = MaterialTheme.colorScheme
    val w = outW * l.w
    val h = outH * l.h
    Box(
        Modifier.offset(outW * l.x, outH * l.y).size(w, h).alpha(l.opacity).clip(layerShape(l, outW, outH))
            .background(
                when (s.kind) {
                    Source.COLOR -> Color(s.color or (0xFF shl 24))
                    Source.TEXT, Source.TIMER -> Color.Transparent
                    else -> cs.surfaceContainerHighest
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (mirrored) {
            // Shaped like the screen and cropped by the layer, as the recording will be.
            val ctx = LocalContext.current
            val turned = LocalConfiguration.current.orientation
            val screen = remember(turned) { screenAspect(ctx) }
            val coverW = if (screen > w / h) h * screen else w
            key(turned) { ProgramView(client, Modifier.requiredSize(coverW, coverW / screen)) }
        }
        if (camera) CameraPreview(s.front, Modifier.fillMaxSize())
        if (s.kind == Source.CAPTURE && targetName.isNotEmpty()) {
            Surface(shape = CircleShape, color = cs.secondaryContainer) {
                Text(targetName, Modifier.padding(horizontal = 10.dp, vertical = 4.dp), style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        when (s.kind) {
            Source.TEXT, Source.TIMER -> {
                val words = if (s.kind == Source.TIMER) Countdown.format(s.seconds) else s.text
                val fit = min(h.value * 0.7f, w.value / (max(words.length, 1) * 0.56f))
                Text(words, color = Color(s.color or (0xFF shl 24)), fontSize = fit.sp, maxLines = 1, softWrap = false)
            }
            Source.IMAGE -> {
                val ctx = LocalContext.current
                val bitmap by produceState<ImageBitmap?>(null, s.file) {
                    value = withContext(Dispatchers.IO) {
                        runCatching {
                            BitmapFactory.decodeFile(File(SceneMedia.dir(ctx), s.file).path, BitmapFactory.Options().apply { inSampleSize = 2 })?.asImageBitmap()
                        }.getOrNull()
                    }
                }
                bitmap?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
            }
            Source.CAPTURE, Source.CAMERA, Source.VIDEO -> if (!mirrored && !camera && !(s.kind == Source.CAPTURE && targetName.isNotEmpty())) Text(
                stringResource(sourceLabel(s.kind)),
                style = MaterialTheme.typography.labelSmall,
                color = cs.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun screenAspect(ctx: android.content.Context): Float {
    val m = DisplayMetrics()
    ctx.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(m)
    return m.widthPixels.toFloat() / m.heightPixels
}

/** The camera as it is now, for a scene that isn't on air yet. */
@Composable
private fun CameraPreview(front: Boolean, modifier: Modifier) {
    val ctx = LocalContext.current
    val camera = remember { SceneCamera(ctx, Handler(Looper.getMainLooper())) }
    var surface by remember { mutableStateOf<android.view.Surface?>(null) }
    DisposableEffect(camera) { onDispose { camera.close() } }
    LaunchedEffect(surface, front) { surface?.let { camera.open(front, it) } }
    LocalConfiguration.current.orientation
    val rotation by rememberUpdatedState(ctx.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).rotation * 90)
    fun TextureView.fit(w: Int, h: Int) {
        val f = CameraFit.of(w.toFloat(), h.toFloat(), rotation, SceneCamera.WIDTH, SceneCamera.HEIGHT)
        setTransform(
            Matrix().apply {
                setScale(f.scaleX, f.scaleY, w / 2f, h / 2f)
                postRotate(f.degrees, w / 2f, h / 2f)
            },
        )
    }
    AndroidView(
        factory = { c ->
            TextureView(c).apply {
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                        st.setDefaultBufferSize(SceneCamera.WIDTH, SceneCamera.HEIGHT)
                        surface = android.view.Surface(st)
                        fit(w, h)
                    }

                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = fit(w, h)

                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                        camera.close()
                        surface?.release()
                        surface = null
                        return true
                    }

                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                }
            }
        },
        modifier = modifier,
        update = { v -> if (v.width > 0) v.fit(v.width, v.height) },
    )
}

/** The output's shape. It is fixed once a recording starts: a file has one size. */
@Composable
private fun CanvasChoice(model: StudioModel, doc: Collection, enabled: Boolean) {
    val choices = listOf(
        Collection.CANVAS_DYNAMIC to R.string.canvas_dynamic,
        Collection.CANVAS_VERTICAL to R.string.canvas_vertical,
        Collection.CANVAS_HORIZONTAL to R.string.canvas_horizontal,
    )
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        choices.forEachIndexed { i, (c, label) ->
            SegmentedButton(
                doc.canvas == c,
                { model.edit { SceneEditor.setCanvas(it, c) } },
                SegmentedButtonDefaults.itemShape(i, choices.size),
                enabled = enabled,
                label = { Text(stringResource(label), maxLines = 1) },
            )
        }
    }
}

@Composable
private fun StatusRow(model: StudioModel, onAir: Boolean) {
    val cs = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().height(52.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (onAir) Box(Modifier.size(8.dp).clip(CircleShape).background(cs.error))
        Text(
            stringResource(if (onAir) R.string.on_air_status else R.string.not_on_air),
            style = MaterialTheme.typography.labelLarge,
            color = if (onAir) cs.error else cs.onSurfaceVariant,
        )
        Spacer(Modifier.weight(1f))
        if (model.canUndo) TextButton(onClick = model::undo) { Text(stringResource(R.string.undo)) }
        if (!onAir) {
            Button(
                onClick = { model.edit { SceneEditor.setLive(it, model.editId) } },
                colors = ButtonDefaults.buttonColors(containerColor = cs.error, contentColor = cs.onError),
            ) { Text(stringResource(R.string.go_live)) }
        }
    }
}

/** Tap opens a scene for editing, and never takes it on air. */
@Composable
private fun SceneStrip(model: StudioModel, doc: Collection, onNew: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (s in doc.scenes) {
            val editing = s.id == model.scene?.id
            Column(Modifier.width(112.dp).clickable { model.editId = s.id; model.selected = null }) {
                Box(
                    Modifier.fillMaxWidth().height(62.dp).clip(RoundedCornerShape(12.dp)).background(Color.Black)
                        .border(BorderStroke(if (editing) 2.dp else 1.dp, if (editing) cs.primary else cs.outlineVariant), RoundedCornerShape(12.dp)),
                ) {
                    for (l in s.layers) {
                        if (!l.visible) continue
                        val src = doc.source(l.sourceId) ?: continue
                        Box(
                            Modifier.offset(112.dp * l.x, 62.dp * l.y).size(112.dp * l.w, 62.dp * l.h).alpha(l.opacity)
                                .clip(layerShape(l, 112.dp, 62.dp))
                                .background(
                                    when (src.kind) {
                                        Source.COLOR -> Color(src.color or (0xFF shl 24))
                                        Source.TEXT, Source.TIMER -> Color(src.color or (0xFF shl 24)).copy(alpha = 0.6f)
                                        Source.CAPTURE -> cs.surfaceContainerHighest
                                        else -> cs.secondaryContainer
                                    },
                                ),
                        )
                    }
                    if (s.id == doc.liveId) {
                        Text(
                            stringResource(R.string.on_air),
                            Modifier.align(Alignment.TopEnd).padding(4.dp).clip(RoundedCornerShape(6.dp)).background(cs.errorContainer).padding(horizontal = 5.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = cs.onErrorContainer,
                        )
                    }
                }
                Text(
                    s.name,
                    Modifier.padding(top = 4.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (editing) cs.primary else cs.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Surface(onClick = onNew, shape = RoundedCornerShape(12.dp), color = cs.surfaceContainerHigh, modifier = Modifier.size(62.dp)) {
            Box(contentAlignment = Alignment.Center) { Icon(painterResource(R.drawable.ic_add), stringResource(R.string.new_scene)) }
        }
    }
}

@Composable
private fun ColumnScope.LayersTab(model: StudioModel, doc: Collection, scene: Scene, idle: Boolean, onAdd: () -> Unit, onReplace: () -> Unit) {
    for (l in scene.layers.asReversed()) {
        val src = doc.source(l.sourceId) ?: continue
        val selected = l.id == model.selected
        Surface(shape = RoundedCornerShape(16.dp), color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer) {
            Column {
                Row(
                    Modifier.fillMaxWidth().height(52.dp).clickable { model.selected = if (selected) null else l.id }.padding(start = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(doc.targetName.takeIf { src.kind == Source.CAPTURE && it.isNotEmpty() } ?: src.name.ifEmpty { stringResource(sourceLabel(src.kind)) }, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    IconButton(onClick = { model.edit { SceneEditor.setVisible(it, scene.id, l.id, !l.visible) } }) {
                        Icon(painterResource(if (l.visible) R.drawable.ic_visible else R.drawable.ic_hidden), stringResource(if (l.visible) R.string.hide_layer else R.string.show_layer))
                    }
                }
                if (selected) LayerDetails(model, doc, scene, l, src, idle, onReplace)
            }
        }
    }
    FilledTonalButton(onClick = onAdd, modifier = Modifier.fillMaxWidth().height(48.dp)) { Text(stringResource(R.string.add_source)) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LayerDetails(model: StudioModel, doc: Collection, scene: Scene, l: Layer, s: Source, idle: Boolean, onReplace: () -> Unit) {
    Column(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.opacity), style = MaterialTheme.typography.labelMedium)
            Slider(
                value = l.opacity,
                onValueChange = { v -> model.slide { SceneEditor.setOpacity(it, scene.id, l.id, v) } },
                onValueChangeFinished = model::endDrag,
                valueRange = 0.1f..1f,
                modifier = Modifier.weight(1f).padding(start = 12.dp),
            )
        }
        if (s.kind == Source.TEXT) {
            OutlinedTextField(
                value = s.text,
                onValueChange = { v -> model.edit { SceneEditor.updateSource(it, s.copy(text = v, name = v.take(24))) } },
                label = { Text(stringResource(R.string.text)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().typing(),
            )
        }
        if (s.kind == Source.TIMER) {
            Text(stringResource(R.string.timer_minutes) + " · " + Countdown.format(s.seconds), style = MaterialTheme.typography.labelMedium)
            Slider(
                value = s.seconds / 60f,
                onValueChange = { v -> model.slide { SceneEditor.updateSource(it, s.copy(seconds = v.roundToInt().coerceAtLeast(1) * 60)) } },
                onValueChangeFinished = model::endDrag,
                valueRange = 1f..30f,
            )
        }
        if (s.kind == Source.COLOR || s.kind == Source.TEXT || s.kind == Source.TIMER) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (c in if (s.kind == Source.COLOR) BACKGROUNDS else INKS) {
                    val on = s.color or (0xFF shl 24) == c
                    Box(
                        Modifier.size(44.dp).clickable { model.edit { SceneEditor.updateSource(it, s.copy(color = c)) } },
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            Modifier.size(30.dp).clip(CircleShape).background(Color(c))
                                .border(BorderStroke(if (on) 3.dp else 1.dp, if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant), CircleShape),
                        )
                    }
                }
            }
        }
        if (s.kind == Source.CAPTURE) CaptureChoice(model, doc, idle)
        if (s.kind == Source.CAMERA) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.front_camera), Modifier.weight(1f))
                Switch(s.front, { v -> model.edit { SceneEditor.updateSource(it, s.copy(front = v)) } })
            }
        }
        if (s.kind != Source.TEXT && s.kind != Source.TIMER && s.kind != Source.COLOR) {
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                listOf(Layer.SQUARE to R.string.shape_square, Layer.ROUNDED to R.string.shape_rounded, Layer.CIRCLE to R.string.shape_circle).forEachIndexed { i, (shape, label) ->
                    SegmentedButton(l.shape == shape, { model.edit { SceneEditor.setShape(it, scene.id, l.id, shape) } }, SegmentedButtonDefaults.itemShape(i, 3), label = { Text(stringResource(label), maxLines = 1) })
                }
            }
        }
        if (l.w < 1f || l.h < 1f) {
            OutlinedButton(onClick = { model.edit { SceneEditor.fill(it, scene.id, l.id) } }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.fill_canvas)) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            FilledTonalButton(onClick = onReplace, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.replace_source), maxLines = 1) }
            OutlinedButton(onClick = { model.edit { SceneEditor.reorder(it, scene.id, l.id, 1) } }) { Text(stringResource(R.string.move_up), maxLines = 1) }
        }
        TextButton(onClick = {
            model.edit { SceneEditor.removeLayer(it, scene.id, l.id) }
            model.selected = null
        }) { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) }
    }
}

@Composable
private fun AudioTab(model: StudioModel, doc: Collection, scene: Scene) {
    val ctx = LocalContext.current
    @Composable
    fun row(label: Int, on: Boolean, change: (SceneAudio, Boolean) -> SceneAudio) {
        Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainer) {
            Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(label), Modifier.weight(1f))
                Switch(on, { v -> model.edit { SceneEditor.setAudio(it, scene.id, change(scene.audio, v)) } })
            }
        }
    }
    row(R.string.microphone, scene.audio.mic) { a, v -> a.copy(mic = v) }
    row(R.string.game_sound, scene.audio.game) { a, v -> a.copy(game = v) }
    row(R.string.music, scene.audio.music) { a, v -> a.copy(music = v) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.music_file), Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
        Text(stringResource(if (doc.music.isEmpty()) R.string.none else R.string.music_chosen), style = MaterialTheme.typography.labelLarge)
        TextButton(onClick = {
            PickerActivity.pick(ctx, PickerActivity.KIND_AUDIO) { name -> if (name != null) model.edit { SceneEditor.setMusic(it, name) } }
        }) { Text(stringResource(R.string.choose_file)) }
    }
}

@Composable
private fun SceneTab(model: StudioModel, doc: Collection, scene: Scene, aspect: Float) {
    val onAir = scene.id == doc.liveId
    OutlinedTextField(
        value = scene.name,
        onValueChange = { v -> model.edit { SceneEditor.renameScene(it, scene.id, v) } },
        label = { Text(stringResource(R.string.name)) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth().typing(),
    )
    Text(stringResource(R.string.transition), style = MaterialTheme.typography.labelLarge)
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        listOf(Scene.CUT to R.string.cut, Scene.FADE to R.string.fade).forEachIndexed { i, (t, label) ->
            SegmentedButton(scene.transition == t, { model.edit { SceneEditor.setTransition(it, scene.id, t) } }, SegmentedButtonDefaults.itemShape(i, 2), label = { Text(stringResource(label)) })
        }
    }
    FilledTonalButton(onClick = {
        model.edit { SceneEditor.addScene(it, SceneStart.DUPLICATE, scene.id, aspect) }
        model.doc?.scenes?.lastOrNull()?.let { model.editId = it.id }
    }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.duplicate)) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { model.edit { SceneEditor.moveScene(it, scene.id, -1) } }, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.move_earlier), maxLines = 1) }
        OutlinedButton(onClick = { model.edit { SceneEditor.moveScene(it, scene.id, 1) } }, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.move_later), maxLines = 1) }
    }
    TextButton(
        onClick = {
            model.edit { SceneEditor.deleteScene(it, scene.id) }
            model.doc?.let { model.editId = it.liveId }
        },
        enabled = !onAir && doc.scenes.size > 1,
        modifier = Modifier.fillMaxWidth(),
    ) { Text(stringResource(if (onAir) R.string.on_air_no_delete else R.string.delete_scene)) }
}

/** Where to stream. The saved key is never shown: the engine does not give it back. */
@Composable
private fun StreamTab(client: RekamClient, state: RekamState) {
    var url by remember { mutableStateOf<String?>(null) }
    var key by remember { mutableStateOf("") }
    var kbps by remember { mutableStateOf(0) }
    var side by remember { mutableStateOf(0) }
    var fps by remember { mutableStateOf(0) }
    LaunchedEffect(state.streamUrl != null) {
        if (url == null && state.streamUrl != null) {
            url = state.streamUrl
            kbps = state.streamTargetKbps
            side = state.streamShortSide
            fps = state.streamFps
        }
    }
    OutlinedTextField(
        value = url ?: "",
        onValueChange = { url = it },
        label = { Text(stringResource(R.string.stream_url)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        modifier = Modifier.fillMaxWidth().typing(),
    )
    OutlinedTextField(
        value = key,
        onValueChange = { key = it },
        label = { Text(stringResource(R.string.stream_key)) },
        placeholder = { if (state.streamKeySet) Text(stringResource(R.string.stream_key_saved)) },
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        modifier = Modifier.fillMaxWidth().typing(),
    )
    Text(stringResource(R.string.stream_bitrate, kbps / 1000), style = MaterialTheme.typography.labelLarge)
    Slider(value = kbps / 1000f, onValueChange = { kbps = it.roundToInt() * 1000 }, valueRange = 1f..20f)
    Text(stringResource(R.string.resolution), style = MaterialTheme.typography.labelLarge)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (s in listOf(720, 1080, 1440)) FilterChip(side == s, { side = s }, { Text("${s}p") })
    }
    Text(stringResource(R.string.frame_rate), style = MaterialTheme.typography.labelLarge)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (f in listOf(30, 60)) FilterChip(fps == f, { fps = f }, { Text(stringResource(R.string.fps, f)) })
    }
    Button(
        onClick = {
            client.setStreamTarget(url ?: "", key.ifEmpty { null }, kbps, side, fps)
            key = ""
        },
        modifier = Modifier.fillMaxWidth(),
    ) { Text(stringResource(R.string.stream_save)) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SourceSheet(kind: Sheet, model: StudioModel, doc: Collection, scene: Scene, aspect: Float, idle: Boolean, onClose: () -> Unit) {
    val ctx = LocalContext.current
    var capturing by remember { mutableStateOf(false) }
    fun apply(source: Source) {
        val layerId = model.selected
        model.edit {
            if (kind == Sheet.REPLACE && layerId != null) SceneEditor.replaceSource(it, scene.id, layerId, source)
            else SceneEditor.addLayer(it, scene.id, source, aspect)
        }
        if (kind == Sheet.ADD) model.selected = model.scene?.layers?.lastOrNull()?.id
        onClose()
    }
    fun file(pickerKind: Int, kindOf: Int, label: Int) = PickerActivity.pick(ctx, pickerKind) { name ->
        if (name != null) apply(Source("", kindOf, ctx.getString(label), file = name)) else onClose()
    }
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.4f)).clickable(onClick = onClose), contentAlignment = Alignment.BottomCenter) {
        Surface(shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp), modifier = Modifier.fillMaxWidth().clickable(enabled = false) {}) {
        Column(Modifier.padding(16.dp).safeDrawingPadding(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                stringResource(when (kind) { Sheet.ADD -> R.string.add_source; Sheet.REPLACE -> R.string.replace_source; else -> R.string.new_scene }),
                style = MaterialTheme.typography.titleMedium,
            )
            if (capturing) {
                CaptureChoice(model, doc, idle)
                Button(onClick = { apply(Source("", Source.CAPTURE, ctx.getString(R.string.source_capture))) }, modifier = Modifier.fillMaxWidth().height(56.dp)) {
                    Text(stringResource(R.string.done))
                }
            } else FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (kind == Sheet.NEW_SCENE) {
                    fun start(s: SceneStart) {
                        model.edit { SceneEditor.addScene(it, s, scene.id, aspect) }
                        model.doc?.scenes?.lastOrNull()?.let { model.editId = it.id }
                        model.selected = null
                        onClose()
                    }
                    Choice(R.string.start_empty) { start(SceneStart.EMPTY) }
                    Choice(R.string.duplicate) { start(SceneStart.DUPLICATE) }
                    Choice(R.string.start_game_camera) { start(SceneStart.GAME_AND_CAMERA) }
                    Choice(R.string.start_soon) { start(SceneStart.STARTING_SOON) }
                    Choice(R.string.start_brb) { start(SceneStart.BE_RIGHT_BACK) }
                    Choice(R.string.start_ending) { start(SceneStart.ENDING) }
                } else {
                    val label = { id: Int -> ctx.getString(id) }
                    Choice(R.string.source_capture) { capturing = true }
                    Choice(R.string.source_camera) { apply(Source("", Source.CAMERA, label(R.string.source_camera))) }
                    Choice(R.string.source_image) { file(PickerActivity.KIND_IMAGE, Source.IMAGE, R.string.source_image) }
                    Choice(R.string.source_video) { file(PickerActivity.KIND_VIDEO, Source.VIDEO, R.string.source_video) }
                    Choice(R.string.source_text) { apply(Source("", Source.TEXT, label(R.string.source_text), text = label(R.string.source_text))) }
                    Choice(R.string.source_timer) { apply(Source("", Source.TIMER, label(R.string.source_timer))) }
                    Choice(R.string.source_color) { apply(Source("", Source.COLOR, label(R.string.source_color), color = BACKGROUNDS[0])) }
                }
            }
        }
        }
    }
}

@Composable
private fun CaptureChoice(model: StudioModel, doc: Collection, idle: Boolean) {
    val tasks = liveTasks(doc.target)
    CapturePicker(tasks, doc.target, doc.targetName, idle) { pkg, name -> model.edit { SceneEditor.setCaptureTarget(it, pkg, name) } }
}

@Composable
private fun Choice(label: Int, onClick: () -> Unit) {
    Surface(onClick = onClick, shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.width(104.dp).height(72.dp)) {
        Box(Modifier.padding(8.dp), contentAlignment = Alignment.Center) {
            Text(stringResource(label), style = MaterialTheme.typography.labelLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

private fun sourceLabel(kind: Int) = when (kind) {
    Source.CAPTURE -> R.string.source_capture
    Source.CAMERA -> R.string.source_camera
    Source.IMAGE -> R.string.source_image
    Source.VIDEO -> R.string.source_video
    Source.TEXT -> R.string.source_text
    Source.TIMER -> R.string.source_timer
    else -> R.string.source_color
}

/** Copies a picked file into scene storage; its new name, or null if it couldn't be read. */
private suspend fun importFile(ctx: android.content.Context, uri: Uri, ext: String): String? = withContext(Dispatchers.IO) {
    runCatching {
        val name = UUID.randomUUID().toString() + "." + ext
        ctx.contentResolver.openInputStream(uri)!!.use { input ->
            File(SceneMedia.dir(ctx), name).outputStream().use { input.copyTo(it) }
        }
        name
    }.getOrNull()
}

private const val SLOP = 8f
private val BACKGROUNDS = intArrayOf(0xFF26324A.toInt(), 0xFF3A2A3F.toInt(), 0xFF1E3B36.toInt(), 0xFF5B1A1A.toInt(), 0xFF000000.toInt()).toList()
private val INKS = intArrayOf(0xFFE3E2E6.toInt(), 0xFFFFD66B.toInt(), 0xFFA8C8FF.toInt(), 0xFFFFB4AB.toInt(), 0xFF000000.toInt()).toList()
