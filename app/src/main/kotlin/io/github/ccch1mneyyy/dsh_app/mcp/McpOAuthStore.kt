package io.github.ccch1mneyyy.dsh_app.mcp

import android.content.Context
import io.github.ccch1mneyyy.dsh_app.phone.Json
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

class McpOAuthStore private constructor(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val lock = Any()
    private val clients = LinkedHashMap<String, ClientRecord>()
    private val authCodes = LinkedHashMap<String, AuthCodeRecord>()
    private val tokens = LinkedHashMap<String, TokenRecord>()

    data class ClientRecord(
        val clientId: String,
        val clientSecret: String?,
        val clientName: String,
        val redirectUris: List<String>,
        val authMethod: String,
        val issuedAt: Long,
    )

    data class AuthCodeRecord(
        val code: String,
        val clientId: String,
        val redirectUri: String,
        val codeChallenge: String?,
        val codeChallengeMethod: String?,
        val resource: String?,
        val scope: String,
        val expiresAt: Long,
    )

    data class TokenRecord(
        val accessToken: String,
        val refreshToken: String,
        val clientId: String,
        val scope: String,
        val resource: String?,
        val expiresAt: Long,
    )

    sealed interface TokenResult {
        data class Ok(val payload: Map<String, Any?>) : TokenResult
        data class Err(val error: String, val description: String) : TokenResult
    }

    init {
        loadLocked()
    }

    fun registerClient(body: Map<*, *>): Map<String, Any?> {
        val rawRedirects = (body["redirect_uris"] as? List<*>)
            ?.mapNotNull { (it as? String)?.trim()?.takeIf { uri -> uri.isNotEmpty() } }
            ?: emptyList()
        // RFC 7591 Section 2 defaults token_endpoint_auth_method to "client_secret_basic".
        val authMethod = (body["token_endpoint_auth_method"] as? String)?.trim()
            ?.takeIf { it in setOf("none", "client_secret_post", "client_secret_basic") }
            ?: "client_secret_basic"
        val clientName = (body["client_name"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: "MCP Client"
        val scope = (body["scope"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: "mcp:tools offline_access"
        val clientId = "mcp_${randomHex(16)}"
        val clientSecret = if (authMethod == "none") null else randomHex(24)
        val issuedAt = System.currentTimeMillis() / 1000L

        val rec = ClientRecord(clientId, clientSecret, clientName, rawRedirects, authMethod, issuedAt)
        synchronized(lock) {
            clients[clientId] = rec
            while (clients.size > 64) {
                val oldest = clients.keys.firstOrNull() ?: break
                clients.remove(oldest)
            }
            saveLocked()
        }

        return linkedMapOf<String, Any?>(
            "client_id" to clientId,
            "client_id_issued_at" to issuedAt,
            "client_name" to clientName,
            "redirect_uris" to rawRedirects,
            "grant_types" to listOf("authorization_code", "refresh_token"),
            "response_types" to listOf("code"),
            "token_endpoint_auth_method" to authMethod,
            "scope" to scope,
        ).apply {
            if (clientSecret != null) {
                put("client_secret", clientSecret)
                put("client_secret_expires_at", 0)
            }
        }
    }

    fun validateAuthorizeClient(clientId: String, redirectUri: String): String? {
        if (!isValidRedirectUri(redirectUri)) return null
        if (clientId == STATIC_CLIENT_ID) return "Phone MCP Static Client"
        val registered = synchronized(lock) { clients[clientId] }
        if (registered != null) {
            if (registered.redirectUris.isNotEmpty() && redirectUri !in registered.redirectUris) {
                return null
            }
            return registered.clientName
        }
        // Support Client ID Metadata Documents (CIMD) where client_id is an https URL.
        if (clientId.startsWith("https://", ignoreCase = true) && clientId.length <= 1024) {
            return clientId.removePrefix("https://").substringBefore('/')
        }
        return null
    }

    fun issueAuthCode(
        clientId: String,
        redirectUri: String,
        codeChallenge: String?,
        codeChallengeMethod: String?,
        resource: String?,
        scope: String?,
    ): String {
        val code = randomHex(24)
        val cleanScope = scope?.trim()?.takeIf { it.isNotEmpty() } ?: "mcp:tools"
        val now = System.currentTimeMillis()
        val record = AuthCodeRecord(
            code = code,
            clientId = clientId,
            redirectUri = redirectUri,
            codeChallenge = codeChallenge?.trim()?.takeIf { it.isNotEmpty() },
            codeChallengeMethod = codeChallengeMethod?.trim()?.takeIf { it.isNotEmpty() },
            resource = resource?.takeIf { it.isNotBlank() },
            scope = cleanScope,
            expiresAt = now + AUTH_CODE_TTL_MS,
        )
        synchronized(lock) {
            pruneAuthCodesLocked(now)
            authCodes[code] = record
        }
        return code
    }

    fun exchangeCode(
        code: String,
        clientId: String?,
        redirectUri: String?,
        codeVerifier: String?,
        clientSecret: String?,
        resource: String?,
        staticSecret: String?,
    ): TokenResult {
        val now = System.currentTimeMillis()
        val record = synchronized(lock) {
            pruneAuthCodesLocked(now)
            authCodes.remove(code)
        } ?: return TokenResult.Err("invalid_grant", "Authorization code is invalid or expired")

        if (record.expiresAt < now) {
            return TokenResult.Err("invalid_grant", "Authorization code expired")
        }
        if (clientId != null && clientId != record.clientId) {
            return TokenResult.Err("invalid_grant", "client_id mismatch")
        }
        if (redirectUri != null && redirectUri != record.redirectUri) {
            return TokenResult.Err("invalid_grant", "redirect_uri mismatch")
        }

        val expectedSecret = when {
            record.clientId == STATIC_CLIENT_ID -> staticSecret?.takeIf { it.isNotEmpty() }
            else -> synchronized(lock) { clients[record.clientId]?.clientSecret }
        }
        if (expectedSecret != null) {
            if (clientSecret == null || !constTimeEquals(clientSecret, expectedSecret)) {
                return TokenResult.Err("invalid_client", "Invalid client_secret")
            }
        }

        if (record.codeChallenge != null) {
            if (codeVerifier.isNullOrBlank()) {
                return TokenResult.Err("invalid_grant", "Missing PKCE code_verifier")
            }
            val method = record.codeChallengeMethod ?: "S256"
            val pkceOk = when {
                method.equals("S256", ignoreCase = true) -> verifyPkceS256(codeVerifier, record.codeChallenge)
                method.equals("plain", ignoreCase = true) -> constTimeEquals(codeVerifier, record.codeChallenge)
                else -> false
            }
            if (!pkceOk) {
                return TokenResult.Err("invalid_grant", "Invalid PKCE code_verifier")
            }
        }

        val effectiveResource = resource?.takeIf { it.isNotBlank() } ?: record.resource
        return issueTokens(record.clientId, record.scope, effectiveResource)
    }

    fun refreshAccessToken(
        refreshToken: String,
        clientId: String?,
        clientSecret: String?,
        staticSecret: String?,
    ): TokenResult {
        val now = System.currentTimeMillis()
        val old = synchronized(lock) {
            pruneExpiredTokensLocked(now)
            val found = tokens.values.firstOrNull { constTimeEquals(it.refreshToken, refreshToken) } ?: return@synchronized null
            if (clientId != null && clientId != found.clientId) return@synchronized null
            val expectedSecret = when {
                found.clientId == STATIC_CLIENT_ID -> staticSecret?.takeIf { it.isNotEmpty() }
                else -> clients[found.clientId]?.clientSecret
            }
            if (expectedSecret != null) {
                if (clientSecret == null || !constTimeEquals(clientSecret, expectedSecret)) {
                    return@synchronized TokenRecord("", "", "__bad_secret__", "", null, 0L)
                }
            }
            tokens.remove(found.accessToken)
            saveLocked()
            found
        } ?: return TokenResult.Err("invalid_grant", "Refresh token is invalid")

        if (old.clientId == "__bad_secret__") {
            return TokenResult.Err("invalid_client", "Invalid client_secret")
        }
        return issueTokens(old.clientId, old.scope, old.resource)
    }

    fun isValidAccessToken(candidate: String): Boolean {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            var removed = false
            val it = tokens.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                if (entry.value.expiresAt < now) {
                    it.remove()
                    removed = true
                }
            }
            if (removed) saveLocked()
            return tokens.values.any { constTimeEquals(it.accessToken, candidate) }
        }
    }

    fun clientCount(): Int = synchronized(lock) { clients.size }

    fun tokenCount(): Int = synchronized(lock) {
        pruneExpiredTokensLocked(System.currentTimeMillis())
        tokens.size
    }

    fun revokeAll() {
        synchronized(lock) {
            clients.clear()
            authCodes.clear()
            tokens.clear()
            saveLocked()
        }
    }

    private fun issueTokens(clientId: String, scope: String, resource: String?): TokenResult {
        val now = System.currentTimeMillis()
        val access = "pmcp_at_${randomHex(24)}"
        val refresh = "pmcp_rt_${randomHex(24)}"
        val rec = TokenRecord(
            accessToken = access,
            refreshToken = refresh,
            clientId = clientId,
            scope = scope,
            resource = resource,
            expiresAt = now + ACCESS_TOKEN_TTL_SEC * 1000L,
        )
        synchronized(lock) {
            pruneExpiredTokensLocked(now)
            tokens[access] = rec
            while (tokens.size > 64) {
                val oldest = tokens.keys.firstOrNull() ?: break
                tokens.remove(oldest)
            }
            saveLocked()
        }
        return TokenResult.Ok(
            linkedMapOf(
                "access_token" to access,
                "token_type" to "Bearer",
                "expires_in" to ACCESS_TOKEN_TTL_SEC,
                "refresh_token" to refresh,
                "scope" to scope,
            ),
        )
    }

    private fun pruneAuthCodesLocked(now: Long) {
        val it = authCodes.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value.expiresAt < now) it.remove()
        }
    }

    private fun pruneExpiredTokensLocked(now: Long) {
        val it = tokens.entries.iterator()
        var changed = false
        while (it.hasNext()) {
            if (it.next().value.expiresAt < now) {
                it.remove()
                changed = true
            }
        }
        if (changed) saveLocked()
    }

    private fun loadLocked() {
        val raw = prefs.getString(K_STATE, null) ?: return
        val root = runCatching { Json.parse(raw) as? Map<*, *> }.getOrNull() ?: return
        val now = System.currentTimeMillis()
        (root["clients"] as? List<*>)?.forEach { item ->
            val m = item as? Map<*, *> ?: return@forEach
            val id = m["clientId"] as? String ?: return@forEach
            val name = m["clientName"] as? String ?: "MCP Client"
            val authMethod = m["authMethod"] as? String ?: "none"
            val secret = m["clientSecret"] as? String
            val issuedAt = (m["issuedAt"] as? Number)?.toLong() ?: 0L
            val redirects = (m["redirectUris"] as? List<*>)?.mapNotNull { it as? String } ?: emptyList()
            clients[id] = ClientRecord(id, secret, name, redirects, authMethod, issuedAt)
        }
        (root["tokens"] as? List<*>)?.forEach { item ->
            val m = item as? Map<*, *> ?: return@forEach
            val access = m["accessToken"] as? String ?: return@forEach
            val refresh = m["refreshToken"] as? String ?: return@forEach
            val clientId = m["clientId"] as? String ?: return@forEach
            val scope = m["scope"] as? String ?: "mcp:tools"
            val resource = m["resource"] as? String
            val expiresAt = (m["expiresAt"] as? Number)?.toLong() ?: 0L
            if (expiresAt >= now) {
                tokens[access] = TokenRecord(access, refresh, clientId, scope, resource, expiresAt)
            }
        }
    }

    private fun saveLocked() {
        val clientList = clients.values.map {
            linkedMapOf(
                "clientId" to it.clientId,
                "clientSecret" to it.clientSecret,
                "clientName" to it.clientName,
                "redirectUris" to it.redirectUris,
                "authMethod" to it.authMethod,
                "issuedAt" to it.issuedAt,
            )
        }
        val tokenList = tokens.values.map {
            linkedMapOf(
                "accessToken" to it.accessToken,
                "refreshToken" to it.refreshToken,
                "clientId" to it.clientId,
                "scope" to it.scope,
                "resource" to it.resource,
                "expiresAt" to it.expiresAt,
            )
        }
        val json = Json.write(mapOf("clients" to clientList, "tokens" to tokenList))
        prefs.edit().putString(K_STATE, json).apply()
    }

    companion object {
        const val STATIC_CLIENT_ID = "phone-mcp"
        private const val PREFS = "phone_mcp_oauth"
        private const val K_STATE = "state_v1"
        private const val AUTH_CODE_TTL_MS = 5 * 60_000L
        private const val ACCESS_TOKEN_TTL_SEC = 30L * 24L * 3600L

        private val random = SecureRandom()

        @Volatile private var instance: McpOAuthStore? = null

        fun get(context: Context): McpOAuthStore =
            instance ?: synchronized(this) {
                instance ?: McpOAuthStore(context.applicationContext).also { instance = it }
            }

        private fun randomHex(bytes: Int): String {
            val b = ByteArray(bytes)
            random.nextBytes(b)
            return b.joinToString("") { "%02x".format(it) }
        }

        private fun constTimeEquals(a: String, b: String): Boolean =
            MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

        private fun verifyPkceS256(verifier: String, expectedChallenge: String): Boolean {
            if (verifier.length !in 43..128) return false
            val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
            val actual = Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
            return constTimeEquals(actual, expectedChallenge)
        }

        private fun isValidRedirectUri(uri: String): Boolean =
            uri.startsWith("https://", ignoreCase = true) ||
                uri.startsWith("http://localhost", ignoreCase = true) ||
                uri.startsWith("http://127.0.0.1", ignoreCase = true) ||
                uri.startsWith("http://[::1]", ignoreCase = true)
    }
}
