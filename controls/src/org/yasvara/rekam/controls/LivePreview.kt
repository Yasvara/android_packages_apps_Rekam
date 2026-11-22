/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.yasvara.rekam.controls

import android.database.ContentObserver
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import android.view.SurfaceControl
import android.view.TextureView
import android.view.ViewRootImpl
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import org.yasvara.rekam.RekamState
import org.yasvara.rekam.client.RekamClient
import org.yasvara.rekam.core.InterfaceSettings

/** What is being recorded, live, whichever way the engine produces it; before that, the screen. */
@Composable
fun LivePreview(client: RekamClient, state: RekamState) {
    val cs = MaterialTheme.colorScheme
    val ctx = LocalContext.current
    val aspect = remember {
        val m = DisplayMetrics()
        ctx.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealMetrics(m)
        m.widthPixels.toFloat() / m.heightPixels
    }
    val look = InterfaceSettings.unpack(state.interfaceSettings)
    val size = if (aspect < 1f) {
        Modifier.height(PORTRAIT_HEIGHT[look.previewSize]).aspectRatio(aspect)
    } else {
        Modifier.fillMaxWidth(LANDSCAPE_WIDTH[look.previewSize]).aspectRatio(aspect)
    }
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Box(size.clip(RoundedCornerShape(20.dp)).background(cs.surfaceContainerHighest)) {
            ProgramView(client, Modifier.fillMaxSize())
            if (state.paused) {
                Text(
                    stringResource(R.string.paused),
                    Modifier.align(Alignment.Center).clip(RoundedCornerShape(12.dp)).background(cs.surfaceContainerHigh)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }
    }
}

private val PORTRAIT_HEIGHT = listOf(180.dp, 280.dp, 400.dp)
private val LANDSCAPE_WIDTH = listOf(0.6f, 0.8f, 1f)

/** A TextureView the engine draws the program into, so a panel can clip and slide it. */
@Composable
fun ProgramView(client: RekamClient, modifier: Modifier = Modifier) {
    AndroidView(
        modifier = modifier,
        factory = { c ->
            TextureView(c).apply {
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    private var surface: Surface? = null

                    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                        surface = Surface(texture).also { client.setPreview(it, width, height) }
                    }

                    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                        client.setPreview(null)
                        surface?.release()
                        surface = null
                        return true
                    }

                    // The buffer keeps its size and scales, so dragging a layer rebuilds nothing.
                    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {}

                    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {}
                }
            }
        },
    )
}

/**
 * Keeps the calling window off every capture, so a controller is in neither the file nor its own
 * preview. It stays on the panel: only virtual displays and screenshots skip the layer. The user can
 * turn this off, to show or mirror the controls.
 */
@Composable
fun HideFromCapture() {
    val view = LocalView.current
    val resolver = LocalContext.current.contentResolver
    fun hidden() = Settings.Global.getInt(resolver, InterfaceSettings.SHOW_IN_CAPTURE_SETTING, 0) == 0
    var hide by remember { mutableStateOf(hidden()) }
    DisposableEffect(resolver) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                hide = hidden()
            }
        }
        resolver.registerContentObserver(Settings.Global.getUriFor(InterfaceSettings.SHOW_IN_CAPTURE_SETTING), false, observer)
        onDispose { resolver.unregisterContentObserver(observer) }
    }
    DisposableEffect(view, hide) {
        val root: ViewRootImpl? = view.viewRootImpl
        val callback = root?.let {
            object : ViewRootImpl.SurfaceChangedCallback {
                override fun surfaceCreated(t: SurfaceControl.Transaction) { t.setSkipScreenshot(it.surfaceControl, hide) }
                override fun surfaceReplaced(t: SurfaceControl.Transaction) { t.setSkipScreenshot(it.surfaceControl, hide) }
                override fun surfaceDestroyed() {}
            }
        }
        if (root != null && callback != null) {
            root.addSurfaceChangedCallback(callback)
            if (root.surfaceControl.isValid) {
                SurfaceControl.Transaction().use { t -> t.setSkipScreenshot(root.surfaceControl, hide).apply() }
            }
        }
        onDispose { if (root != null && callback != null) root.removeSurfaceChangedCallback(callback) }
    }
}
