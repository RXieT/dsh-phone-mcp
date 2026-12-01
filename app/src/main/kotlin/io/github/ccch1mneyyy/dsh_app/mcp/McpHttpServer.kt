package io.github.ccch1mneyyy.dsh_app.mcp

import android.util.Log
import io.github.ccch1mneyyy.dsh_app.phone.Json
import io.github.ccch1mneyyy.dsh_app.phone.McpServer
import io.github.ccch1mneyyy.dsh_app.phone.PhoneCaller
import io.github.ccch1mneyyy.dsh_app.phone.PhoneControl
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Pure-JDK HTTP/1.1 server implementing MCP Streamable HTTP (2025-11-25) and MCP OAuth 2.1
 * (RFC 9728 Protected Resource Metadata, RFC 8414 Authorization Server Metadata, RFC 7591 DCR, PKCE S256).
 */
class McpHttpServer(
    private val control: PhoneControl,
    private val config: McpConfig,
    private val oauth: McpOAuthStore,
    private val onStateChanged: () -> Unit = {},
) {
    private data class SessionEntry(val id: String, val protocolVersion: String, val createdAt: Long)

    @Volatile private var running = false
    private var socket: ServerSocket? = null
    private val sessions = ConcurrentHashMap<String, SessionEntry>()
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "phone-mcp-http").apply { isDaemon = true } }

    val listening: Boolean get() = running
    val localPort: Int get() = socket?.localPort ?: config.port
    val activeSessions: Int get() = sessions.size

    @Synchronized
    fun start() {
        stop()
        val addr = InetAddress.getByName(config.bindAddress)
        val serverSocket = ServerSocket(config.port, 32, addr)
        socket = serverSocket
        running = true
        Thread({
            while (running) {
                val client = try {
                    serverSocket.accept()
                } catch (_: Exception) {
                    break
                }
                pool.execute { handleClient(client) }
            }
        }, "phone-mcp-accept").apply { isDaemon = true }.start()
        onStateChanged()
        Log.i(TAG, "Listening on http://${config.bindAddress}:$localPort/mcp")
    }

    @Synchronized
    fun stop() {
        running = false
        val s = socket
        socket = null
        if (s != null) runCatching { s.close() }
        val existingIds = sessions.keys.toList()
        sessions.clear()
        for (sid in existingIds) {
            control.endMcpSession(sid)
        }
        onStateChanged()
    }

    private fun handleClient(client: Socket) {
        try {
            client.soTimeout = 30_000
            val input = BufferedInputStream(client.getInputStream())
            val output = client.getOutputStream()
            val req = readHttpRequest(input) ?: return
            client.soTimeout = 0
            route(req, output)
        } catch (_: HttpTooLargeException) {
            runCatching { writeJson(client.getOutputStream(), 413, "Payload Too Large", """{"error":"Payload too large"}""") }
        } catch (e: HttpBadRequestException) {
            runCatching { writeJson(client.getOutputStream(), 400, "Bad Request", Json.write(mapOf("error" to (e.message ?: "Bad request")))) }
        } catch (_: Exception) {
        } finally {
            runCatching { client.close() }
        }
    }

    private fun route(req: HttpRequest, out: OutputStream) {
        if (req.method == "OPTIONS") {
            writeResponse(out, 204, "No Content", ByteArray(0), null, emptyMap())
            return
        }

        val baseUrl = config.resolveBaseUrl(
            req.header("host"),
            req.header("x-forwarded-proto"),
            req.header("x-forwarded-host"),
        )

        if (req.path == "/health" && req.method == "GET") {
            val body = Json.write(
                linkedMapOf(
                    "ok" to true,
                    "server" to "phone-mcp",
                    "enabled" to control.isEnabled(),
                    "a11yConnected" to control.a11yEnabledInSettings(),
                    "activeSessions" to sessions.size,
                    "oauthTokens" to oauth.tokenCount(),
                ),
            )
            writeJson(out, 200, "OK", body)
            return
        }

        // OAuth 2.1 Discovery Endpoints (RFC 9728 & RFC 8414 / OIDC)
        if (req.method == "GET" && (req.path == "/.well-known/oauth-protected-resource" ||
                req.path == "/.well-known/oauth-protected-resource/mcp")
        ) {
            val metadata = linkedMapOf(
                "resource" to "$baseUrl/mcp",
                "authorization_servers" to listOf(baseUrl),
                "bearer_methods_supported" to listOf("header"),
                "scopes_supported" to listOf("mcp:tools"),
            )
            writeJson(out, 200, "OK", Json.write(metadata))
            return
        }

        if (req.method == "GET" && (req.path == "/.well-known/oauth-authorization-server" ||
                req.path == "/.well-known/oauth-authorization-server/mcp" ||
                req.path == "/.well-known/openid-configuration" ||
                req.path == "/.well-known/openid-configuration/mcp")
        ) {
            val metadata = linkedMapOf(
                "issuer" to baseUrl,
                "authorization_endpoint" to "$baseUrl/oauth/authorize",
                "token_endpoint" to "$baseUrl/oauth/token",
                "registration_endpoint" to "$baseUrl/oauth/register",
                "response_types_supported" to listOf("code"),
                "grant_types_supported" to listOf("authorization_code", "refresh_token"),
                "token_endpoint_auth_methods_supported" to listOf("none", "client_secret_post", "client_secret_basic"),
                "code_challenge_methods_supported" to listOf("S256"),
                "scopes_supported" to listOf("mcp:tools"),
                "client_id_metadata_document_supported" to true,
            )
            writeJson(out, 200, "OK", Json.write(metadata))
            return
        }

        // OAuth 2.1 Dynamic Client Registration (RFC 7591)
        if (req.path == "/oauth/register" && req.method == "POST") {
            handleOAuthRegister(req, out)
            return
        }

        // OAuth 2.1 Authorization Endpoint (GET form / POST consent)
        if (req.path == "/oauth/authorize" && (req.method == "GET" || req.method == "POST")) {
            handleOAuthAuthorize(req, out)
            return
        }

        // OAuth 2.1 Token Endpoint
        if (req.path == "/oauth/token" && req.method == "POST") {
            handleOAuthToken(req, out)
            return
        }

        if (req.path != "/mcp") {
            writeJson(out, 404, "Not Found", """{"error":"Not found"}""")
            return
        }

        if (req.method == "GET") {
            writeResponse(
                out,
                405,
                "Method Not Allowed",
                """{"error":"Use POST /mcp or DELETE /mcp"}""".toByteArray(Charsets.UTF_8),
                "application/json; charset=utf-8",
                mapOf("Allow" to "POST, DELETE, OPTIONS"),
            )
            return
        }

        if (!authorized(req)) {
            writeResponse(
                out,
                401,
                "Unauthorized",
                """{"error":"Unauthorized"}""".toByteArray(Charsets.UTF_8),
                "application/json; charset=utf-8",
                mapOf(
                    "WWW-Authenticate" to "Bearer realm=\"phone-mcp\", resource_metadata=\"$baseUrl/.well-known/oauth-protected-resource\"",
                ),
            )
            return
        }

        if (req.method == "DELETE") {
            val sid = req.header("mcp-session-id")
            if (sid.isNullOrBlank() || sessions.remove(sid) == null) {
                writeJson(out, 404, "Not Found", """{"error":"Session not found"}""")
                return
            }
            control.endMcpSession(sid)
            onStateChanged()
            writeJson(out, 200, "OK", """{"ok":true}""")
            return
        }

        if (req.method != "POST") {
            writeResponse(
                out,
                405,
                "Method Not Allowed",
                """{"error":"Method not allowed"}""".toByteArray(Charsets.UTF_8),
                "application/json; charset=utf-8",
                mapOf("Allow" to "POST, DELETE, OPTIONS"),
            )
            return
        }

        val bodyText = req.body.toString(Charsets.UTF_8).trim()
        if (bodyText.isEmpty()) {
            writeJson(out, 400, "Bad Request", McpServer.error(null, McpServer.INVALID_REQUEST, "Empty body"))
            return
        }

        val parsed = try {
            Json.parse(bodyText)
        } catch (_: Exception) {
            writeJson(out, 400, "Bad Request", McpServer.error(null, McpServer.PARSE_ERROR, "Parse error"))
            return
        }

        val items = when (parsed) {
            is Map<*, *> -> listOf(parsed)
            is List<*> -> parsed
            else -> {
                writeJson(out, 400, "Bad Request", McpServer.error(null, McpServer.INVALID_REQUEST, "Invalid Request"))
                return
            }
        }
        if (items.isEmpty()) {
            writeJson(out, 400, "Bad Request", McpServer.error(null, McpServer.INVALID_REQUEST, "Empty batch"))
            return
        }

        val incomingSid = req.header("mcp-session-id")?.takeIf { it.isNotBlank() }
        val isInit = items.size == 1 && (items[0] as? Map<*, *>)?.get("method") == "initialize"

        val sessionId: String?
        val extraHeaders = LinkedHashMap<String, String>()
        if (isInit) {
            val sid = UUID.randomUUID().toString()
            sessionId = sid
            val params = (items[0] as? Map<*, *>)?.get("params") as? Map<*, *>
            val reqVersion = params?.get("protocolVersion") as? String
            val proto = reqVersion?.takeIf { it in McpServer.KNOWN_VERSIONS } ?: McpServer.LATEST_VERSION
            sessions[sid] = SessionEntry(sid, proto, System.currentTimeMillis())
            extraHeaders["Mcp-Session-Id"] = sid
            extraHeaders["MCP-Protocol-Version"] = proto
            onStateChanged()
        } else if (incomingSid != null) {
            val entry = sessions[incomingSid]
            if (entry == null) {
                writeJson(
                    out,
                    404,
                    "Not Found",
                    McpServer.error(null, -32001, "Session not found; please re-initialize"),
                )
                return
            }
            sessionId = entry.id
            extraHeaders["Mcp-Session-Id"] = entry.id
            extraHeaders["MCP-Protocol-Version"] = entry.protocolVersion
        } else {
            sessionId = null
        }

        val replies = ArrayList<String>()
        for (item in items) {
            val line = Json.write(item)
            val reply = when (val d = control.mcpServer().dispatch(line)) {
                McpServer.Dispatch.None -> null
                is McpServer.Dispatch.Reply -> d.line
                is McpServer.Dispatch.Call -> {
                    val fallbackCaller = sessionId?.let {
                        PhoneCaller(
                            sessionId = it,
                            runId = it,
                            callId = UUID.randomUUID().toString(),
                            runLifecycle = 1,
                        )
                    }
                    control.executeMcpCall(d, fallbackCaller)
                }
                is McpServer.Dispatch.Skills -> McpServer.error(d.id, McpServer.METHOD_NOT_FOUND, "Method not found")
                is McpServer.Dispatch.RunEnd -> d.ack()
            }
            if (reply != null) replies += reply
        }

        if (replies.isEmpty()) {
            writeResponse(out, 202, "Accepted", ByteArray(0), null, extraHeaders)
            return
        }

        val payload = if (parsed is List<*>) "[${replies.joinToString(",")}]" else replies[0]
        val accept = req.header("accept").orEmpty().lowercase()
        val prefersSseOnly = accept.contains("text/event-stream") && !accept.contains("application/json") && !accept.contains("*/*")
        if (prefersSseOnly) {
            val sse = "event: message\ndata: $payload\n\n".toByteArray(Charsets.UTF_8)
            writeResponse(out, 200, "OK", sse, "text/event-stream; charset=utf-8", extraHeaders)
        } else {
            writeResponse(out, 200, "OK", payload.toByteArray(Charsets.UTF_8), "application/json; charset=utf-8", extraHeaders)
        }
    }

    private fun handleOAuthRegister(req: HttpRequest, out: OutputStream) {
        val bodyText = req.body.toString(Charsets.UTF_8).trim()
        val parsed = runCatching { Json.parse(bodyText) as? Map<*, *> }.getOrNull()
        if (parsed == null) {
            writeJson(out, 400, "Bad Request", Json.write(mapOf("error" to "invalid_client_metadata", "error_description" to "Expected JSON object")))
            return
        }
        val redirects = (parsed["redirect_uris"] as? List<*>)?.mapNotNull { (it as? String)?.trim()?.takeIf { s -> s.isNotEmpty() } }
        if (redirects.isNullOrEmpty()) {
            writeJson(out, 400, "Bad Request", Json.write(mapOf("error" to "invalid_redirect_uri", "error_description" to "redirect_uris is required")))
            return
        }
        val result = oauth.registerClient(parsed)
        onStateChanged()
        writeJson(out, 201, "Created", Json.write(result))
    }

    private fun handleOAuthAuthorize(req: HttpRequest, out: OutputStream) {
        val params = if (req.method == "POST") {
            parseFormOrQuery(req.body.toString(Charsets.UTF_8))
        } else {
            req.queryParams
        }
        val responseType = params["response_type"] ?: ""
        val clientId = params["client_id"] ?: ""
        val redirectUri = params["redirect_uri"] ?: ""
        val state = params["state"]
        val codeChallenge = params["code_challenge"] ?: ""
        val codeChallengeMethod = params["code_challenge_method"] ?: "S256"
        val scope = params["scope"] ?: "mcp:tools"
        val resource = params["resource"]

        if (responseType != "code" || clientId.isBlank() || redirectUri.isBlank() || codeChallenge.isBlank() ||
            !codeChallengeMethod.equals("S256", ignoreCase = true)
        ) {
            writeHtml(out, 400, "Bad Request", renderErrorHtml("Invalid OAuth request parameters (response_type=code, client_id, redirect_uri, code_challenge with S256 are required)."))
            return
        }

        val clientName = oauth.validateAuthorizeClient(clientId, redirectUri)
        if (clientName == null) {
            writeHtml(out, 400, "Bad Request", renderErrorHtml("Unrecognized client_id or disallowed redirect_uri."))
            return
        }

        if (req.method == "GET") {
            val html = renderAuthorizeHtml(
                clientName = clientName,
                clientId = clientId,
                redirectUri = redirectUri,
                state = state,
                codeChallenge = codeChallenge,
                codeChallengeMethod = codeChallengeMethod,
                scope = scope,
                resource = resource,
                error = null,
            )
            writeHtml(out, 200, "OK", html)
            return
        }

        val passcode = params["passcode"]?.trim() ?: ""
        if (config.authEnabled && !MessageDigest.isEqual(passcode.toByteArray(Charsets.UTF_8), config.token.toByteArray(Charsets.UTF_8))) {
            val html = renderAuthorizeHtml(
                clientName = clientName,
                clientId = clientId,
                redirectUri = redirectUri,
                state = state,
                codeChallenge = codeChallenge,
                codeChallengeMethod = codeChallengeMethod,
                scope = scope,
                resource = resource,
                error = "Bearer Token 不正确，请在手机端 Phone MCP App 中复制 Bearer Token。",
            )
            writeHtml(out, 403, "Forbidden", html)
            return
        }

        val code = oauth.issueAuthCode(clientId, redirectUri, codeChallenge, resource, scope)
        val sep = if ('?' in redirectUri) "&" else "?"
        val target = buildString {
            append(redirectUri)
            append(sep).append("code=").append(URLEncoder.encode(code, "UTF-8"))
            if (!state.isNullOrEmpty()) {
                append("&state=").append(URLEncoder.encode(state, "UTF-8"))
            }
        }
        writeResponse(
            out,
            302,
            "Found",
            ByteArray(0),
            null,
            mapOf("Location" to target, "Cache-Control" to "no-store"),
        )
    }

    private fun handleOAuthToken(req: HttpRequest, out: OutputStream) {
        val contentType = req.header("content-type").orEmpty().lowercase()
        val bodyText = req.body.toString(Charsets.UTF_8)
        val params = LinkedHashMap<String, String>()
        if (contentType.contains("application/json")) {
            val parsed = runCatching { Json.parse(bodyText) as? Map<*, *> }.getOrNull()
            parsed?.forEach { (k, v) -> if (k is String && v != null) params[k] = v.toString() }
        } else {
            params.putAll(parseFormOrQuery(bodyText))
        }

        val basicCreds = parseBasicAuth(req.header("authorization"))
        val clientId = params["client_id"] ?: basicCreds?.first
        val clientSecret = params["client_secret"] ?: basicCreds?.second
        val grantType = params["grant_type"] ?: ""

        val result = when (grantType) {
            "authorization_code" -> {
                val code = params["code"] ?: ""
                oauth.exchangeCode(
                    code = code,
                    clientId = clientId,
                    redirectUri = params["redirect_uri"],
                    codeVerifier = params["code_verifier"],
                    clientSecret = clientSecret,
                    resource = params["resource"],
                )
            }
            "refresh_token" -> {
                val rt = params["refresh_token"] ?: ""
                oauth.refreshAccessToken(rt, clientId, clientSecret)
            }
            else -> McpOAuthStore.TokenResult.Err("unsupported_grant_type", "Unsupported grant_type")
        }

        when (result) {
            is McpOAuthStore.TokenResult.Ok -> {
                onStateChanged()
                writeResponse(
                    out,
                    200,
                    "OK",
                    Json.write(result.payload).toByteArray(Charsets.UTF_8),
                    "application/json; charset=utf-8",
                    mapOf("Pragma" to "no-cache"),
                )
            }
            is McpOAuthStore.TokenResult.Err -> {
                val status = if (result.error == "invalid_client") 401 else 400
                val reason = if (status == 401) "Unauthorized" else "Bad Request"
                writeJson(out, status, reason, Json.write(mapOf("error" to result.error, "error_description" to result.description)))
            }
        }
    }

    private fun parseBasicAuth(header: String?): Pair<String, String>? {
        if (header == null || !header.startsWith("Basic ", ignoreCase = true)) return null
        val encoded = header.substring(6).trim()
        val decoded = runCatching { String(Base64.getDecoder().decode(encoded), Charsets.UTF_8) }.getOrNull() ?: return null
        val colon = decoded.indexOf(':')
        if (colon < 0) return null
        return decoded.substring(0, colon) to decoded.substring(colon + 1)
    }

    private fun authorized(req: HttpRequest): Boolean {
        if (!config.authEnabled) return true
        val expected = config.token.toByteArray(Charsets.UTF_8)
        val auth = req.header("authorization")
        if (auth != null && auth.startsWith("Bearer ", ignoreCase = true)) {
            val bearer = auth.substring(7).trim()
            if (MessageDigest.isEqual(bearer.toByteArray(Charsets.UTF_8), expected)) return true
            if (oauth.isValidAccessToken(bearer)) return true
            return false
        }
        val queryToken = req.queryParams["token"] ?: return false
        return MessageDigest.isEqual(queryToken.toByteArray(Charsets.UTF_8), expected)
    }

    private fun writeJson(out: OutputStream, status: Int, reason: String, json: String) {
        writeResponse(out, status, reason, json.toByteArray(Charsets.UTF_8), "application/json; charset=utf-8", emptyMap())
    }

    private fun writeHtml(out: OutputStream, status: Int, reason: String, html: String) {
        writeResponse(out, status, reason, html.toByteArray(Charsets.UTF_8), "text/html; charset=utf-8", emptyMap())
    }

    private fun writeResponse(
        out: OutputStream,
        status: Int,
        reason: String,
        body: ByteArray,
        contentType: String?,
        extraHeaders: Map<String, String>,
    ) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
        sb.append("Connection: close\r\n")
        sb.append("Cache-Control: no-store\r\n")
        sb.append("Access-Control-Allow-Origin: *\r\n")
        sb.append("Access-Control-Allow-Methods: GET, POST, DELETE, OPTIONS\r\n")
        sb.append("Access-Control-Allow-Headers: Content-Type, Authorization, Accept, Mcp-Session-Id, MCP-Protocol-Version\r\n")
        sb.append("Access-Control-Expose-Headers: Mcp-Session-Id, MCP-Protocol-Version\r\n")
        if (contentType != null) sb.append("Content-Type: ").append(contentType).append("\r\n")
        sb.append("Content-Length: ").append(body.size).append("\r\n")
        for ((k, v) in extraHeaders) {
            sb.append(k).append(": ").append(v).append("\r\n")
        }
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.US_ASCII))
        if (body.isNotEmpty()) out.write(body)
        out.flush()
    }

    private fun renderErrorHtml(message: String): String = """<!doctype html>
<html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Phone MCP OAuth</title>
<style>body{font-family:system-ui,-apple-system,sans-serif;background:#f5f7fb;color:#182032;padding:24px;}
.card{max-width:460px;margin:40px auto;background:#fff;border-radius:14px;padding:24px;box-shadow:0 6px 24px rgba(0,0,0,.08);}
.err{color:#b91c1c;background:#fee2e2;padding:12px;border-radius:8px;font-size:14px;}</style></head>
<body><div class="card"><h2>Phone MCP OAuth</h2><div class="err">${escHtml(message)}</div></div></body></html>"""

    private fun renderAuthorizeHtml(
        clientName: String,
        clientId: String,
        redirectUri: String,
        state: String?,
        codeChallenge: String,
        codeChallengeMethod: String,
        scope: String,
        resource: String?,
        error: String?,
    ): String {
        val errBlock = if (error != null) """<div class="err">${escHtml(error)}</div>""" else ""
        val tokenPrompt = if (config.authEnabled) {
            """<label for="passcode">Phone MCP Bearer Token (在手机 App 首页复制):</label>
               <input id="passcode" name="passcode" type="password" required placeholder="输入 32 位 Bearer Token" autofocus />"""
        } else {
            """<input type="hidden" name="passcode" value="" />
               <p class="note">当前已关闭 Token 验证，点击下方按钮即可直接授权。</p>"""
        }
        return """<!doctype html>
<html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>授权接入 Phone MCP</title>
<style>
body{font-family:system-ui,-apple-system,sans-serif;background:#f5f7fb;color:#182032;margin:0;padding:20px;}
.card{max-width:460px;margin:28px auto;background:#fff;border-radius:16px;padding:24px;box-shadow:0 8px 28px rgba(24,32,50,.09);}
h2{margin:0 0 8px;font-size:20px;}
p{margin:6px 0 14px;color:#4f5b73;font-size:14px;line-height:1.5;}
.meta{background:#f1f5fb;border-radius:10px;padding:12px;font-size:12px;color:#334155;word-break:break-all;margin-bottom:16px;}
.err{color:#b91c1c;background:#fee2e2;padding:10px 12px;border-radius:8px;font-size:13px;margin-bottom:14px;}
label{display:block;font-size:13px;font-weight:600;margin-bottom:6px;}
input[type=password]{width:100%;box-sizing:border-box;padding:12px;border:1px solid #cbd5e1;border-radius:10px;font-size:15px;margin-bottom:16px;}
button{width:100%;padding:12px;border:0;border-radius:10px;background:#2f5597;color:#fff;font-size:15px;font-weight:600;cursor:pointer;}
.note{font-size:13px;color:#475569;}
</style></head>
<body><div class="card">
<h2>授权接入 Android Phone MCP</h2>
<p>应用 <strong>${escHtml(clientName)}</strong> 请求获取你手机的远程操控权限（工具范围：<code>${escHtml(scope)}</code>）。</p>
<div class="meta"><div><strong>Client ID:</strong> ${escHtml(clientId)}</div><div><strong>Redirect:</strong> ${escHtml(redirectUri)}</div></div>
$errBlock
<form method="POST" action="/oauth/authorize">
<input type="hidden" name="response_type" value="code" />
<input type="hidden" name="client_id" value="${escHtml(clientId)}" />
<input type="hidden" name="redirect_uri" value="${escHtml(redirectUri)}" />
<input type="hidden" name="code_challenge" value="${escHtml(codeChallenge)}" />
<input type="hidden" name="code_challenge_method" value="${escHtml(codeChallengeMethod)}" />
<input type="hidden" name="scope" value="${escHtml(scope)}" />
${if (state != null) """<input type="hidden" name="state" value="${escHtml(state)}" />""" else ""}
${if (resource != null) """<input type="hidden" name="resource" value="${escHtml(resource)}" />""" else ""}
$tokenPrompt
<button type="submit">授权并继续 / Authorize</button>
</form>
</div></body></html>"""
    }

    private fun escHtml(s: String): String = buildString(s.length) {
        for (c in s) {
            when (c) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(c)
            }
        }
    }

    private data class HttpRequest(
        val method: String,
        val path: String,
        val queryParams: Map<String, String>,
        val headers: Map<String, String>,
        val body: ByteArray,
    ) {
        fun header(name: String): String? = headers[name.lowercase()]
    }

    private class HttpBadRequestException(message: String) : IOException(message)
    private class HttpTooLargeException : IOException()

    private fun readHttpRequest(input: BufferedInputStream): HttpRequest? {
        val requestLine = readAsciiLine(input, 8192) ?: return null
        if (requestLine.isBlank()) return null
        val parts = requestLine.split(' ')
        if (parts.size < 2) throw HttpBadRequestException("Malformed request line")
        val method = parts[0].uppercase()
        val rawTarget = parts[1]
        val qIdx = rawTarget.indexOf('?')
        val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
        val queryParams = if (qIdx >= 0) parseFormOrQuery(rawTarget.substring(qIdx + 1)) else emptyMap()

        val headers = LinkedHashMap<String, String>()
        var headerBytes = 0
        while (true) {
            val line = readAsciiLine(input, 8192) ?: break
            if (line.isEmpty()) break
            headerBytes += line.length
            if (headerBytes > 64 * 1024) throw HttpBadRequestException("Headers too large")
            val colon = line.indexOf(':')
            if (colon > 0) {
                val k = line.substring(0, colon).trim().lowercase()
                val v = line.substring(colon + 1).trim()
                headers[k] = if (k in headers) "${headers[k]}, $v" else v
            }
        }

        val te = headers["transfer-encoding"]?.lowercase().orEmpty()
        val body = when {
            te.contains("chunked") -> readChunkedBody(input)
            headers.containsKey("content-length") -> {
                val len = headers["content-length"]?.toIntOrNull()
                    ?: throw HttpBadRequestException("Invalid Content-Length")
                if (len < 0 || len > MAX_BODY_BYTES) throw HttpTooLargeException()
                readExact(input, len)
            }
            else -> ByteArray(0)
        }
        return HttpRequest(method, path, queryParams, headers, body)
    }

    private fun readChunkedBody(input: BufferedInputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readAsciiLine(input, 1024) ?: throw HttpBadRequestException("Unexpected EOF in chunked body")
            val hex = sizeLine.substringBefore(';').trim()
            val size = hex.toIntOrNull(16) ?: throw HttpBadRequestException("Invalid chunk size")
            if (size == 0) {
                while (true) {
                    val trailer = readAsciiLine(input, 4096) ?: break
                    if (trailer.isEmpty()) break
                }
                return out.toByteArray()
            }
            if (out.size() + size > MAX_BODY_BYTES) throw HttpTooLargeException()
            val chunk = readExact(input, size)
            out.write(chunk)
            val crlf = readAsciiLine(input, 16) ?: throw HttpBadRequestException("Missing chunk CRLF")
            if (crlf.isNotEmpty()) throw HttpBadRequestException("Invalid chunk terminator")
        }
    }

    private fun readExact(input: InputStream, len: Int): ByteArray {
        val buf = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = input.read(buf, off, len - off)
            if (n < 0) throw HttpBadRequestException("Unexpected EOF")
            off += n
        }
        return buf
    }

    private fun readAsciiLine(input: InputStream, max: Int): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString("ISO-8859-1")
            if (b == '\n'.code) {
                val raw = buf.toByteArray()
                val end = if (raw.isNotEmpty() && raw[raw.size - 1] == '\r'.code.toByte()) raw.size - 1 else raw.size
                return String(raw, 0, end, Charsets.ISO_8859_1)
            }
            if (buf.size() >= max) throw HttpBadRequestException("Line too long")
            buf.write(b)
        }
    }

    private fun parseFormOrQuery(q: String): Map<String, String> {
        if (q.isEmpty()) return emptyMap()
        val map = LinkedHashMap<String, String>()
        for (pair in q.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val k = if (eq >= 0) pair.substring(0, eq) else pair
            val v = if (eq >= 0) pair.substring(eq + 1) else ""
            runCatching {
                map[URLDecoder.decode(k, "UTF-8")] = URLDecoder.decode(v, "UTF-8")
            }
        }
        return map
    }

    companion object {
        private const val TAG = "PhoneMcpHttp"
        private const val MAX_BODY_BYTES = 16 * 1024 * 1024
    }
}
