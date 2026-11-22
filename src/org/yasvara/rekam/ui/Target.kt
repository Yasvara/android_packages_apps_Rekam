/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.yasvara.rekam.ui

import android.content.Intent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.yasvara.rekam.R
import org.yasvara.rekam.client.RekamClient
import org.yasvara.rekam.controls.RecordTarget
import org.yasvara.rekam.core.scene.Collection
import org.yasvara.rekam.core.scene.SceneEditor

/** The open apps; watched while the chosen [target] isn't one of them, so opening it shows up here. */
@Composable
internal fun liveTasks(target: String): List<AppTask> {
    val ctx = LocalContext.current
    var tasks by remember { mutableStateOf(openTasks(ctx)) }
    val missing = target.isNotEmpty() && tasks.none { it.pkg == target }
    LaunchedEffect(missing) {
        while (missing) {
            delay(WATCH_MS)
            tasks = withContext(Dispatchers.IO) { openTasks(ctx) }
        }
    }
    return tasks
}

/** Entire screen, or an app from its live thumbnail. [enabled] is false while recording: a capture keeps its target. */
@Composable
internal fun CapturePicker(tasks: List<AppTask>, target: String, targetName: String, enabled: Boolean, onPick: (pkg: String, name: String) -> Unit) {
    val ctx = LocalContext.current
    var single by remember { mutableStateOf(target.isNotEmpty()) }
    LaunchedEffect(target) { if (target.isNotEmpty()) single = true }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            listOf(R.string.entire_screen, R.string.single_app).forEachIndexed { i, label ->
                SegmentedButton(
                    single == (i == 1),
                    {
                        single = i == 1
                        if (i == 0) onPick("", "") else if (target.isEmpty()) tasks.firstOrNull()?.let { onPick(it.pkg, it.label) }
                    },
                    SegmentedButtonDefaults.itemShape(i, 2),
                    enabled = enabled,
                ) { Text(stringResource(label), maxLines = 1) }
            }
        }
        if (!enabled) {
            Text(stringResource(R.string.target_locked), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        AnimatedVisibility(single && enabled) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (target.isNotEmpty() && tasks.none { it.pkg == target }) {
                    Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.tertiaryContainer) {
                        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                stringResource(R.string.target_not_open, targetName.ifEmpty { target }),
                                Modifier.weight(1f),
                                color = MaterialTheme.colorScheme.onTertiaryContainer,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            FilledTonalButton(onClick = {
                                ctx.packageManager.getLaunchIntentForPackage(target)?.let { intent ->
                                    runCatching { ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                                }
                            }) { Text(stringResource(R.string.target_open)) }
                        }
                    }
                }
                if (tasks.isEmpty()) {
                    Text(stringResource(R.string.no_apps), color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    TaskCarousel(tasks, tasks.firstOrNull { it.pkg == target }?.taskId ?: -1) { onPick(it.pkg, it.label) }
                }
            }
        }
    }
}

/**
 * Rekam's own choice of what to record, kept in the scene document so the panel, the Studio and the
 * tile all mean the same thing. Reports nothing to start with while the chosen app isn't open.
 */
@Composable
internal fun Target(client: RekamClient, select: (RecordTarget?) -> Unit) {
    val ctx = LocalContext.current
    var doc by remember { mutableStateOf<Collection?>(null) }
    LaunchedEffect(client) {
        while (doc == null) {
            doc = withContext(Dispatchers.IO) { client.scenes() }
            if (doc == null) delay(100)
        }
    }
    val c = doc ?: return
    val tasks = liveTasks(c.target)
    LaunchedEffect(c.target, tasks) {
        val task = tasks.firstOrNull { it.pkg == c.target }
        select(
            when {
                c.target.isEmpty() -> RecordTarget(null, label = ctx.getString(R.string.record_screen))
                task != null -> RecordTarget(task.pkg, task.taskId, ctx.getString(R.string.record_app, task.label))
                else -> null
            },
        )
    }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.record_what), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        CapturePicker(tasks, c.target, c.targetName, enabled = true) { pkg, name ->
            val n = SceneEditor.setCaptureTarget(c, pkg, name)
            doc = n
            client.setScenes(n)
        }
    }
}

private const val WATCH_MS = 1500L
