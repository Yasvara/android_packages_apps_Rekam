/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.yasvara.rekam.controls

import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.yasvara.rekam.AudioSource
import org.yasvara.rekam.RecordRequest
import org.yasvara.rekam.RekamState
import org.yasvara.rekam.client.RekamClient
import org.yasvara.rekam.client.request
import org.yasvara.rekam.client.settings
import org.yasvara.rekam.core.InterfaceSettings
import org.yasvara.rekam.core.Settings
import org.yasvara.rekam.core.scene.Collection
import org.yasvara.rekam.core.scene.SceneEditor

/** What to record, chosen by the host; a null package is the entire screen. */
class RecordTarget(val packageName: String?, val taskId: Int = -1, val label: String? = null)

/**
 * Rekam's one controller, hosted by Rekam's panel and by the Pentas sidebar. Idle: what to record,
 * quality, scenes, the mixer. Recording: a live preview, pause, stop, scenes, the mixer. All state
 * is the engine's. It does not scroll: the host's container does. Only for a visible host: it runs
 * the preview and the meters while composed.
 *
 * [target] draws the host's own choice of what to record and reports it through its argument;
 * null means it is not valid yet. [onDone] closes the host. [onEdit] opens the scene editor.
 */
@Composable
fun RekamControls(
    client: RekamClient,
    target: @Composable (select: (RecordTarget?) -> Unit) -> Unit,
    onDone: () -> Unit,
    onEdit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by client.state.collectAsState()
    val recording = state.phase != RekamState.IDLE
    var settings by remember { mutableStateOf<Settings?>(null) }
    var chosen by remember { mutableStateOf<RecordTarget?>(RecordTarget(null)) }
    // The engine remembers the settings; they arrive with its first state.
    LaunchedEffect(state.last) {
        val last = state.last ?: return@LaunchedEffect
        if (settings == null) settings = last.settings()
    }
    DisposableEffect(client) {
        client.watchAudio(true)
        onDispose { client.watchAudio(false) }
    }
    val needles = rememberNeedles(client, live = state.sources.isNotEmpty(), slots = MIXER_SLOTS)
    val current = settings ?: Settings()

    val look = InterfaceSettings.unpack(state.interfaceSettings)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Header(state)
        if (look.storage) Storage(state)
        if (look.preview && state.phase != RekamState.STARTING && state.phase != RekamState.STOPPING) LivePreview(client, state)
        if (recording) {
            Running(client, state, onDone)
        } else {
            target { chosen = it }
        }
        StreamStatus(state)
        if (look.scenes) SceneTiles(client, state, onEdit)
        if (!recording) {
            Quality(current, state.planSummary) {
                settings = it
                client.setDefaults(it)
            }
        }
        if (look.mixer) {
            Label(stringResource(R.string.audio_mixer))
            Mixer(client, state, needles)
        }
        if (!recording) {
            StartButtons(client, state, current, chosen, onDone, onEdit)
        }
        Interface(look) { client.setInterface(it) }
        Spacer(Modifier.height(8.dp))
    }
}

private const val MIXER_SLOTS = 17

@Composable
private fun StartButtons(client: RekamClient, state: RekamState, s: Settings, chosen: RecordTarget?, onDone: () -> Unit, onEdit: () -> Unit) {
    fun request(stream: Boolean): RecordRequest {
        val mic = state.sources.any { it.kind == AudioSource.KIND_MIC && !it.muted } || state.last?.mic == true
        return s.request(chosen?.packageName, chosen?.taskId ?: -1, mic).also { it.stream = stream }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (state.streamKeySet && !state.streamUrl.isNullOrEmpty()) {
            FilledTonalButton(
                onClick = { client.start(request(true)); onDone() },
                enabled = chosen != null,
                modifier = Modifier.weight(1f).height(56.dp),
            ) { Text(stringResource(R.string.start_stream)) }
        } else {
            TextButton(onClick = onEdit, modifier = Modifier.weight(1f).height(56.dp)) { Text(stringResource(R.string.stream_set_up)) }
        }
        Button(
            onClick = { client.start(request(false)); onDone() },
            enabled = chosen != null,
            modifier = Modifier.weight(1f).height(56.dp),
        ) { Text(chosen?.label ?: stringResource(R.string.start), maxLines = 1, overflow = TextOverflow.Ellipsis) }
    }
}

