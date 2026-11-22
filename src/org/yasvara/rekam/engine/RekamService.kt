/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.yasvara.rekam.engine

import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.VirtualDisplay
import android.net.Uri
import android.os.Binder
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Process
import android.os.RemoteCallbackList
import android.os.SharedMemory
import android.os.SystemClock
import android.system.OsConstants
import android.util.Log
import android.view.Surface
import org.yasvara.rekam.AudioSource
import org.yasvara.rekam.IRekam
import org.yasvara.rekam.IRekamCallback
import org.yasvara.rekam.RecordRequest
import org.yasvara.rekam.RekamState
import org.yasvara.rekam.client.RekamClient
import org.yasvara.rekam.client.settings
import org.yasvara.rekam.core.InterfaceSettings
import org.yasvara.rekam.core.MeterReader
import org.yasvara.rekam.core.scene.Canvas
import org.yasvara.rekam.core.scene.Collection
import org.yasvara.rekam.recovery.BootReceiver
import org.yasvara.rekam.ui.Notifications
import org.yasvara.rekam.ui.summary

/**
 * The engine (process `:engine`). Exists while recording, or while a client is bound; foreground
 * while recording. All session and graph work runs on `rk-ctl`.
 *
 * The audio graph runs while a recording needs it or a UI watches ([IRekam.watchAudio]); its
 * meters live in one shared page for the life of the process.
 */
class RekamService : Service() {
    private lateinit var ctl: Handler
    private lateinit var storage: Storage
    private lateinit var notifications: Notifications
    private lateinit var settings: MixerSettings
    private lateinit var sceneStore: SceneStore
    private val callbacks = RemoteCallbackList<IRekamCallback>()
    private val meters: SharedMemory = SharedMemory.create("rekam-meters", MeterReader.bytes(AudioGraph.SLOTS))
    private val page = meters.mapReadWrite().also { meters.setProtect(OsConstants.PROT_READ) }
    private var graph: AudioGraph? = null
    /** UIs that keep the graph running, by their client token. */
    private val watchers = HashMap<IBinder, IBinder.DeathRecipient>()
    private var session: Session? = null
    private var preview: Preview? = null
    private var idleMirror: VirtualDisplay? = null
    /** Set before a session is posted to `rk-ctl`, cleared when it ends: keeps the service alive. */
    @Volatile private var busy = false
    @Volatile private var state = RekamState()

    override fun onCreate() {
        super.onCreate()
        ctl = Handler(HandlerThread("rk-ctl").apply { start() }.looper)
        storage = Storage(this)
        notifications = Notifications(this)
        settings = MixerSettings(this)
        sceneStore = SceneStore(this)
        ctl.post {
            publish(RekamState())
            // A previous engine may have died mid-recording.
            recoverInterrupted()
        }
    }

