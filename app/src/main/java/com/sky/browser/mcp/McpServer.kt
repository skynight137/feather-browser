package com.sky.browser.mcp

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Minimal Streamable HTTP MCP server on a raw [ServerSocket] — no extra
 * dependency, APK stays light. JSON-RPC 2.0 over POST /mcp, bearer-token
 * auth on every request, Mcp-Session-Id issued at initialize.
 *
 * Binds all interfaces so LAN/Tailscale clients can reach it; it is never
 * exposed by default because the server is OFF until enabled in Settings
 * and every request needs the pairing token. Do not port-forward it to
 * the public internet: token holder = session holder.
 */
object McpServer {

    private const val MAX_REQUEST_BYTES = 1_000_000
    private const val MAX_HEADER_BYTES = 32_768
    private const val RATE_LIMIT_PER_MINUTE = 240
    private val SUPPORTED_PROTOCOLS = listOf("2025-06-18", "2025-03-26", "2024-11-05")

    private val running = AtomicBoolean(false)
    @Volatile private var socket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool { r ->
        Thread(r, "sky-mcp-client").apply { isDaemon = true }
    }
    private val sessions = ConcurrentHashMap.newKeySet<String>()
    private val rateWindows = ConcurrentHashMap<String, ArrayDeque<Long>>()

    fun isRunning(): Boolean = running.get()

