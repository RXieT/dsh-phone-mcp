package io.github.ccch1mneyyy.dsh_app.runtime

import android.content.Context
import io.github.ccch1mneyyy.dsh_app.mcp.McpForegroundService

object DshService {
    fun updateNotification(context: Context) {
        McpForegroundService.updateNotification(context)
    }
}
