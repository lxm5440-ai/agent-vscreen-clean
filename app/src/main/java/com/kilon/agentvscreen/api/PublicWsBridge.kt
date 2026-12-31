package com.kilon.agentvscreen.api

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Base64
import com.kilon.agentvscreen.core.Clock
import com.kilon.agentvscreen.host.AppLogger
import com.kilon.agentvscreen.host.PublicAccess
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLParameters
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * xl24: zero-dependency RFC 6455 outbound WebSocket client for public relay connections.
 *
 * Phone dials out to a public wss:// (or ws://) relay once, sends a Ping heartbeat every 20s,
 * reconnects automatically with bounded backoff (1s -> 2s -> 4s -> 8s -> 15s), and forwards
 * JSON RPC envelopes directly into [PublicServer.route] so existing OAuth/MCP auth and rate
 * limits are reused without opening any extra listening port or adding Gradle dependencies.
 *
 * Config is stored in SharedPreferences("agent_vscreen_ws"):
 *   - "url":   relay endpoint, e.g. wss://relay.example.com/ws
 *   - "token": optional shared relay auth token (sent as Authorization: Bearer <token>)
 *   - "base":  optional public base URL override for OAuth discovery
 *
 * Wire envelope (text frame JSON):
 *   Relay -> Phone: {"id":"r1","method":"POST","path":"/mcp","headers":{...},"body":"..."}
 *   Phone -> Relay: {"id":"r1","status":200,"type":"application/json","body":"...","ms":42}
 */
object PublicWsBridge {
    private const val TAG = "PublicWsBridge"
    private const val PREFS = "agent_vscreen_ws"
    private const val KEY_URL = "url"
    private const val KEY_TOKEN = "token"
    private const val KEY_BASE = "base"

    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 45_000
    private const val HEARTBEAT_INTERVAL_MS = 20_000L
    private const val MAX_BACKOFF_MS = 15_000L
    private const val MAX_FRAME_BYTES = 4 * 1024 * 1024

    private val running = AtomicBoolean(false)
    private val workerPool = Executors.newFixedThreadPool(12) { r ->
        Thread(r, "avs-ws-rpc").apply { isDaemon = true }
    }
    private val rng = SecureRandom()
    private val writeLock = Any()

    @Volatile private var loopThread: Thread? = null
    @Volatile private var currentSocket: Socket? = null
    @Volatile private var currentOut: OutputStream? = null
    @Volatile private var lastRxAtMs: Long = 0L

    // xl28: reconnect at once on a network change, and keep replies that could not be sent for the next connection.
    @Volatile private var kicked = false
    private var netCallback: android.net.ConnectivityManager.NetworkCallback? = null
    private var netManager: android.net.ConnectivityManager? = null
    private val outbox = java.util.concurrent.ConcurrentLinkedQueue<Pair<Long, String>>()

    private fun watchNetwork(ctx: Context) {
        runCatching {
            val cm = ctx.getSystemService(android.net.ConnectivityManager::class.java)
            val cb = object : android.net.ConnectivityManager.NetworkCallback() {
                private var last: android.net.Network? = null
                override fun onAvailable(network: android.net.Network) {
                    val old = last
                    last = network
                    if (old != null && old != network) kick("network changed")
                }
                override fun onLost(network: android.net.Network) { if (network == last) kick("network lost") }
            }
            cm.registerDefaultNetworkCallback(cb)
            netManager = cm
            netCallback = cb
        }.onFailure { AppLogger.warning(TAG, "network watch unavailable: ${it.message}") }
    }

    private fun kick(why: String) {
        if (!running.get()) return
        AppLogger.info(TAG, "ws $why, reconnecting now")
        kicked = true
        // Off the main thread: closing a TLS socket writes to the network.
        Thread { runCatching { currentSocket?.close() }; loopThread?.interrupt() }.start()
    }

    private fun deliver(text: String) {
        runCatching { sendText(text) }.onFailure {
            while (outbox.size >= 32) outbox.poll()
            outbox.add(SystemClock.elapsedRealtime() to text)
            AppLogger.warning(TAG, "ws reply held for the next connection: ${it.message}")
        }
    }

    private fun flushOutbox() {
        repeat(outbox.size) {
            val (at, text) = outbox.poll() ?: return
            if (SystemClock.elapsedRealtime() - at < 60_000L) deliver(text)
        }
    }

    @Volatile var state: String = "stopped"
        private set
    @Volatile var lastError: String? = null
        private set
    @Volatile var lastRttMs: Long = -1L
        private set
    @Volatile var reconnects: Int = 0
        private set

    fun isConfigured(ctx: Context): Boolean = !relayUrl(ctx).isNullOrBlank()

