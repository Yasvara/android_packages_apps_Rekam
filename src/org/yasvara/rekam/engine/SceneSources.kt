/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.yasvara.rekam.engine

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.util.Log
import android.util.Range
import android.view.Surface
import java.io.File
import java.util.concurrent.Executor
import org.yasvara.rekam.core.scene.Collection

/** Where scene files live, inside Rekam's own storage: both processes share it. */
internal object SceneMedia {
    fun dir(context: Context) = File(context.filesDir, "scene-media").apply { mkdirs() }

    private var lastUsed: Set<String>? = null

    /** Deletes files [c] no longer names; nothing to do while the set of names stays the same. */
    fun collect(context: Context, c: Collection) {
        val used = c.sources.mapTo(HashSet()) { it.file } + c.music
        if (used == lastUsed) return
        lastUsed = used
        dir(context).listFiles()?.forEach { if (it.name !in used) it.delete() }
    }
}

/** The stored collection; the engine's copy is the only one. */
internal class SceneStore(context: Context) {
    private val prefs = context.getSharedPreferences("scenes", Context.MODE_PRIVATE)
    var current: Collection = Collection.decode(prefs.getString(KEY, null))
        private set
    var revision = 0
        private set

    /** Sanitizes [c] and keeps it; true if anything changed. */
    fun set(c: Collection): Boolean {
        val clean = c.sanitized()
        if (clean == current) return false
        current = clean
        revision++
        prefs.edit().putString(KEY, clean.encode()).apply()
        return true
    }

    private companion object {
        const val KEY = "collection"
    }
}

/** The camera of a scene, 720p30, into the compositor. A refused camera leaves its layer empty. */
internal class SceneCamera(context: Context, private val handler: Handler) {
    private val manager = context.getSystemService(CameraManager::class.java)
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var front: Boolean? = null
    private val executor = Executor { handler.post(it) }

    val open: Boolean get() = device != null

    @SuppressLint("MissingPermission")
    fun open(wantFront: Boolean, surface: Surface) {
        if (front == wantFront && device != null) return
        close()
        front = wantFront
        val facing = if (wantFront) CameraCharacteristics.LENS_FACING_FRONT else CameraCharacteristics.LENS_FACING_BACK
        val id = runCatching {
            manager.cameraIdList.firstOrNull { manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == facing }
        }.getOrNull()
        if (id == null) {
            Log.w(TAG, "no camera facing $facing")
            return
        }
        runCatching {
            manager.openCamera(id, executor, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    if (front != wantFront) {
                        d.close()
                        return
                    }
                    device = d
                    configure(d, surface)
                }

                override fun onDisconnected(d: CameraDevice) {
                    d.close()
                    if (device === d) device = null
                }

                override fun onError(d: CameraDevice, error: Int) {
                    Log.w(TAG, "camera error $error")
                    d.close()
                    if (device === d) device = null
                }
            })
        }.onFailure { Log.w(TAG, "camera refused", it) }
    }

    private fun configure(d: CameraDevice, surface: Surface) {
        runCatching {
            d.createCaptureSession(
                SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR, listOf(OutputConfiguration(surface)), executor,
                    object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) {
                            if (device !== d) return
                            session = s
                            val request = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                addTarget(surface)
                                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(FPS, FPS))
                            }.build()
                            runCatching { s.setRepeatingRequest(request, null, handler) }.onFailure { Log.w(TAG, "camera request", it) }
                        }

                        override fun onConfigureFailed(s: CameraCaptureSession) = Log.w(TAG, "camera session refused").let {}
                    },
                ),
            )
        }.onFailure { Log.w(TAG, "camera session", it) }
    }

    fun close() {
        front = null
        runCatching { session?.close() }
        session = null
        runCatching { device?.close() }
        device = null
    }

    companion object {
        private const val TAG = "Rekam"
        private const val FPS = 30
        const val WIDTH = 1280
        const val HEIGHT = 720
    }
}

/** A looping muted file into the compositor. */
internal class SceneVideo(file: File, surface: Surface) {
    private val player = MediaPlayer()

    init {
        runCatching {
            player.setDataSource(file.path)
            player.setSurface(surface)
            player.isLooping = true
            player.setVolume(0f, 0f)
            player.setOnPreparedListener { it.start() }
            player.prepareAsync()
        }.onFailure { Log.w("Rekam", "video source", it) }
    }

    fun release() = runCatching { player.release() }
}

/**
 * The scene's music. It plays out loud like any app: the audio graph captures it as Rekam's own
 * strip, which scene mutes leave alone.
 */
internal class SceneMusic {
    private var player: MediaPlayer? = null
    private var file: File? = null

    fun update(wanted: File?) {
        if (wanted == null || !wanted.exists()) {
            release()
            return
        }
        if (wanted == file && player != null) return
        release()
        file = wanted
        player = runCatching {
            MediaPlayer().apply {
                setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                setDataSource(wanted.path)
                isLooping = true
                setOnPreparedListener { it.start() }
                prepareAsync()
            }
        }.onFailure { Log.w("Rekam", "music", it) }.getOrNull()
    }

    fun release() {
        runCatching { player?.release() }
        player = null
        file = null
    }
}
