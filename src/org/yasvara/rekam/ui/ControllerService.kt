/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.yasvara.rekam.ui

import android.app.Activity
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.os.Bundle
import android.os.IBinder
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import org.yasvara.rekam.client.RekamClient
import org.yasvara.rekam.controls.HideFromCapture
import org.yasvara.rekam.controls.OverlayOwner
import org.yasvara.rekam.controls.RecordTarget
import org.yasvara.rekam.controls.RekamControls

/**
 * Rekam's panel as an overlay window that never takes focus: the app below stays resumed, so a game
 * keeps running beside it. From the bottom in portrait, from the right edge in landscape. A touch
 * outside or a drag closes it.
 */
class ControllerService : Service() {
    private var view: ComposeView? = null
    private lateinit var client: RekamClient
    private lateinit var wm: WindowManager
    private val closing = mutableIntStateOf(0)

    override fun onBind(intent: Intent): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WindowManager::class.java)
        // The microphone meter captures while this shows: pass that right on.
        client = RekamClient(this).also { it.connect(capabilities = true) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (view == null) show() else closing.intValue++
        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Its edge follows the rotation.
        if (view != null) {
            remove()
            show()
        }
    }

    override fun onDestroy() {
        remove()
        client.disconnect()
        super.onDestroy()
    }

    private fun show() {
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val widthPx = if (landscape) panelWidthPx() else WindowManager.LayoutParams.MATCH_PARENT
        val params = WindowManager.LayoutParams(
            widthPx,
            if (landscape) WindowManager.LayoutParams.MATCH_PARENT else WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = if (landscape) Gravity.END or Gravity.TOP else Gravity.BOTTOM
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            // Opened by the user from the system's own controls: no "displaying over apps" notice.
            setSystemApplicationOverlay(true)
        }
        val owner = OverlayOwner()
        val compose = ComposeView(this).apply {
            setViewTreeLifecycleOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindowOrReleasedFromPool)
            setOnTouchListener { _, e ->
                if (e.action == MotionEvent.ACTION_OUTSIDE) closing.intValue++
                false
            }
            setContent {
                CompositionLocalProvider(LocalOnBackPressedDispatcherOwner provides owner) {
                    val ctx = this@ControllerService
                    val dark = (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
                    MaterialTheme(colorScheme = if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)) {
                        EdgePanel(landscape, closing.intValue, ::close) { PanelBody() }
                    }
                }
            }
        }
        wm.addView(compose, params)
        view = compose
    }

    @Composable
    private fun PanelBody() {
        HideFromCapture()
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
            RekamControls(
                client = client,
                target = { select -> Target(client, select) },
                onDone = ::close,
                onEdit = {
                    startService(Intent(this@ControllerService, StudioService::class.java))
                    close()
                },
            )
        }
    }

    private fun close() {
        remove()
        stopSelf()
    }

    private fun remove() {
        view?.let { runCatching { wm.removeViewImmediate(it) } }
        view = null
    }

    private fun panelWidthPx(): Int {
        val d = resources.displayMetrics.density
        val half = resources.configuration.screenWidthDp / 2
        return (half.coerceIn(MIN_WIDTH_DP, MAX_WIDTH_DP) * d).toInt()
    }

    private companion object {
        const val MIN_WIDTH_DP = 360
        const val MAX_WIDTH_DP = 480
    }
}

/** For the QS long-press, which must name an activity: opens the panel and is gone. */
class ControllerActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startService(Intent(this, ControllerService::class.java))
        finish()
    }
}

/**
 * Slides in from its edge; drag it back to close. [closeRequests] asks it to slide away. The window
 * is only as big as the panel, so what is around it stays usable.
 */
@Composable
private fun EdgePanel(landscape: Boolean, closeRequests: Int, onClosed: () -> Unit, content: @Composable () -> Unit) {
    val scope = rememberCoroutineScope()
    val config = LocalConfiguration.current
    val density = LocalDensity.current
    val travel = with(density) { (if (landscape) config.screenWidthDp else config.screenHeightDp).dp.toPx() }
    val offset = remember { Animatable(travel) }
    val settle = spring<Float>(dampingRatio = 0.8f, stiffness = 380f)
    var seen by remember { mutableIntStateOf(closeRequests) }
    fun slideAway() {
        scope.launch {
            offset.animateTo(travel, spring(dampingRatio = 1f, stiffness = 1600f))
            onClosed()
        }
    }
    LaunchedEffect(Unit) { offset.animateTo(0f, settle) }
    LaunchedEffect(closeRequests) {
        if (closeRequests != seen) {
            seen = closeRequests
            slideAway()
        }
    }
    val shape = if (landscape) RoundedCornerShape(topStart = 28.dp, bottomStart = 28.dp) else RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    val drag = Modifier.draggable(
        rememberDraggableState { d -> scope.launch { offset.snapTo((offset.value + d).coerceAtLeast(0f)) } },
        if (landscape) Orientation.Horizontal else Orientation.Vertical,
        onDragStopped = { v ->
            if (offset.value > DISMISS_PX * density.density || v > FLING) slideAway() else scope.launch { offset.animateTo(0f, settle) }
        },
    )
    val size = if (landscape) Modifier.fillMaxWidth().fillMaxHeight() else Modifier.fillMaxWidth().heightIn(max = (config.screenHeightDp * MAX_HEIGHT).dp)
    Surface(
        modifier = size.offset { if (landscape) IntOffset(offset.value.roundToInt(), 0) else IntOffset(0, offset.value.roundToInt()) }.then(drag),
        shape = shape,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Box(Modifier.windowInsetsPadding(WindowInsets.safeDrawing).padding(top = 16.dp)) { content() }
    }
}

private const val DISMISS_PX = 96f
private const val FLING = 1000f
private const val MAX_HEIGHT = 0.88f
