package io.github.ccch1mneyyy.dsh_app.shortcuts

import android.content.Context
import android.content.Intent
import io.github.ccch1mneyyy.dsh_app.MainActivity

object EntryActivity {
    fun openChat(context: Context, sessionId: String, host: String? = null): Intent =
        Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)

    fun openApp(context: Context): Intent =
        Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
}
