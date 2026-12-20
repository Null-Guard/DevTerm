package com.example.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.UserManager
import com.example.data.BackgroundMode
import com.example.data.DebTermPreferencesRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        val isSupportedAction = action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && action == Intent.ACTION_LOCKED_BOOT_COMPLETED)
        if (!isSupportedAction) return

        // DataStore lives in credential-encrypted storage; wait for BOOT_COMPLETED if user is still locked
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val um = context.getSystemService(Context.USER_SERVICE) as? UserManager
            if (um != null && !um.isUserUnlocked) return
        }

        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val appCtx = context.applicationContext
                val repo = DebTermPreferencesRepository(appCtx)
                val prefs = runCatching { repo.preferencesFlow.first() }.getOrNull() ?: return@launch
                if (prefs.autoStartOnBoot && prefs.backgroundMode != BackgroundMode.OFF) {
                    runCatching { repo.recordBootTrigger(System.currentTimeMillis()) }
                    DebianBackgroundService.start(
                        context = appCtx,
                        mode = prefs.backgroundMode,
                        sessionCount = prefs.savedTabs.size.coerceAtLeast(1),
                        batteryThreshold = prefs.batteryStopThreshold,
                        wakeLockEnabled = prefs.wakeLockEnabled,
                        runStartupScript = true
                    )
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