    fun relayUrl(ctx: Context): String? =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_URL, null)?.trim()?.takeIf { it.startsWith("ws://") || it.startsWith("wss://") }

    fun configure(ctx: Context, url: String?, token: String? = null, publicBase: String? = null) {
        val sp = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        if (url.isNullOrBlank()) sp.remove(KEY_URL) else sp.putString(KEY_URL, url.trim())
        if (token.isNullOrBlank()) sp.remove(KEY_TOKEN) else sp.putString(KEY_TOKEN, token.trim())
        if (publicBase.isNullOrBlank()) sp.remove(KEY_BASE) else sp.putString(KEY_BASE, publicBase.trim())
        sp.apply()
    }

    @Synchronized
    fun start(ctx: Context, apiServer: ApiServer?) {
        val appCtx = ctx.applicationContext
        val api = apiServer ?: return
        if (!isConfigured(appCtx)) {
            state = "unconfigured"
            return
        }
        if (running.getAndSet(true)) return
        val t = Thread({ runLoop(appCtx, api) }, "avs-ws-loop").apply { isDaemon = true }
        loopThread = t
        t.start()
        watchNetwork(appCtx)
        AppLogger.info(TAG, "ws bridge started -> ${relayUrl(appCtx)}")
    }

    @Synchronized
    fun stop() {
        if (!running.getAndSet(false)) return
        state = "stopped"
        netCallback?.let { cb -> runCatching { netManager?.unregisterNetworkCallback(cb) } }
        netCallback = null
        outbox.clear()
        runCatching { currentSocket?.close() }
        currentSocket = null
        currentOut = null
        loopThread?.interrupt()
        loopThread = null
        AppLogger.info(TAG, "ws bridge stopped")
    }

    private fun runLoop(ctx: Context, api: ApiServer) {
        val internalSecret = PublicAccess.secret.ifEmpty { "ws-internal-${rng.nextLong()}" }
        val router = PublicServer(
            ctx = ctx,
            apiServer = api,
            secretProvider = { internalSecret },
            baseProvider = {
                ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_BASE, null)
                    ?.trim()?.takeIf { it.isNotEmpty() } ?: PublicAccess.publicBaseUrl()
            },
        )
        var backoffMs = 1_000L
        while (running.get()) {
            val urlStr = relayUrl(ctx)
            if (urlStr == null) {
                state = "unconfigured"
                running.set(false)
                return
            }
            val connectedAt = SystemClock.elapsedRealtime()
            try {
                state = "connecting"
                val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val token = sp.getString(KEY_TOKEN, null)?.trim()?.takeIf { it.isNotEmpty() }
                connectAndServe(urlStr, token, internalSecret, router)
            } catch (t: Throwable) {
                if (!running.get()) break
                lastError = "${t.javaClass.simpleName}: ${t.message}"
                AppLogger.warning(TAG, "ws disconnected: $lastError")
            } finally {
                runCatching { currentSocket?.close() }
                currentSocket = null
                currentOut = null
            }
            if (!running.get()) break
            val livedMs = SystemClock.elapsedRealtime() - connectedAt
            if (livedMs >= 5_000L) backoffMs = 1_000L
            state = "reconnecting"
            reconnects++
            AppLogger.info(TAG, "ws reconnect #$reconnects in ${backoffMs}ms")
            com.kilon.agentvscreen.host.EventLog.reconnect("ws #$reconnects in ${backoffMs}ms livedMs=$livedMs error=$lastError")
            try {
                Thread.sleep(backoffMs)
            } catch (_: InterruptedException) {
                if (!running.get()) break
            }
            backoffMs = if (kicked) 1_000L else (backoffMs * 2L).coerceAtMost(MAX_BACKOFF_MS)
            kicked = false
        }
        state = "stopped"
    }

    private fun connectAndServe(urlStr: String, token: String?, internalSecret: String, router: PublicServer) {
        val uri = Uri.parse(urlStr)
        val secure = uri.scheme.equals("wss", ignoreCase = true)
        val host = uri.host ?: error("missing ws host")
        val port = if (uri.port > 0) uri.port else if (secure) 443 else 80
        val path = buildString {
            append(uri.encodedPath?.takeIf { it.isNotEmpty() } ?: "/")
            uri.encodedQuery?.takeIf { it.isNotEmpty() }?.let { append('?').append(it) }
        }

        val rawSock = Socket()
        rawSock.tcpNoDelay = true
        rawSock.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
        val sock: Socket = if (secure) {
            val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                .createSocket(rawSock, host, port, true) as SSLSocket
            ssl.sslParameters = SSLParameters().apply {
                serverNames = listOf(SNIHostName(host))
            }
            ssl.soTimeout = CONNECT_TIMEOUT_MS
            ssl.startHandshake()
            ssl
        } else rawSock

        sock.soTimeout = READ_TIMEOUT_MS
        currentSocket = sock
        val inp = BufferedInputStream(sock.getInputStream())
        val out = sock.getOutputStream()
        currentOut = out

        // RFC 6455 HTTP Upgrade handshake
        val keyBytes = ByteArray(16).also { rng.nextBytes(it) }
        val wsKey = Base64.encodeToString(keyBytes, Base64.NO_WRAP)
        val hostHeader = if ((secure && port == 443) || (!secure && port == 80)) host else "$host:$port"
        val req = buildString {
            append("GET ").append(path).append(" HTTP/1.1\r\n")
            append("Host: ").append(hostHeader).append("\r\n")
            append("Upgrade: websocket\r\n")
            append("Connection: Upgrade\r\n")
            append("Sec-WebSocket-Key: ").append(wsKey).append("\r\n")
            append("Sec-WebSocket-Version: 13\r\n")
            if (token != null) append("Authorization: Bearer ").append(token).append("\r\n")
            append("\r\n")
        }
        out.write(req.toByteArray(StandardCharsets.US_ASCII))
        out.flush()

        val statusLine = readHeaderLine(inp) ?: error("EOF during ws handshake")
        if (!statusLine.contains(" 101 ")) error("ws handshake rejected: $statusLine")
        while (true) {
            val line = readHeaderLine(inp) ?: error("EOF in ws headers")
            if (line.isEmpty()) break
        }

        lastRxAtMs = SystemClock.elapsedRealtime()
        lastError = null
        state = "connected"
        AppLogger.info(TAG, "ws connected to $host:$port$path")
        com.kilon.agentvscreen.host.EventLog.conn("ws connected host=$host port=$port reconnects=$reconnects")

        // Send initial hello frame so relay marks this device online immediately
        sendText(
            JSONObject()
                .put("type", "hello")
                .put("version", com.kilon.agentvscreen.BuildConfig.VERSION_NAME)
                .put("ts", System.currentTimeMillis())
                .toString()
        )

        flushOutbox()

        // Dedicated 20s Ping heartbeat thread scoped to this socket
        val pingAlive = AtomicBoolean(true)
        val pingThread = Thread({
            while (pingAlive.get() && running.get() && !sock.isClosed) {
                try {
                    Thread.sleep(HEARTBEAT_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    break
                }
                if (!pingAlive.get() || !running.get() || sock.isClosed) break
                val idleMs = SystemClock.elapsedRealtime() - lastRxAtMs
                if (idleMs > READ_TIMEOUT_MS) {
                    AppLogger.warning(TAG, "ws heartbeat timeout (idle=${idleMs}ms), forcing reconnect")
                    com.kilon.agentvscreen.host.EventLog.conn("ws heartbeat TIMEOUT idleMs=$idleMs rttMs=$lastRttMs")
                    runCatching { sock.close() }
                    break
                }
                val ts = SystemClock.elapsedRealtime().toString().toByteArray(StandardCharsets.US_ASCII)
                runCatching { sendFrame(0x09, ts) }.onFailure {
                    runCatching { sock.close() }
                    break
                }
            }
        }, "avs-ws-ping").apply { isDaemon = true; start() }

        try {
            val textBuf = ByteArrayOutputStream()
            while (running.get() && !sock.isClosed) {
                val frame = readFrame(inp) ?: break
                lastRxAtMs = SystemClock.elapsedRealtime()
                when (frame.opcode) {
                    0x01 -> { // Text
                        textBuf.reset()
                        textBuf.write(frame.payload)
                        if (frame.fin) dispatchText(textBuf.toString("UTF-8"), internalSecret, router)
                    }
                    0x00 -> { // Continuation
                        if (textBuf.size() + frame.payload.size > MAX_FRAME_BYTES) error("ws message too large")
                        textBuf.write(frame.payload)
                        if (frame.fin) dispatchText(textBuf.toString("UTF-8"), internalSecret, router)
                    }
                    0x09 -> runCatching { sendFrame(0x0A, frame.payload) } // Ping -> Pong
                    0x0A -> { // Pong
                        val sentTs = runCatching { String(frame.payload, StandardCharsets.US_ASCII).toLong() }.getOrNull()
                        if (sentTs != null) lastRttMs = (SystemClock.elapsedRealtime() - sentTs).coerceAtLeast(0L)
                    }
                    0x08 -> { // Close
                        runCatching { sendFrame(0x08, ByteArray(0)) }
                        break
                    }
                }
            }
        } finally {
            pingAlive.set(false)
            pingThread.interrupt()
        }
    }

    private fun dispatchText(raw: String, internalSecret: String, router: PublicServer) {
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return
        val id = obj.optString("id").takeIf { it.isNotEmpty() } ?: return
        if (obj.optString("type") == "pong" || obj.optString("type") == "ping") return
        workerPool.execute {
            val t0 = Clock.monoMs()
            try {
                val method = obj.optString("method", "POST").uppercase()
                val target = obj.optString("path", "/mcp")
                val headers = LinkedHashMap<String, String>()
                obj.optJSONObject("headers")?.let { ho ->
                    val it = ho.keys()
                    while (it.hasNext()) {
                        val k = it.next()
                        headers[k.lowercase()] = ho.optString(k)
                    }
                }
                headers["x-avs-public"] = internalSecret
                val bodyBytes = obj.optString("body", "").toByteArray(StandardCharsets.UTF_8)
                val query = parseQuery(target)
                val req = ApiServer.Req(method, target, query, headers, bodyBytes)
                req.viaPublic = true
                val resp = router.route(req)
                val ms = Clock.monoMs() - t0
                val reply = JSONObject()
                    .put("id", id)
                    .put("status", resp.status)
                    .put("type", resp.type)
                    .put("body", String(resp.body, StandardCharsets.UTF_8))
                    .put("ms", ms)
                deliver(reply.toString())
                if (ms >= 1_500L) AppLogger.info(TAG, "ws rpc $id $method $target -> ${resp.status} (${ms}ms, ${resp.body.size}B)")
            } catch (t: Throwable) {
                val err = JSONObject()
                    .put("id", id)
                    .put("status", 500)
                    .put("type", "application/json")
                    .put("body", JSONObject().put("error", t.message ?: "internal").toString())
                    .put("ms", Clock.monoMs() - t0)
                runCatching { deliver(err.toString()) }
            }
        }
    }

    private fun parseQuery(target: String): Map<String, List<String>> {
        val idx = target.indexOf('?')
        if (idx < 0 || idx >= target.lastIndex) return emptyMap()
        return HttpCore.parseForm(target.substring(idx + 1))
    }

    private fun sendText(s: String) = sendFrame(0x01, s.toByteArray(StandardCharsets.UTF_8))

    private fun sendFrame(opcode: Int, payload: ByteArray) {
        val out = currentOut ?: error("ws not connected")
        val mask = ByteArray(4).also { rng.nextBytes(it) }
        synchronized(writeLock) {
            out.write(0x80 or (opcode and 0x0F))
            val len = payload.size
            when {
                len < 126 -> out.write(0x80 or len)
                len <= 65535 -> {
                    out.write(0x80 or 126)
                    out.write((len ushr 8) and 0xFF)
                    out.write(len and 0xFF)
                }
                else -> {
                    out.write(0x80 or 127)
                    val l = len.toLong()
                    for (shift in 56 downTo 0 step 8) out.write(((l ushr shift) and 0xFFL).toInt())
                }
            }
            out.write(mask)
            val masked = ByteArray(len)
            for (i in 0 until len) masked[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
            out.write(masked)
            out.flush()
        }
    }

    private class WsFrame(val fin: Boolean, val opcode: Int, val payload: ByteArray)

    private fun readFrame(inp: InputStream): WsFrame? {
        val b0 = inp.read()
        if (b0 < 0) return null
        val b1 = inp.read()
        if (b1 < 0) throw EOFException("ws len")
        val fin = (b0 and 0x80) != 0
        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        var len = (b1 and 0x7F).toLong()
        if (len == 126L) {
            val hi = inp.read(); val lo = inp.read()
            if (hi < 0 || lo < 0) throw EOFException("ws len16")
            len = ((hi shl 8) or lo).toLong()
        } else if (len == 127L) {
            len = 0L
            for (i in 0 until 8) {
                val b = inp.read()
                if (b < 0) throw EOFException("ws len64")
                len = (len shl 8) or (b.toLong() and 0xFFL)
            }
        }
        if (len < 0L || len > MAX_FRAME_BYTES) error("ws frame too large: $len")
        val mask = if (masked) readExact(inp, 4) else null
        val payload = readExact(inp, len.toInt())
        if (mask != null) {
            for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
        }
        return WsFrame(fin, opcode, payload)
    }

    private fun readExact(inp: InputStream, n: Int): ByteArray {
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = inp.read(buf, off, n - off)
            if (r < 0) throw EOFException("ws payload")
            off += r
        }
        return buf
    }

    private fun readHeaderLine(inp: InputStream): String? {
        val baos = ByteArrayOutputStream(64)
        while (true) {
            val b = inp.read()
            if (b < 0) return if (baos.size() == 0) null else baos.toString("ISO-8859-1")
            if (b == '\n'.code) break
            if (b != '\r'.code) baos.write(b)
            if (baos.size() > 8192) error("ws header too long")
        }
        return baos.toString("ISO-8859-1")
    }
}