    @Synchronized
    fun start(): Boolean {
        if (running.get()) return true
        val server = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(McpSettings.PORT))
            }
        } catch (e: Throwable) {
            McpSettings.log(McpLogEntry(System.currentTimeMillis(), "server_bind", false, 0, error = McpLog.sanitizeError("bind :${McpSettings.PORT}: ${e.message}")))
            return false
        }
        socket = server
        running.set(true)
        McpSettings.setRunning(true)
        McpSettings.log(McpLogEntry(System.currentTimeMillis(), "server_start", true, 0))
        Thread({
            while (running.get()) {
                val client = try {
                    server.accept()
                } catch (e: Throwable) {
                    break
                }
                pool.execute { handle(client) }
            }
        }, "sky-mcp-accept").apply { isDaemon = true }.start()
        return true
    }

    @Synchronized
    fun stop() {
        if (!running.getAndSet(false)) return
        runCatching { socket?.close() }
        socket = null
        sessions.clear()
        McpSettings.setRunning(false)
        McpSettings.log(McpLogEntry(System.currentTimeMillis(), "server_stop", true, 0))
    }

    // ---- HTTP layer ----

    private fun handle(client: Socket) {
        client.use { sock ->
            sock.soTimeout = 30_000
            val input = BufferedInputStream(sock.getInputStream())
            val out = sock.getOutputStream()
            val remote = sock.inetAddress?.hostAddress ?: "unknown"

            val headerBytes = readUntilHeaderEnd(input) ?: return
            val headerText = String(headerBytes, Charsets.ISO_8859_1)
            val lines = headerText.split("\r\n")
            val requestLine = lines.firstOrNull()?.split(" ") ?: return
            if (requestLine.size < 2) return respond(out, 400, "Bad Request", errorJson(null, -32700, "Bad request line"))
            val method = requestLine[0].uppercase()
            val path = requestLine[1].substringBefore('?')
            val headers = lines.drop(1).mapNotNull { line ->
                val idx = line.indexOf(':')
                if (idx <= 0) null else line.substring(0, idx).trim().lowercase() to line.substring(idx + 1).trim()
            }.toMap()

            if (path != McpSettings.PATH) {
                return respond(out, 404, "Not Found", errorJson(null, -32601, "Only ${McpSettings.PATH} exists"))
            }
            // DNS-rebinding defence (MCP spec: validate Origin). Native MCP
            // clients send no Origin; browsers always do. Only loopback
            // origins are accepted, everything else is a web page trying to
            // reach the LAN listener.
            val origin = headers["origin"]
            if (origin != null && !isLoopbackOrigin(origin)) {
                McpSettings.log(McpLogEntry(System.currentTimeMillis(), "origin_rejected", false, 0, error = McpLog.sanitizeError("origin domain: ${McpLog.domainOf(origin) ?: "unknown"}")))
                return respond(out, 403, "Forbidden", errorJson(null, -32000, "Origin not allowed"))
            }
            if (!rateAllowed(remote)) {
                McpSettings.log(McpLogEntry(System.currentTimeMillis(), "rate_limited", false, 0))
                return respond(out, 429, "Too Many Requests", errorJson(null, -32000, "Rate limit exceeded"))
            }
            val auth = headers["authorization"] ?: ""
            val token = auth.removePrefix("Bearer ").removePrefix("bearer ").trim()
            if (!auth.startsWith("Bearer ", true) || !McpSettings.tokenMatches(token)) {
                McpSettings.log(McpLogEntry(System.currentTimeMillis(), "auth_rejected", false, 0))
                return respond(
                    out, 401, "Unauthorized",
                    errorJson(null, -32001, "Missing or invalid bearer token"),
                    extraHeaders = mapOf("WWW-Authenticate" to "Bearer")
                )
            }
            if (method == "GET" || method == "DELETE") {
                // No server-initiated SSE stream; stateless-ish sessions.
                if (method == "DELETE") headers["mcp-session-id"]?.let { sessions.remove(it) }
                return respond(out, 405, "Method Not Allowed", errorJson(null, -32601, "Use POST for MCP JSON-RPC"))
            }
            if (method != "POST") {
                return respond(out, 405, "Method Not Allowed", errorJson(null, -32601, "Method not allowed"))
            }

            val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
            if (contentLength <= 0 || contentLength > MAX_REQUEST_BYTES) {
                return respond(out, 413, "Payload Too Large", errorJson(null, -32600, "Body missing or over $MAX_REQUEST_BYTES bytes"))
            }
            val body = ByteArray(contentLength)
            var read = 0
            while (read < contentLength) {
                val n = input.read(body, read, contentLength - read)
                if (n < 0) break
                read += n
            }
            val payload = String(body, 0, read, Charsets.UTF_8)
            val (status, responseBody, sessionId) = dispatch(payload, headers["mcp-session-id"])
            if (responseBody == null) {
                respondEmpty(out, status, sessionId)
            } else {
                respond(out, status, if (status == 200) "OK" else "Error", responseBody, sessionId = sessionId)
            }
        }
    }

    private fun readUntilHeaderEnd(input: BufferedInputStream): ByteArray? {
        val buffer = java.io.ByteArrayOutputStream()
        var matched = 0
        val terminator = byteArrayOf(13, 10, 13, 10)
        while (buffer.size() <= MAX_HEADER_BYTES) {
            val b = input.read()
            if (b < 0) return null
            buffer.write(b)
            matched = if (b.toByte() == terminator[matched]) matched + 1 else if (b == 13) 1 else 0
            if (matched == 4) return buffer.toByteArray()
        }
        return null
    }

    private fun isLoopbackOrigin(origin: String): Boolean {
        val host = runCatching { java.net.URI(origin).host?.lowercase() }.getOrNull() ?: return false
        return host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "[::1]"
    }

    private fun rateAllowed(remote: String): Boolean {
        val now = System.currentTimeMillis()
        val window = rateWindows.getOrPut(remote) { ArrayDeque() }
        synchronized(window) {
            while (window.isNotEmpty() && now - window.first() > 60_000) window.removeFirst()
            if (window.size >= RATE_LIMIT_PER_MINUTE) return false
            window.addLast(now)
            return true
        }
    }

    private fun respond(
        out: OutputStream, status: Int, reason: String, body: String,
        sessionId: String? = null, extraHeaders: Map<String, String> = emptyMap()
    ) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val head = buildString {
            append("HTTP/1.1 $status $reason\r\n")
            append("Content-Type: application/json\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            if (sessionId != null) append("Mcp-Session-Id: $sessionId\r\n")
            extraHeaders.forEach { (k, v) -> append("$k: $v\r\n") }
            append("Connection: close\r\n\r\n")
        }
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        out.write(bytes)
        out.flush()
    }

    private fun respondEmpty(out: OutputStream, status: Int, sessionId: String?) {
        val head = buildString {
            append("HTTP/1.1 $status Accepted\r\n")
            append("Content-Length: 0\r\n")
            if (sessionId != null) append("Mcp-Session-Id: $sessionId\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    // ---- JSON-RPC / MCP layer (pure, unit-testable) ----

    private fun errorJson(id: Any?, code: Int, message: String): String = JSONObject()
        .put("jsonrpc", "2.0")
        .put("id", id ?: JSONObject.NULL)
        .put("error", JSONObject().put("code", code).put("message", message))
        .toString()

    private fun resultJson(id: Any?, result: JSONObject): String = JSONObject()
        .put("jsonrpc", "2.0")
        .put("id", id ?: JSONObject.NULL)
        .put("result", result)
        .toString()

    /**
     * Returns (httpStatus, bodyOrNullForNotification, sessionIdToEcho).
     * [toolCaller] is injectable for unit tests.
     */
    fun dispatch(
        payload: String,
        sessionHeader: String?,
        toolCaller: (String, JSONObject) -> JSONObject = { name, args -> McpTools.call(name, args) }
    ): Triple<Int, String?, String?> {
        val request = runCatching { JSONObject(payload) }.getOrNull()
            ?: return Triple(400, errorJson(null, -32700, "Parse error"), null)
        val method = request.optString("method")
        val hasId = request.has("id") && !request.isNull("id")
        val id: Any? = if (hasId) request.opt("id") else null
        val params = request.optJSONObject("params") ?: JSONObject()

        if (!hasId) {
            // Notification (e.g. notifications/initialized): accept silently.
            return Triple(202, null, sessionHeader)
        }

        // Session enforcement: everything except initialize/ping needs the
        // Mcp-Session-Id issued at initialize. A bearer token alone does
        // not skip the handshake, and forged/stale ids are refused.
        if (method != "initialize" && method != "ping" &&
            (sessionHeader == null || sessionHeader !in sessions)
        ) {
            return Triple(404, errorJson(id, -32001, "Unknown or missing Mcp-Session-Id; call initialize first"), null)
        }

        return when (method) {
            "initialize" -> {
                val requested = params.optString("protocolVersion")
                val negotiated = if (requested in SUPPORTED_PROTOCOLS) requested else SUPPORTED_PROTOCOLS.first()
                val sessionId = UUID.randomUUID().toString()
                sessions.add(sessionId)
                McpSettings.log(McpLogEntry(System.currentTimeMillis(), "initialize", true, 0))
                Triple(200, resultJson(id, JSONObject()
                    .put("protocolVersion", negotiated)
                    .put("capabilities", JSONObject().put("tools", JSONObject().put("listChanged", false)))
                    .put("serverInfo", JSONObject()
                        .put("name", "sky-browser")
                        .put("version", "1.0.0"))
                    .put("instructions",
                        "Sky Browser MCP. Token holder = session holder. " +
                            "evaluate_js and cookie tools need separate opt-ins in Settings.")), sessionId)
            }
            "ping" -> Triple(200, resultJson(id, JSONObject()), sessionHeader)
            "tools/list" -> Triple(200, resultJson(id, JSONObject().put("tools", McpTools.catalogue())), sessionHeader)
            "tools/call" -> {
                val name = params.optString("name")
                if (name.isBlank()) {
                    Triple(200, errorJson(id, -32602, "tools/call requires params.name"), sessionHeader)
                } else {
                    val args = params.optJSONObject("arguments") ?: JSONObject()
                    Triple(200, resultJson(id, toolCaller(name, args)), sessionHeader)
                }
            }
            else -> Triple(200, errorJson(id, -32601, "Method not found: $method"), sessionHeader)
        }
    }

    /** Test hook: catalogue sanity without Android runtime. */
    fun toolNames(): List<String> {
        val catalogue: JSONArray = McpTools.catalogue()
        return (0 until catalogue.length()).map { catalogue.optJSONObject(it).optString("name") }
    }
}