/** Brand; while recording a dot (amber when paused), the recorded time and the file size. */
@Composable
private fun Header(state: RekamState) {
    val cs = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(painterResource(R.drawable.ic_rekam), null, Modifier.size(24.dp), tint = cs.primary)
        Spacer(Modifier.size(10.dp))
        Text(stringResource(R.string.app_name), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
        if (state.phase == RekamState.RECORDING) {
            var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
            LaunchedEffect(Unit) {
                while (true) {
                    now = SystemClock.elapsedRealtime()
                    delay(250)
                }
            }
            val recorded = if (state.paused) state.recordedMs else now - state.sinceMs
            val lit = state.paused || (now / 500) % 2 == 0L
            val dot = if (state.paused) AMBER else cs.error
            Box(Modifier.size(10.dp).clip(CircleShape).background(if (lit) dot else dot.copy(alpha = 0.35f)))
            Spacer(Modifier.size(8.dp))
            Text(
                "${DateUtils.formatElapsedTime(recorded / 1000)} · ${Formatter.formatShortFileSize(LocalContext.current, state.bytes)}",
                style = MaterialTheme.typography.labelLarge,
                color = cs.onSurfaceVariant,
            )
        }
    }
}

/** Free space as a bar, and how long it lasts: at the rate being written, or at the chosen quality. */
@Composable
private fun Storage(state: RekamState) {
    val cs = MaterialTheme.colorScheme
    val ctx = LocalContext.current
    var stat by remember { mutableStateOf(0L to 0L) }
    LaunchedEffect(state.phase) {
        while (true) {
            stat = withContext(Dispatchers.IO) { freeSpace() }
            delay(2000)
        }
    }
    val (free, total) = stat
    val bytesPerSecond = if (state.phase == RekamState.RECORDING && state.recordedMs > 2000) state.bytes * 1000 / state.recordedMs else state.planBytesPerSecond
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        LinearProgressIndicator(
            progress = { if (total > 0) 1f - free.toFloat() / total else 0f },
            modifier = Modifier.fillMaxWidth().height(6.dp),
            color = if (free < LOW_SPACE) cs.error else cs.primary,
            trackColor = cs.surfaceContainerHighest,
            strokeCap = StrokeCap.Round,
            gapSize = 0.dp,
            drawStopIndicator = {},
        )
        val left = if (bytesPerSecond > 0) DateUtils.formatElapsedTime(free / bytesPerSecond) else null
        Text(
            listOfNotNull(stringResource(R.string.storage_free, Formatter.formatShortFileSize(ctx, free)),
                left?.let { stringResource(R.string.storage_left, it) }).joinToString(" · "),
            style = MaterialTheme.typography.labelMedium,
            color = if (free < LOW_SPACE) cs.error else cs.onSurfaceVariant,
        )
    }
}

/** (free, total) bytes where recordings go. */
private fun freeSpace(): Pair<Long, Long> = runCatching {
    val s = StatFs(Environment.getExternalStorageDirectory().path)
    s.availableBytes to s.totalBytes
}.getOrDefault(0L to 0L)

@Composable
private fun Running(client: RekamClient, state: RekamState, onDone: () -> Unit) {
    val live = state.phase == RekamState.RECORDING
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        FilledTonalButton(onClick = { client.setPaused(!state.paused) }, enabled = live, modifier = Modifier.weight(1f).height(56.dp)) {
            Icon(painterResource(if (state.paused) R.drawable.ic_play else R.drawable.ic_pause), null, Modifier.size(20.dp))
            Spacer(Modifier.size(8.dp))
            Text(stringResource(if (state.paused) R.string.resume else R.string.pause))
        }
        Button(
            onClick = { client.stop(); onDone() },
            enabled = live,
            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
            modifier = Modifier.weight(1f).height(56.dp),
        ) {
            Icon(painterResource(R.drawable.ic_stop), null, Modifier.size(20.dp))
            Spacer(Modifier.size(8.dp))
            Text(stringResource(R.string.stop))
        }
    }
}

