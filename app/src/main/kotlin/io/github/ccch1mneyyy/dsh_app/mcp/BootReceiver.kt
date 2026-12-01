package io.github.ccch1mneyyy.dsh_app.mcp

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        if (McpConfig.load(context).autoStart) {
            runCatching { McpForegroundService.start(context) }
        }
    }
}
