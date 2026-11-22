/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.yasvara.rekam.recovery

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import org.yasvara.rekam.engine.Storage
import org.yasvara.rekam.ui.Notifications

/**
 * After a reboot (crash, power loss, panic), repairs whatever was being recorded. Runs in the
 * engine's process, in the receiver itself: a background app may not start a service here.
 *
 * Disabled in the manifest by default so normal reboots never spawn `:engine`; armed only while
 * a recording is open and disarmed on clean stop or post-boot recovery.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val storage = Storage(context)
        if (storage.open().isEmpty()) {
            setEnabled(context, false)
            return
        }
        val pending = goAsync()
        Thread({
            try {
                val recovered = storage.recoverAll(live = null)
                if (recovered.isNotEmpty()) Notifications(context).recovered(recovered)
            } finally {
                setEnabled(context, false)
                pending.finish()
            }
        }, "rk-recover").start()
    }

    companion object {
        fun setEnabled(context: Context, enabled: Boolean) {
            val state = if (enabled) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
            runCatching {
                context.packageManager.setComponentEnabledSetting(
                    ComponentName(context, BootReceiver::class.java),
                    state,
                    PackageManager.DONT_KILL_APP,
                )
            }
        }
    }
}