    override fun onBind(intent: Intent): IBinder? = if (intent.action == RekamClient.ACTION_BIND) binder else null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            RekamClient.ACTION_START -> start(RekamClient.request(intent))
            RekamClient.ACTION_STOP -> stop()
            ACTION_TOGGLE -> if (!busy) start(RecordRequest().apply { useLast = true }) else stop()
            ACTION_PAUSE -> ctl.post { setPaused(true) }
            ACTION_RESUME -> ctl.post { setPaused(false) }
            ACTION_DELETE -> intent.data?.let { uri -> ctl.post { storage.discard(uri); notifications.cancelSaved() } }
        }
        ctl.post(::stopSelfIfIdle)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        ctl.post {
            clearPreview()
            session?.stop()
            graph?.stop()
            graph = null
        }
        ctl.looper.quitSafely()
        super.onDestroy()
    }

    private fun start(r: RecordRequest) {
        if (busy) return
        busy = true
        val request = settings.complete(r)
        val saved = if (r.useLast) sceneStore.current.target else null
        val pkg = Canvas.startTarget(r.packageName, saved)
        if (pkg != r.packageName) {
            request.packageName = pkg
            request.taskId = -1
        }
        val stream = if (r.stream) settings.streamTarget().takeIf { it.usable } else null
        // Foreground before any capture: a binder-started session promotes itself too.
        startForegroundService(Intent(this, RekamService::class.java))
        // Mic/Aux can be unmuted at any point of a recording: the microphone type is always held
        // when the permission is.
        val micAllowed = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val base = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
            if (micAllowed) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
        val first = notifications.recording(0L, false, 0L, request.packageName)
        // A scene can show the camera at any time. The system may refuse that type from here; the
        // recording goes on without it, and only a camera layer stays empty.
        val cameraAllowed = checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED &&
            runCatching { startForeground(Notifications.RECORDING, first, base or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA) }.isSuccess
        if (!cameraAllowed) startForeground(Notifications.RECORDING, first, base)
        val types = if (cameraAllowed) base or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else base
        ctl.post {
            if (session != null) return@post
            settings.setLast(request)
            publish(RekamState().apply { phase = RekamState.STARTING; target = request.packageName })
            val g = graph()
            g.setMicOpen(request.mic && micAllowed)
            val s = Session(this, request, g, storage, ctl, sceneStore.current, stream, { ctl.post { session?.let { publish(recordingState(it)) } } }, ::finished)
            session = s
            Engine.liveUri = null
            if (s.start()) {
                BootReceiver.setEnabled(this, true)
                Engine.liveUri = s.uri
                routePreview()
                publishTimer(s.sinceMs())
                publishCaptureRule()
                publish(recordingState(s))
                startForeground(Notifications.RECORDING, notifications.recording(s.sinceMs(), false, 0L, request.packageName), types)
                ctl.postAtTime(::tick, TICK_TOKEN, SystemClock.uptimeMillis() + TICK_MS)
            }
        }
    }

    private fun stop() = ctl.post {
        val s = session ?: return@post
        publish(recordingState(s).apply { phase = RekamState.STOPPING })
        s.stop()
    }

    private fun setPaused(paused: Boolean) {
        val s = session ?: return
        s.setPaused(paused)
        publishTimer(if (paused) -maxOf(s.recordedMs(), 1L) else s.sinceMs())
        publish(recordingState(s))
        notifications.update(notifications.recording(s.sinceMs(), s.paused, s.recordedMs(), s.target))
    }

    private fun finished(s: Session, uri: Uri?, error: String?, recordedMs: Long) {
        if (session !== s) return
        session = null
        busy = false
        routePreview()
        publishTimer(0L)
        publishCaptureRule()
        Engine.liveUri = null
        BootReceiver.setEnabled(this, false)
        ctl.removeCallbacksAndMessages(TICK_TOKEN)
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (error != null) Log.w(TAG, "session ended: $error")
        if (uri != null) notifications.saved(uri, recordedMs, s.plan, error != null)
        publish(RekamState().apply { lastUri = uri?.toString(); this.error = error })
        releaseGraphIfIdle()
        stopSelfIfIdle()
    }

    private fun tick() {
        val s = session ?: return
        if (s.failed()) {
            s.stop()
            return
        }
        publish(recordingState(s))
        ctl.postAtTime(::tick, TICK_TOKEN, SystemClock.uptimeMillis() + TICK_MS)
    }

    /**
     * Whether controls may show in captures. A recording of one app can't contain them, so they stay
     * visible to mirrors like scrcpy; otherwise only the user's setting lets them through.
     */
    private fun publishCaptureRule() {
        val show = settings.interfaceSettings().showInCapture || (session?.taskId ?: -1) >= 0
        runCatching { android.provider.Settings.Global.putInt(contentResolver, InterfaceSettings.SHOW_IN_CAPTURE_SETTING, if (show) 1 else 0) }
    }

    /** For the status bar's chip: a chronometer base, minus the frozen time while paused, or 0. */
    private fun publishTimer(value: Long) {
        runCatching { android.provider.Settings.Global.putLong(contentResolver, TIMER_SETTING, value) }.onFailure { Log.w(TAG, "timer", it) }
    }

    private fun recordingState(s: Session): RekamState {
        val st = s.stats()
        return RekamState().apply {
            phase = RekamState.RECORDING
            sinceMs = s.sinceMs()
            paused = s.paused
            recordedMs = s.recordedMs()
            bytes = st[0]
            durationUs = st[1]
            dropped = st[2]
            target = s.target
            taskId = s.taskId
            planWidth = s.outputWidth
            planHeight = s.outputHeight
            s.describeStream(this)
        }
    }

    private fun setPreview(token: IBinder, surface: Surface?, width: Int, height: Int) {
        clearPreview()
        if (surface == null) return
        val death = IBinder.DeathRecipient { ctl.post { if (preview?.token === token) clearPreview() } }
        if (runCatching { token.linkToDeath(death, 0) }.isFailure) return
        preview = Preview(token, death, surface, width, height)
        routePreview()
    }

    /** A preview shows the session's program; with none, the screen as it is. */
    private fun routePreview() {
        idleMirror?.release()
        idleMirror = null
        val p = preview ?: return
        val s = session
        val fps = settings.interfaceSettings().previewFps
        if (s != null) {
            s.setPreview(p.surface, p.width, p.height, fps)
        } else {
            idleMirror = runCatching { ScreenCapture.previewMirror(this, p.width, p.height, fps, p.surface) }
                .onFailure { Log.w(TAG, "preview", it) }.getOrNull()
        }
    }

    private fun clearPreview() {
        val p = preview ?: return
        preview = null
        idleMirror?.release()
        idleMirror = null
        session?.setPreview(null, 0, 0)
        runCatching { p.token.unlinkToDeath(p.death, 0) }
    }

    /** The running graph, started if needed. */
    private fun graph(): AudioGraph = graph ?: AudioGraph(this, settings, page, ctl, onSources = { publish(state) }, onError = ::graphError)
        .also {
            graph = it
            it.start()
        }

    private fun graphError(reason: String) = ctl.post {
        Log.w(TAG, "audio: $reason")
        // A lost source during a recording ends it the same way an encoder error does.
        session?.stop()
    }

    private fun releaseGraphIfIdle() {
        if (session != null || watchers.isNotEmpty()) return
        graph?.stop()
        graph = null
        publish(state)
    }

    private fun watch(token: IBinder, on: Boolean) {
        if (on) {
            if (token in watchers) return
            val death = IBinder.DeathRecipient { ctl.post { watch(token, false) } }
            if (runCatching { token.linkToDeath(death, 0) }.isFailure) return
            watchers[token] = death
            graph()
            publish(state)
        } else {
            val death = watchers.remove(token) ?: return
            runCatching { token.unlinkToDeath(death, 0) }
            releaseGraphIfIdle()
            stopSelfIfIdle()
        }
    }

    private fun recoverInterrupted() {
        val recovered = storage.recoverAll(live = Engine.liveUri)
        if (recovered.isNotEmpty()) notifications.recovered(recovered)
        stopSelfIfIdle()
    }

    private fun publish(s: RekamState) {
        s.sources = graph?.sources?.toTypedArray() ?: emptyArray()
        val last = settings.last()
        s.last = last
        runCatching { Caps.plan(this, last.settings(), sceneStore.current.canvas) }.getOrNull()?.let { plan ->
            s.planSummary = plan.summary(this)
            s.planBytesPerSecond = (plan.videoBps + plan.audioBps) / 8L
        }
        s.sceneRevision = sceneStore.revision
        s.liveScene = sceneStore.current.liveId
        val target = settings.streamTarget()
        s.streamUrl = target.url
        s.streamKeySet = target.key.isNotEmpty()
        s.streamTargetKbps = target.kbps
        s.streamShortSide = target.shortSide
        s.streamFps = target.fps
        s.interfaceSettings = settings.interfaceSettings().pack()
        state = s
        val n = callbacks.beginBroadcast()
        for (i in 0 until n) runCatching { callbacks.getBroadcastItem(i).onState(s) }
        callbacks.finishBroadcast()
    }

    private fun stopSelfIfIdle() {
        if (!busy && callbacks.registeredCallbackCount == 0 && watchers.isEmpty()) stopSelf()
    }

    private val binder = object : IRekam.Stub() {
        private fun enforce() {
            if (Binder.getCallingUid() == Process.myUid()) return
            if (checkCallingPermission(RekamClient.PERMISSION) != PackageManager.PERMISSION_GRANTED) {
                throw SecurityException("requires ${RekamClient.PERMISSION}")
            }
        }

        override fun getState(): RekamState { enforce(); return this@RekamService.state }
        override fun start(request: RecordRequest) { enforce(); this@RekamService.start(request) }
        override fun stop() { enforce(); this@RekamService.stop() }
        override fun registerCallback(cb: IRekamCallback) { enforce(); callbacks.register(cb) }
        override fun unregisterCallback(cb: IRekamCallback) { enforce(); callbacks.unregister(cb) }

        override fun meters(): SharedMemory {
            enforce()
            return meters
        }

        override fun watchAudio(token: IBinder, watching: Boolean) {
            enforce()
            ctl.post { watch(token, watching) }
        }

        override fun setSource(source: AudioSource) {
            enforce()
            ctl.post { graph?.setSource(source) ?: settings.save(source) }
        }

        override fun removeSource(id: String) {
            enforce()
            ctl.post { graph?.removeSource(id) }
        }

        override fun setPaused(paused: Boolean) {
            enforce()
            ctl.post { this@RekamService.setPaused(paused) }
        }

        override fun setDefaults(request: RecordRequest) {
            enforce()
            ctl.post {
                settings.setDefaults(request)
                publish(state)
            }
        }

        override fun setMic(open: Boolean) {
            enforce()
            ctl.post {
                graph?.setMicOpen(open) ?: settings.setMuted(AudioGraph.ID_MIC, !open)
                publish(state)
            }
        }

        override fun setPreview(token: IBinder, surface: Surface?, width: Int, height: Int) {
            enforce()
            ctl.post { this@RekamService.setPreview(token, surface, width, height) }
        }

        override fun getScenes(): String {
            enforce()
            return sceneStore.current.encode()
        }

        override fun setScenes(document: String) {
            enforce()
            ctl.post {
                if (sceneStore.set(Collection.decode(document))) {
                    session?.setScenes(sceneStore.current)
                    SceneMedia.collect(this@RekamService, sceneStore.current)
                    publish(state)
                }
            }
        }

        override fun setInterface(packed: Int) {
            enforce()
            ctl.post {
                val fps = settings.interfaceSettings().previewFps
                settings.setInterface(packed)
                publishCaptureRule()
                if (settings.interfaceSettings().previewFps != fps) routePreview()
                publish(state)
            }
        }

        override fun setStreamTarget(url: String, key: String?, kbps: Int, shortSide: Int, fps: Int) {
            enforce()
            ctl.post {
                settings.setStreamTarget(url, key, kbps, shortSide, fps)
                publish(state)
            }
        }
    }

    private class Preview(val token: IBinder, val death: IBinder.DeathRecipient, val surface: Surface, val width: Int, val height: Int)

    companion object {
        private const val TAG = "Rekam"
        const val ACTION_TOGGLE = "org.yasvara.rekam.TOGGLE"
        const val ACTION_PAUSE = "org.yasvara.rekam.PAUSE"
        const val ACTION_RESUME = "org.yasvara.rekam.RESUME"
        const val ACTION_DELETE = "org.yasvara.rekam.DELETE"
        private const val TICK_MS = 1000L
        private const val TIMER_SETTING = "rekam_timer"
        private val TICK_TOKEN = Any()
    }
}

/** Process-wide engine facts shared with the recovery job. */
internal object Engine {
    /** The file being written right now; recovery must leave it alone. */
    @Volatile var liveUri: Uri? = null
}
