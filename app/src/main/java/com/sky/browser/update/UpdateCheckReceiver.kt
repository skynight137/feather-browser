package com.sky.browser.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Periodic auto-update check (daily inexact alarm) and boot
 * reschedule. The check runs only when auto-check is enabled;
 * a newer build on the chosen channel posts a notification.
 */
class UpdateCheckReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        UpdateSettings.init(context)
        when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED -> {
                UpdateManager.schedulePeriodicCheck(context)
            }
            ACTION_CHECK -> {
                if (UpdateSettings.autoCheck.value) {
                    UpdateManager.checkNow(context, notify = true)
                }
                // setInexactRepeating keeps firing; re-arm anyway so a
                // source/auto-check change is reflected.
                UpdateManager.schedulePeriodicCheck(context)
            }
        }
    }

    companion object {
        const val ACTION_CHECK = "com.sky.browser.action.UPDATE_CHECK"
    }
}
