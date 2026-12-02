package io.github.ccch1mneyyy.dsh_app.mcp

import android.content.Context
import java.security.SecureRandom

data class McpConfig(
    val bindAddress: String,
    val port: Int,
    val authEnabled: Boolean,
    val token: String,
    val autoStart: Boolean,
    val publicBaseUrl: String = "",
    val tlsEnabled: Boolean = false,
    val tlsFormat: String = TLS_FORMAT_PEM,
    val tlsP12Password: String = "",
) {
    fun endpointUrl(hostOverride: String? = null): String {
        if (hostOverride == null && publicBaseUrl.isNotBlank()) {
            return "${publicBaseUrl.trimEnd('/')}/mcp"
        }
        val scheme = if (tlsEnabled) "https" else "http"
        val host = hostOverride ?: if (bindAddress == "0.0.0.0") "127.0.0.1" else bindAddress
        return "$scheme://$host:$port/mcp"
    }

    fun resolveBaseUrl(requestHost: String?, forwardedProto: String?, forwardedHost: String?): String {
        if (publicBaseUrl.isNotBlank()) return publicBaseUrl.trimEnd('/')
        val host = (forwardedHost ?: requestHost)?.substringBefore(',')?.trim()?.takeIf { it.isNotBlank() }
            ?: "127.0.0.1:$port"
        val proto = forwardedProto?.substringBefore(',')?.trim()?.lowercase()
            ?.takeIf { it == "http" || it == "https" }
            ?: if (tlsEnabled) "https" else if (isLocalHost(host)) "http" else "https"
        return "$proto://$host"
    }

    companion object {
        const val TLS_FORMAT_PEM = "pem"
        const val TLS_FORMAT_PKCS12 = "pkcs12"

        private const val PREFS = "phone_mcp_config"
        private const val K_BIND = "bind_address"
        private const val K_PORT = "port"
        private const val K_AUTH = "auth_enabled"
        private const val K_TOKEN = "token"
        private const val K_AUTO_START = "auto_start"
        private const val K_PUBLIC_BASE_URL = "public_base_url"
        private const val K_TLS_ENABLED = "tls_enabled"
        private const val K_TLS_FORMAT = "tls_format"
        private const val K_TLS_P12_PASSWORD = "tls_p12_password"

        private val random = SecureRandom()

        fun generateToken(): String {
            val bytes = ByteArray(16)
            random.nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }

        private fun normalizePublicBaseUrl(raw: String?): String {
            val trimmed = raw?.trim()?.trimEnd('/') ?: ""
            if (trimmed.isEmpty()) return ""
            return if (trimmed.endsWith("/mcp", ignoreCase = true)) {
                trimmed.dropLast(4).trimEnd('/')
            } else {
                trimmed
            }
        }

        private fun isLocalHost(hostHeader: String): Boolean {
            val bare = if (hostHeader.startsWith("[")) {
                hostHeader.substringAfter("[").substringBefore("]")
            } else {
                hostHeader.substringBefore(":")
            }.lowercase()
            if (bare == "localhost" || bare == "127.0.0.1" || bare == "::1") return true
            if (bare.startsWith("10.") || bare.startsWith("192.168.")) return true
            if (bare.startsWith("172.")) {
                val second = bare.removePrefix("172.").substringBefore('.').toIntOrNull()
                if (second != null && second in 16..31) return true
            }
            return false
        }

        private fun normalizeTlsFormat(raw: String?): String =
            if (raw == TLS_FORMAT_PKCS12) TLS_FORMAT_PKCS12 else TLS_FORMAT_PEM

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
            val publicBaseUrl = normalizePublicBaseUrl(prefs.getString(K_PUBLIC_BASE_URL, ""))
            val tlsEnabled = prefs.getBoolean(K_TLS_ENABLED, false)
            val tlsFormat = normalizeTlsFormat(prefs.getString(K_TLS_FORMAT, TLS_FORMAT_PEM))
            val tlsP12Password = prefs.getString(K_TLS_P12_PASSWORD, "") ?: ""
            return McpConfig(bind, port, auth, token, autoStart, publicBaseUrl, tlsEnabled, tlsFormat, tlsP12Password)
        }

        fun save(context: Context, config: McpConfig): McpConfig {
            val clean = config.copy(
                bindAddress = if (config.bindAddress == "0.0.0.0") "0.0.0.0" else "127.0.0.1",
                port = config.port.coerceIn(1024, 65535),
                token = config.token.trim().ifEmpty { generateToken() },
                publicBaseUrl = normalizePublicBaseUrl(config.publicBaseUrl),
                tlsFormat = normalizeTlsFormat(config.tlsFormat),
            )
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(K_BIND, clean.bindAddress)
                .putInt(K_PORT, clean.port)
                .putBoolean(K_AUTH, clean.authEnabled)
                .putString(K_TOKEN, clean.token)
                .putBoolean(K_AUTO_START, clean.autoStart)
                .putString(K_PUBLIC_BASE_URL, clean.publicBaseUrl)
                .putBoolean(K_TLS_ENABLED, clean.tlsEnabled)
                .putString(K_TLS_FORMAT, clean.tlsFormat)
                .putString(K_TLS_P12_PASSWORD, clean.tlsP12Password)
                .apply()
            return clean
        }

        fun regenerateToken(context: Context): McpConfig {
            val current = load(context)
            return save(context, current.copy(token = generateToken()))
        }
    }
}
