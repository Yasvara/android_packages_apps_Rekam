/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.yasvara.rekam.ui

import android.app.PendingIntent
import android.content.Intent
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.yasvara.rekam.RekamState
import org.yasvara.rekam.client.RekamClient
import org.yasvara.rekam.engine.RekamService
import org.yasvara.rekam.engine.ScreenCapture

/** Tap: record what the user chose, or stop. Long-press opens the controller. */
class RekamTileService : TileService() {
    private val scope = MainScope()
    private var client: RekamClient? = null
    private var job: Job? = null

    override fun onStartListening() {
        val c = RekamClient(this).also { it.connect() }
        client = c
        job = scope.launch { c.state.collect(::update) }
    }

    override fun onStopListening() {
        job?.cancel()
        client?.disconnect()
        client = null
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        val c = client
        scope.launch {
            val idle = c?.state?.value?.phase == RekamState.IDLE
            val target = if (idle) withContext(Dispatchers.IO) { c?.scenes()?.target }.orEmpty() else ""
            val missing = target.isNotEmpty() && withContext(Dispatchers.IO) { ScreenCapture.taskOf(target) < 0 }
            if (missing) {
                // Recording something else than was chosen would be worse than asking.
                startActivityAndCollapse(
                    PendingIntent.getActivity(this@RekamTileService, 0, Intent(this@RekamTileService, ControllerActivity::class.java), PendingIntent.FLAG_IMMUTABLE),
                )
            } else {
                startForegroundService(Intent(RekamService.ACTION_TOGGLE).setClass(this@RekamTileService, RekamService::class.java))
            }
        }
    }

    private fun update(s: RekamState) {
        val tile = qsTile ?: return
        tile.state = if (s.phase == RekamState.IDLE) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
        tile.updateTile()
    }
}
