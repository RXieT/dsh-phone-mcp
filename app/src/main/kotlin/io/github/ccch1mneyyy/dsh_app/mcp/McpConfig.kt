package io.github.ccch1mneyyy.dsh_app.mcp

import android.content.Context
import java.security.SecureRandom

data class McpConfig(
    val bindAddress: String,
    val port: Int,
    val authEnabled: Boolean,
    val token: String,
    val autoStart: Boolean,
) {
    fun endpointUrl(hostOverride: String? = null): String {
        val host = hostOverride ?: if (bindAddress == "0.0.0.0") "127.0.0.1" else bindAddress
        return "http://$host:$port/mcp"
    }

    companion object {
        private const val PREFS = "phone_mcp_config"
        private const val K_BIND = "bind_address"
        private const val K_PORT = "port"
        private const val K_AUTH = "auth_enabled"
        private const val K_TOKEN = "token"
        private const val K_AUTO_START = "auto_start"

        private val random = SecureRandom()

        fun generateToken(): String {
            val bytes = ByteArray(16)
            random.nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }

        fun load(context: Context): McpConfig {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            var token = prefs.getString(K_TOKEN, null)?.takeIf { it.isNotBlank() }
            if (token == null) {
                token = generateToken()
                prefs.edit().putString(K_TOKEN, token).apply()
            }
            val bind = prefs.getString(K_BIND, "127.0.0.1")?.takeIf { it == "127.0.0.1" || it == "0.0.0.0" } ?: "127.0.0.1"
            val port = prefs.getInt(K_PORT, 8765).coerceIn(1024, 65535)
            val auth = prefs.getBoolean(K_AUTH, true)
            val autoStart = prefs.getBoolean(K_AUTO_START, false)
            return McpConfig(bind, port, auth, token, autoStart)
        }

        fun save(context: Context, config: McpConfig): McpConfig {
            val clean = config.copy(
                bindAddress = if (config.bindAddress == "0.0.0.0") "0.0.0.0" else "127.0.0.1",
                port = config.port.coerceIn(1024, 65535),
                token = config.token.trim().ifEmpty { generateToken() },
            )
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(K_BIND, clean.bindAddress)
                .putInt(K_PORT, clean.port)
                .putBoolean(K_AUTH, clean.authEnabled)
                .putString(K_TOKEN, clean.token)
                .putBoolean(K_AUTO_START, clean.autoStart)
                .apply()
            return clean
        }

        fun regenerateToken(context: Context): McpConfig {
            val current = load(context)
            return save(context, current.copy(token = generateToken()))
        }
    }
}