@Composable
private fun StreamStatus(state: RekamState) {
    val cs = MaterialTheme.colorScheme
    val text = when (state.streamPhase) {
        RekamState.STREAM_CONNECTING -> stringResource(R.string.stream_connecting)
        RekamState.STREAM_LIVE -> stringResource(R.string.stream_live, state.streamKbps)
        RekamState.STREAM_RECONNECTING -> stringResource(R.string.stream_reconnecting)
        RekamState.STREAM_FAILED -> stringResource(R.string.stream_failed, state.streamError ?: "")
        else -> return
    }
    val bad = state.streamPhase == RekamState.STREAM_FAILED
    Column {
        Text(text, style = MaterialTheme.typography.labelLarge, color = if (bad) cs.error else cs.primary)
        if (state.streamDropped > 0) {
            Text(stringResource(R.string.stream_dropped, state.streamDropped), style = MaterialTheme.typography.labelMedium, color = cs.onSurfaceVariant)
        }
    }
}

/** The user's scenes: a tap goes on air at once. A single scene needs no switcher. */
@Composable
private fun SceneTiles(client: RekamClient, state: RekamState, onEdit: () -> Unit) {
    var scenes by remember { mutableStateOf<Collection?>(null) }
    LaunchedEffect(state.sceneRevision, state.phase == RekamState.IDLE) {
        scenes = withContext(Dispatchers.IO) { client.scenes() }
    }
    val c = scenes
    val cs = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically) {
        Label(stringResource(R.string.scenes))
        Spacer(Modifier.weight(1f))
        TextButton(onClick = onEdit) { Text(stringResource(R.string.edit_scenes)) }
    }
    if (c == null || c.scenes.size < 2) return
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (s in c.scenes) {
            val live = s.id == state.liveScene
            Surface(
                onClick = {
                    val next = SceneEditor.setLive(c, s.id)
                    scenes = next
                    client.setScenes(next)
                },
                shape = RoundedCornerShape(16.dp),
                color = if (live) cs.errorContainer else cs.surfaceContainerHigh,
                modifier = Modifier.width(128.dp).height(64.dp),
            ) {
                Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.SpaceBetween) {
                    Text(
                        if (live) stringResource(R.string.on_air) else " ",
                        style = MaterialTheme.typography.labelSmall,
                        color = cs.onErrorContainer,
                    )
                    Text(
                        s.name,
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = if (live) cs.onErrorContainer else cs.onSurface,
                    )
                }
            }
        }
    }
}

