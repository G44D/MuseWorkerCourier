package com.museworkercourier.courier

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.museworkercourier.data.ActivityLogger
import com.museworkercourier.data.AppConfig

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == "android.intent.action.QUICKBOOT_POWERON" ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            val config = AppConfig(context)
            if (config.isWorkerEnabled && config.botToken.isNotBlank()) {
                ActivityLogger.log("Auto-start setelah boot ($action): memulai CourierForegroundService.")
                CourierForegroundService.startServiceFromBoot(context)
            }
        }
    }
}
