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
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Pure-JDK HTTP/1.1 server implementing MCP Streamable HTTP (2025-11-25) over POST/DELETE /mcp.
 */
class McpHttpServer(
    private val control: PhoneControl,
    private val config: McpConfig,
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
        } catch (e: HttpTooLargeException) {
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

        if (req.path == "/health" && req.method == "GET") {
            val body = Json.write(
                linkedMapOf(
                    "ok" to true,
                    "server" to "phone-mcp",
                    "enabled" to control.isEnabled(),
                    "a11yConnected" to control.a11yEnabledInSettings(),
                    "activeSessions" to sessions.size,
                ),
            )
            writeJson(out, 200, "OK", body)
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
                mapOf("WWW-Authenticate" to "Bearer"),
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

    private fun authorized(req: HttpRequest): Boolean {
        if (!config.authEnabled) return true
        val expected = config.token.toByteArray(Charsets.UTF_8)
        val auth = req.header("authorization")
        val candidate = when {
            auth != null && auth.startsWith("Bearer ", ignoreCase = true) -> auth.substring(7).trim()
            else -> req.queryParams["token"]
        } ?: return false
        return MessageDigest.isEqual(candidate.toByteArray(Charsets.UTF_8), expected)
    }

    private fun writeJson(out: OutputStream, status: Int, reason: String, json: String) {
        writeResponse(out, status, reason, json.toByteArray(Charsets.UTF_8), "application/json; charset=utf-8", emptyMap())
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
        sb.append("Access-Control-Allow-Methods: POST, DELETE, OPTIONS\r\n")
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
        val queryParams = if (qIdx >= 0) parseQuery(rawTarget.substring(qIdx + 1)) else emptyMap()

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

    private fun parseQuery(q: String): Map<String, String> {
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