/** Preset, frame rate and what they resolve to on this device; the rest behind Advanced. */
@Composable
private fun Quality(s: Settings, summary: String?, onChange: (Settings) -> Unit) {
    var advanced by remember { mutableStateOf(false) }
    Label(stringResource(R.string.quality))
    Chips(PRESETS.map { (p, l) -> p to stringResource(l) }.filter { it.first != Settings.PRESET_CUSTOM || s.preset == Settings.PRESET_CUSTOM }, s.preset) {
        onChange(s.withPreset(it))
    }
    Label(stringResource(R.string.frame_rate))
    Chips(
        Settings.FPS_CHOICES.map { it to if (it == Settings.FPS_DISPLAY) stringResource(R.string.fps_display) else stringResource(R.string.fps, it) },
        s.fps,
    ) { onChange(s.copy(fps = it)) }
    summary?.let { PlanChips(it) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.advanced), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        Switch(advanced, { advanced = it })
    }
    AnimatedVisibility(advanced) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            fun custom(c: Settings) = onChange(c.copy(preset = Settings.PRESET_CUSTOM))
            Label(stringResource(R.string.video_codec))
            Segments(listOf(Settings.VIDEO_HEVC to "HEVC", Settings.VIDEO_AVC to "AVC"), s.videoCodec) { custom(s.copy(videoCodec = it)) }
            Label(stringResource(R.string.rate_control))
            Segments(
                listOf(Settings.RC_VBR to stringResource(R.string.rc_vbr), Settings.RC_CBR to stringResource(R.string.rc_cbr),
                    Settings.RC_QUALITY to stringResource(R.string.rc_quality)),
                s.rateControl,
            ) { custom(s.copy(rateControl = it)) }
            Label(stringResource(R.string.resolution))
            Chips(Settings.SHORT_SIDES.map { it to if (it == 0) stringResource(R.string.native_resolution) else "${it}p" }, s.shortSide) {
                custom(s.copy(shortSide = it))
            }
            Label(stringResource(R.string.video_bitrate) + " · " +
                if (s.videoKbps == 0) stringResource(R.string.auto) else stringResource(R.string.mbps, s.videoKbps / 1000))
            Slider(
                value = s.videoKbps / 1000f,
                onValueChange = { custom(s.copy(videoKbps = it.roundToInt() * 1000)) },
                valueRange = 0f..(Settings.MAX_VIDEO_KBPS / 1000f),
            )
            Label(stringResource(R.string.keyframe_interval))
            Chips(Settings.KEYFRAME_MS.map { it to stringResource(R.string.seconds, (it / 1000f).toString().removeSuffix(".0")) }, s.keyframeMs) {
                custom(s.copy(keyframeMs = it))
            }
            Label(stringResource(R.string.audio_codec))
            Segments(listOf(Settings.AUDIO_AAC to "AAC", Settings.AUDIO_OPUS to "Opus", Settings.AUDIO_FLAC to "FLAC"), s.audioCodec) {
                custom(s.copy(audioCodec = it))
            }
            if (s.audioCodec != Settings.AUDIO_FLAC) {
                Label(stringResource(R.string.audio_bitrate))
                Chips(AUDIO_KBPS.map { it to stringResource(R.string.kbps, it) }, s.audioKbps) { custom(s.copy(audioKbps = it)) }
            }
        }
    }
}

/** What the quality resolves to on this device, one tonal chip per fact. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlanChips(summary: String) {
    val cs = MaterialTheme.colorScheme
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (fact in summary.split(" · ")) {
            Text(
                fact,
                Modifier.clip(RoundedCornerShape(12.dp)).background(cs.secondaryContainer).padding(horizontal = 12.dp, vertical = 6.dp),
                style = MaterialTheme.typography.labelLarge,
                color = cs.onSecondaryContainer,
            )
        }
    }
}

/** The controller as the user wants it: what the preview costs, and which sections show. */
@Composable
private fun Interface(look: InterfaceSettings, onChange: (InterfaceSettings) -> Unit) {
    var open by remember { mutableStateOf(false) }
    ShowInCapture(look, onChange)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.interface_settings), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
        Switch(open, { open = it })
    }
    AnimatedVisibility(open) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Toggle(R.string.preview, look.preview) { onChange(look.copy(preview = it)) }
            if (look.preview) {
                Label(stringResource(R.string.preview_rate))
                Chips(
                    InterfaceSettings.PREVIEW_FPS.map { it to if (it == InterfaceSettings.PREVIEW_DISPLAY) stringResource(R.string.fps_display) else stringResource(R.string.fps, it) },
                    look.previewFps,
                ) { onChange(look.copy(previewFps = it)) }
                Label(stringResource(R.string.preview_size))
                Segments(
                    listOf(
                        InterfaceSettings.SIZE_SMALL to stringResource(R.string.size_small),
                        InterfaceSettings.SIZE_MEDIUM to stringResource(R.string.size_medium),
                        InterfaceSettings.SIZE_LARGE to stringResource(R.string.size_large),
                    ),
                    look.previewSize,
                ) { onChange(look.copy(previewSize = it)) }
            }
            Toggle(R.string.show_storage, look.storage) { onChange(look.copy(storage = it)) }
            Toggle(R.string.scenes, look.scenes) { onChange(look.copy(scenes = it)) }
            Toggle(R.string.audio_mixer, look.mixer) { onChange(look.copy(mixer = it)) }
        }
    }
}

