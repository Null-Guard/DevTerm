package com.example.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.example.data.BackgroundMode
import com.example.data.DebTermPreferencesRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) {
            return
        }
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val repo = DebTermPreferencesRepository(context.applicationContext)
                val prefs = repo.preferencesFlow.first()
                if (prefs.autoStartOnBoot && prefs.backgroundMode != BackgroundMode.OFF) {
                    DebianBackgroundService.start(
                        context = context.applicationContext,
                        mode = prefs.backgroundMode,
                        sessionCount = prefs.savedTabs.size,
                        batteryThreshold = prefs.batteryStopThreshold
                    )
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
