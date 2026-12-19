package com.proia.deliveryprint.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.proia.deliveryprint.config.ConfigStore

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            val cfg = ConfigStore(context).load()
            if (cfg.configured && cfg.autoStart && cfg.empresaId.isNotBlank()) {
                PrinterForegroundService.startService(context, PrinterForegroundService.ACTION_START)
            }
        }
    }
}