/** Off by default: the controls stay out of what they record. On to mirror or screenshot them. */
@Composable
fun ShowInCapture(look: InterfaceSettings, onChange: (InterfaceSettings) -> Unit) {
    Toggle(R.string.show_in_capture, look.showInCapture) { onChange(look.copy(showInCapture = it)) }
}

@Composable
private fun Toggle(label: Int, on: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(label), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(on, onChange)
    }
}

/**
 * One strip per source: Desktop Audio, each app that plays, Mic/Aux, and the master after the
 * limiter. Changes apply live and are remembered.
 */
@Composable
private fun Mixer(client: RekamClient, state: RekamState, needles: List<Needle>) {
    val ctx = LocalContext.current
    val volume = painterResource(R.drawable.ic_volume)
    val volumeOff = painterResource(R.drawable.ic_volume_off)
    val micOn = painterResource(R.drawable.ic_mic)
    val micOff = painterResource(R.drawable.ic_mic_off)
    Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            if (state.sources.isEmpty()) {
                Text(stringResource(R.string.starting_audio), Modifier.padding(vertical = 12.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            state.sources.forEachIndexed { i, src ->
                if (i > 0) HorizontalDivider(Modifier.padding(vertical = 4.dp), color = MaterialTheme.colorScheme.outlineVariant)
                val app = remember(src.packageName) {
                    src.packageName?.let { p ->
                        runCatching {
                            val ai = ctx.packageManager.getApplicationInfo(p, 0)
                            ctx.packageManager.getApplicationLabel(ai).toString() to
                                ctx.packageManager.getApplicationIcon(ai).toBitmap(96, 96).asImageBitmap()
                        }.getOrNull()
                    }
                }
                val isMic = src.kind == AudioSource.KIND_MIC
                ChannelStrip(
                    source = src,
                    name = when (src.kind) {
                        AudioSource.KIND_DESKTOP -> stringResource(R.string.desktop_audio)
                        AudioSource.KIND_MIC -> stringResource(R.string.mic_aux)
                        AudioSource.KIND_MASTER -> stringResource(R.string.master)
                        else -> app?.first ?: src.packageName ?: src.id
                    },
                    icon = app?.let { StripIcon.App(it.second) } ?: if (isMic) StripIcon.Symbol(micOn, micOff) else StripIcon.Symbol(volume, volumeOff),
                    mutedIcon = if (isMic) micOff else volumeOff,
                    unmutedIcon = if (isMic) micOn else volume,
                    needle = needles.getOrNull(src.slot),
                    onChange = client::setSource,
                    onMerge = if (src.kind == AudioSource.KIND_APP && src.packageName != state.target) {
                        { client.removeSource(src.id) }
                    } else null,
                    note = if (src.kind == AudioSource.KIND_MASTER) stringResource(R.string.limiter_note) else null,
                )
            }
            if (state.sources.isNotEmpty()) MeterScale()
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun <T> Chips(items: List<Pair<T, String>>, selected: T, onPick: (T) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((v, label) in items) FilterChip(selected = v == selected, onClick = { onPick(v) }, label = { Text(label) })
    }
}

@Composable
private fun <T> Segments(items: List<Pair<T, String>>, selected: T, onPick: (T) -> Unit) {
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        items.forEachIndexed { i, (v, label) ->
            SegmentedButton(v == selected, { onPick(v) }, SegmentedButtonDefaults.itemShape(i, items.size)) { Text(label, maxLines = 1) }
        }
    }
}

@Composable
private fun Label(text: String) {
    Text(text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 4.dp))
}

private val PRESETS = listOf(
    Settings.PRESET_BALANCED to R.string.preset_balanced,
    Settings.PRESET_QUALITY to R.string.preset_quality,
    Settings.PRESET_SMALL to R.string.preset_small,
    Settings.PRESET_EDITING to R.string.preset_editing,
    Settings.PRESET_CUSTOM to R.string.preset_custom,
)
private val AUDIO_KBPS = listOf(128, 192, 256, 320, 512)
private val AMBER = Color(0xFFF2B33D)
/** Below this the bar turns red. */
private const val LOW_SPACE = 2L shl 30
