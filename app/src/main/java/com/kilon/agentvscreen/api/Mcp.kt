package com.kilon.agentvscreen.api

import com.kilon.agentvscreen.S
import android.util.Base64
import com.kilon.agentvscreen.BuildConfig
import com.kilon.agentvscreen.cmd.CommandSpec
import com.kilon.agentvscreen.cmd.NativeOffloadResult
import com.kilon.agentvscreen.cmd.ShotStore
import com.kilon.agentvscreen.host.quiet
import com.kilon.agentvscreen.tr
import org.json.JSONArray
import org.json.JSONObject

/**
 * Dual-stack Model Context Protocol over Streamable HTTP:
 *  - Modern stateless `2026-07-28` (`server/discover`, SEP-2243 headers, `io.modelcontextprotocol/tasks`, chunked SSE)
 *    handled by [McpModern] / [McpProtocol] / [McpTasks].
 *  - Legacy `initialize`-based revisions (`2025-06-18`, `2025-03-26`, `2024-11-05`) kept compatible in full here.
 */
internal object Mcp {
    private val VERSIONS = McpProtocol.LEGACY_VERSIONS
    private val RETRYABLE = setOf("CHECKPOINT", "STEP_MISSED", "NOT_FOUND", "AMBIGUOUS", "STALE_ELEMENT",
        "INVALID_STEP", "INVALID_ARGS", "UNKNOWN_OPTION", "UNKNOWN_COMMAND", "NO_CHANGE", "TYPE_FAILED",
        "FOCUS_ELSEWHERE", "APP_NOT_FOUND", "NO_APP", "NO_SCREEN", "NO_FRAME", "BUSY", "QUEUE_TIMEOUT",
        "CONFIRM_PENDING", "NEEDS_CONFIRM", "ASK_PENDING", "REREAD_REQUIRED", "CONTROL_CHANGED",
        "LAUNCH_FAILED", "LAUNCH_NOT_ON_TOP", "INPUT_FAILED", "OUT_OF_BOUNDS", "GESTURE_NEEDS_UNTIL",
        "GESTURE_NEEDS_AREA", "BAD_RULE", "STALE_SCREEN", "SNAP_BACK", "NOT_READ", "NO_SHOT", "TASK_RUNNING")
    private const val PREFIX = "vscreen_"

    // xl/AP: 工具描述 ≤200 字、例子放最前（AP 200 字截断）
    private fun shortDesc(name: String, fallback: String): String {
        val d = when (name) {
            "launch" -> "例: args=红果短剧。打开应用到副屏并返回界面，名字不全可模糊匹配"
            "act" -> "例: args=findtap 签到（滚动查找并点，一次往返）; 或 tap 搜索; type 关键词; key enter。分号打包3-5步；不带args=看屏"
            "look" -> "例: 不带 args。默认只回瘦身无障碍树（文字+可点坐标，省流量提速）；确实要看低清截图时传 --pic（或 --detail normal/high）"
            "done" -> "例: 不带 args。任务做完发这个，副屏闲置关掉省电"
            "apps" -> "例: args=红果。查已装应用，找不准名字时先查"
            "ask" -> "例: args=哪个是签到按钮？让用户在手机上指认/回答"
            "note" -> "例: args=签到在福利页。记住经验；不带 args 列出"
            "stop" -> "例: args=红果短剧。关掉副屏上的应用"
            "release" -> "例: 不带 args。释放副屏并关掉上面的应用"
            "status" -> "例: 不带 args。查副屏/青屿/服务状态，连不上先查这个"
            "events" -> "例: 不带 args。取后台盯梢的事件结果"
            "collect" -> "例: 不带 args。逐页滚动收集列表内容"
            "handoff" -> "例: args=in 红果短剧。把应用在主屏和副屏之间搬"
            "schedule" -> "例: args=07:00。预约定时唤醒副屏做任务"
            "keep" -> "例: 不带 args。后台盯条件（如价格/回复），好了通知"
            "task" -> "例: 不带 args。查长任务进度和结果"
            "tasks" -> "例: 不带 args。看副屏上现在有哪些应用"
            "title" -> "例: args=正在签到。悬浮窗上显示当前在做什么"
            "sound" -> "例: 不带 args。副屏应用声音开关"
            "spots" -> "例: 不带 args。找屏幕上彩色可点区域"
            "fix" -> "例: 不带 args。修复副屏权限/声音等小问题"
            "diag" -> "例: 不带 args。导出诊断信息排查问题"
            "permissions" -> "例: 不带 args。看当前令牌权限"
            "elevate" -> "例: args=money。申请放宽某类权限（用户手机确认）"
            else -> fallback
        }
        return d.take(200)
    }

    private fun lineTool() = JSONObject()
        .put("name", "vscreen")
        .put("description", "例: command=launch 红果短剧。副屏总入口：launch 打开应用、act 点按、look 看屏、done 做完")
        .put("inputSchema", JSONObject()
            .put("\$schema", "https://json-schema.org/draft/2020-12/schema")
            .put("type", "object")
            .put("properties", JSONObject()
                .put("command", JSONObject().put("type", "string").put("description", tr(S.mcp_what_follows_vscreen_e_g))))
            .put("required", JSONArray().put("command")))
        .put("annotations", McpProtocol.lineToolAnnotations())

    // xl11 speed: the tool table is static for the process; build it once instead of on every tools/list.
    private val toolsListCache: JSONArray by lazy { JSONArray(listOf(lineTool()) + typedTools()) }

    internal fun toolsList(): JSONArray = toolsListCache

    private fun typedTools(): List<JSONObject> = CommandSpec.commands.filterNot { it.hidden }.map { c ->
        JSONObject().put("name", PREFIX + c.name)
            .put("description", shortDesc(c.name, c.toolDescription))
            .put("inputSchema", CommandSpec.inputSchema(c))
            .put("annotations", McpProtocol.toolAnnotations(c))
    }

    /** Shared pre-auth check for /mcp used by both ApiServer and PublicServer. */
    fun preAuthCheck(r: ApiServer.Req): ApiServer.Resp? =
        if (r.path == "/mcp" && r.method != "POST") {
            ApiServer.Resp(405, "text/plain; charset=utf-8", "MCP: POST JSON-RPC".toByteArray(), mapOf("Allow" to "POST"))
        } else {
            null
        }

    /** Expose modern request detection for protocol tests. */
    internal fun isModern2026Request(r: ApiServer.Req, msg: JSONObject?): Boolean =
        McpProtocol.isModernRequest(r, msg)

    /** xl/AP: args 形状容错：字符串 / 数组(步骤数组) / 对象{steps|step|actions|text|command} / 别名键 steps/step/actions/text。 */
    internal fun argsText(a: JSONObject): String? {
        fun anyToText(v: Any?): String? = when (v) {
            null, JSONObject.NULL -> null
            is JSONArray -> (0 until v.length()).mapNotNull { anyToText(v.opt(it)) }.joinToString("; ").ifBlank { null }
            is JSONObject -> listOf("steps", "step", "actions", "action", "text", "command", "args", "value")
                .firstNotNullOfOrNull { anyToText(v.opt(it)) }
            else -> v.toString().trim().ifBlank { null }
        }
        return listOf("args", "steps", "step", "actions", "action", "text", "command", "input", "value")
            .firstNotNullOfOrNull { anyToText(a.opt(it)) }
    }

    internal fun resolveToolArgv(p: JSONObject): List<String>? {
        val name = p.optString("name")
        val a = p.optJSONObject("arguments") ?: JSONObject()
        return when {
            name == "vscreen" -> ApiServer.splitCommand((argsText(a) ?: "").trim())
            name.startsWith(PREFIX) -> {
                val c = CommandSpec.of(name.removePrefix(PREFIX)) ?: return null
                CommandSpec.argvOf(c, argsText(a), a)
            }
            else -> null
        }
    }

    fun handle(server: ApiServer, r: ApiServer.Req): ApiServer.Resp {
        val body = r.bodyText.trim()
        if (body.startsWith("[")) {
            val arr = runCatching { JSONArray(body) }.getOrElse { return ApiServer.Resp.json(error(null, -32700, "parse error"), 400) }
            // A whole batch is never a short control. Individual commands acquire their
            // verified session wait budget in runFor before they execute.
            r.admit(HttpAdmission.Lane.NORMAL)?.let { return it }
            val anyModern = McpProtocol.isModernRequest(r, null) || (0 until arr.length()).any { McpProtocol.isModernRequest(r, arr.optJSONObject(it)) }
            if (anyModern) return McpModern.handleBatch(server, r, arr)
            val out = JSONArray()
            val afterSends = ArrayList<() -> Unit>()
            for (i in 0 until arr.length()) one(server, r, arr.optJSONObject(i), null) { fn -> fn?.let { afterSends += it } }?.let { out.put(it) }
            val after: (() -> Unit)? = if (afterSends.isEmpty()) null else ({ afterSends.forEach { quiet("mcp-after-send") { it() } } })
            return (if (out.length() == 0) ApiServer.Resp(202, "text/plain", ByteArray(0)) else ApiServer.Resp.json(out)).withAfterSend(after)
        }
        val msg = runCatching { JSONObject(body) }.getOrElse { return ApiServer.Resp.json(error(null, -32700, "parse error"), 400) }
        val params = msg.optJSONObject("params")
        val method = msg.optString("method")
        val lane = when (method) {
            "ping", "tasks/cancel", "tasks/get" -> HttpAdmission.Lane.CONTROL
            "tools/call" -> {
                val argv = params?.let(::resolveToolArgv)
                when {
                    argv == null -> HttpAdmission.Lane.NORMAL
                    r.accepts("text/event-stream") && params?.optJSONObject("_meta")?.has("progressToken") == true -> HttpAdmission.Lane.WAIT
                    else -> HttpAdmission.command(argv)
                }
            }
            // tasks/get leaves the reserve before an inline terminal payload is rendered.
            else -> HttpAdmission.Lane.NORMAL
        }
        r.admit(lane, if (lane == HttpAdmission.Lane.WAIT) server.sessionOf(r, params?.optJSONObject("arguments")) else null)?.let { return it }
        if (McpProtocol.isModernRequest(r, msg)) return McpModern.handleSingle(server, r, msg)

        // Legacy initialize-based MCP flow.
        val token = msg.optJSONObject("params")?.optJSONObject("_meta")?.opt("progressToken")
        if (msg.optString("method") == "tools/call" && token != null && token != JSONObject.NULL && r.accepts("text/event-stream")) return ApiServer.Resp.sse { em ->
            var n = 0
            var after: (() -> Unit)? = null
            val res = one(server, r, msg, { line ->
                quiet("mcp-progress") { em.send("message", JSONObject().put("jsonrpc", "2.0").put("method", "notifications/progress")
                    .put("params", JSONObject().put("progressToken", token).put("progress", ++n).put("message", line)).toString()) }
            }) { fn -> if (fn != null) after = fn }
            if (res != null) quiet("mcp-result") { em.send("message", res.toString()) }
            after?.let { quiet("mcp-sse-after-send") { it() } }
        }
        var after: (() -> Unit)? = null
        val res = one(server, r, msg, null) { fn -> if (fn != null) after = fn } ?: return ApiServer.Resp(202, "text/plain", ByteArray(0))
        val headers = if (msg.optString("method") == "initialize") mapOf("Mcp-Session-Id" to java.util.UUID.randomUUID().toString()) else emptyMap()
        return ApiServer.Resp.json(res, 200, headers).withAfterSend(after)
    }

    /** null for notifications (no response). */
    private fun one(server: ApiServer, r: ApiServer.Req, m: JSONObject?, onStep: ((String) -> Unit)?, onAfterSend: (((() -> Unit)?) -> Unit)? = null): JSONObject? {
        if (m == null) return error(null, -32600, "invalid request")
        val id = m.opt("id")
        val method = m.optString("method")
        if (id == null || id == JSONObject.NULL) return null
        val p = m.optJSONObject("params") ?: JSONObject()
        return when (method) {
            "initialize" -> {
                val want = p.optString("protocolVersion")
                val chosen = if (want in VERSIONS) want else VERSIONS.first()
                val ci = p.optJSONObject("clientInfo")
                val clientLabel = ci?.let {
                    listOfNotNull(it.optString("name").takeIf { s -> s.isNotBlank() }, it.optString("version").takeIf { s -> s.isNotBlank() })
                        .joinToString("/")
                }?.takeIf { it.isNotBlank() } ?: r.headers["user-agent"]?.take(48)
                McpDiag.recordHandshake(if (r.viaPublic) "public" else "local", chosen, clientLabel)
                result(id, JSONObject()
                    .put("protocolVersion", chosen)
                    .put("capabilities", JSONObject().put("tools", JSONObject().put("listChanged", false)))
                    .put("serverInfo", JSONObject().put("name", "agent-vscreen").put("version", BuildConfig.VERSION_NAME))
                    .put("instructions", McpProtocol.serverInstructions()))
            }
            "ping" -> result(id, JSONObject())
            "tools/list" -> result(id, JSONObject().put("tools", toolsList()))
            "tools/call" -> {
                val argv = resolveToolArgv(p) ?: return error(id, -32602, "unknown tool ${p.optString("name")}")
                val a = p.optJSONObject("arguments") ?: JSONObject()
                val session = server.sessionOf(r, a)
                val reqId = p.optJSONObject("_meta")?.optString("requestId")?.trim()?.takeIf { it.isNotEmpty() }?.take(64)
                val (res, replayed) = server.runFor(r, argv, session, reqId, onStep)
                onAfterSend?.invoke(res.afterSend)
                val out = toolResult(server, res, replayed, session)
                McpDiag.recordToolReply(
                    via = if (r.viaPublic) "public" else "local",
                    protocol = r.headers["mcp-protocol-version"]?.takeIf { it.isNotBlank() } ?: "legacy",
                    tool = p.optString("name").ifBlank { argv.firstOrNull() ?: "?" },
                    content = out.optJSONArray("content"),
                    isError = out.optBoolean("isError"),
                )
                result(id, out)
            }
            "resources/list" -> result(id, JSONObject().put("resources", JSONArray()))
            "prompts/list" -> result(id, JSONObject().put("prompts", JSONArray()))
            else -> error(id, -32601, "method not found: $method")
        }
    }

    internal fun toolResult(server: ApiServer, res: NativeOffloadResult, replayed: Boolean, session: String?): JSONObject {
        val shots = ShotStore.refs(res.output)
        val sent = ImagePolicy.pick(res, shots)
        val content = JSONArray().put(JSONObject().put("type", "text"))
        val attachment = LinkedHashMap<String, String>()
        var imgBytes = 0L
        for (n in sent) {
            val f = ShotStore.file(server.ctxFiles(), ImagePolicy.sendName(server.ctxFiles(), res, n)) ?: continue
            if (imgBytes + f.length() > 1_200_000L) continue // xl9: Base64 后约 1.6MB，给文字与 structuredContent 留足 <2MB 余量
            val bytes = runCatching { f.readBytes() }.getOrNull() ?: continue
            imgBytes += bytes.size
            // content[0] is the text, so the first attached image is content[1], i.e. picture 1.
            attachment[n] = tr(S.mcp_picture_attached, content.length())
            content.put(JSONObject().put("type", "image").put("mimeType", "image/jpeg").put("data", Base64.encodeToString(bytes, Base64.NO_WRAP)))
        }
        var text = ShotStore.IN_TEXT.replace(res.output) { attachment[it.groupValues[1]] ?: ImagePolicy.leftOut() }
        if (res.exitCode == 0) text = ReceiptDiff.compress(session, text) // xl31: delta receipt when screen barely changed
        // xl/AP: 结果文本前 6000 字含结论+元素清单；图片说明自带在文本里；总回复 <2MB（图片在下面按预算截）
        if (text.length > 6000) {
            val nowAt = text.indexOf("[Now]").takeIf { it >= 0 } ?: text.indexOf("【现在】").takeIf { it >= 0 } ?: -1
            text = if (nowAt in 1..3000) text.take(4000) + "\n…(后面省略，需要细节用 vscreen_look)"
            else if (nowAt > 0) text.take(2000) + "\n…\n" + text.substring(nowAt).take(3800) + "\n…(省略，需要细节用 vscreen_look)"
            else text.take(4000) + "\n…(后面省略，需要细节用 vscreen_look)"
        }
        val retryable = res.exitCode != 0 && res.codeOrDefault in RETRYABLE
        if (retryable) text = "未完成，可调整重试：${res.codeOrDefault}。下一步：先 vscreen_look 看当前屏幕，换写法/换找法再试，不要原样重试。\n" + text
        else if (res.exitCode != 0) text = "失败：${res.codeOrDefault}。\n" + text
        content.getJSONObject(0).put("text", text)
        // MCP already sends inline images, including on public servers without a /shot route. Reuse the actual
        // attachment labels instead of leaking internal names, inventing URLs, or adding more image bytes.
        val structured = res.data?.let { projectShotRefs(it) { name -> attachment[name] ?: JSONObject.NULL } } ?: JSONObject()
        structured.put("ok", res.exitCode == 0).put("code", res.codeOrDefault).put("exit", res.exitCode)
            .put("next", if (res.exitCode == 0) "none" else com.kilon.agentvscreen.cmd.Codes.next(res.codeOrDefault))
            .put("returned_at", res.data?.optLong("returned_at")?.takeIf { it > 0L } ?: System.currentTimeMillis())
        if (replayed) structured.put("replayed", true)
        val meter = com.kilon.agentvscreen.core.Meter.of(
            text,
            com.kilon.agentvscreen.core.Meter.sentDimensions(server.ctxFiles(), res, sent),
            structured = structured.toString(),
        )
        structured.put("meter", meter.json())
        // xl/AP: 可重试错误 isError=false（AP 不会当工具坏了放弃）；真失败才 isError=true
        return JSONObject().put("content", content).put("structuredContent", structured)
            .put("isError", res.exitCode != 0 && res.codeOrDefault !in RETRYABLE)
    }

    private fun result(id: Any, r: JSONObject) = McpProtocol.jsonRpcResult(id, r)
    private fun error(id: Any?, code: Int, msg: String) = McpProtocol.jsonRpcError(id, code, msg)
}

/**
 * Passive ring buffer of recent MCP handshakes and `tools/call` content-block shapes (block types & byte sizes only;
 * never screen text or base64 data) so diagnostics prove whether `type: "image"` blocks were actually sent on the wire.
 */
internal object McpDiag {
    private const val MAX = 16
    private val fmt = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.ROOT)
    private val lock = Any()
    private val handshakes = ArrayDeque<String>()
    private val replies = ArrayDeque<String>()

    fun recordHandshake(via: String, protocol: String, client: String?) {
        val who = client?.let { com.kilon.agentvscreen.host.LogDigest.scrub(it).take(48) } ?: "-"
        val line = "${fmt.format(java.util.Date())} [$via] proto=$protocol client=$who"
        synchronized(lock) {
            if (handshakes.size >= 6) handshakes.removeFirst()
            handshakes.addLast(line)
        }
    }

    fun recordToolReply(via: String, protocol: String, tool: String, content: JSONArray?, isError: Boolean) {
        val blocks = buildList {
            if (content != null) {
                for (i in 0 until content.length()) {
                    val o = content.optJSONObject(i) ?: continue
                    val type = o.optString("type", "?")
                    when (type) {
                        "image" -> {
                            val mime = o.optString("mimeType", "image/*")
                            val b64Len = o.optString("data").length
                            val rawBytes = (b64Len * 3L) / 4L
                            add("$mime(${formatBytes(rawBytes)})")
                        }
                        "text" -> add("text(${formatBytes(o.optString("text").toByteArray(Charsets.UTF_8).size.toLong())})")
                        else -> add(type)
                    }
                }
            }
        }.ifEmpty { listOf("empty") }.joinToString(", ")
        val err = if (isError) " ERROR" else ""
        val line = "${fmt.format(java.util.Date())} [$via/$protocol] $tool -> [$blocks]$err"
        synchronized(lock) {
            if (replies.size >= MAX) replies.removeFirst()
            replies.addLast(line)
        }
    }

    private fun formatBytes(b: Long): String = when {
        b >= 1024 -> String.format(java.util.Locale.ROOT, "%.1fKiB", b / 1024.0)
        else -> "${b}B"
    }

    fun summary(maxReplies: Int = 10): String = synchronized(lock) {
        if (handshakes.isEmpty() && replies.isEmpty()) return ""
        buildString {
            if (handshakes.isNotEmpty()) {
                appendLine("handshakes:")
                handshakes.forEach { appendLine("  $it") }
            }
            if (replies.isNotEmpty()) {
                appendLine("recent tools/call replies:")
                replies.takeLast(maxReplies).forEach { appendLine("  $it") }
            }
        }.trimEnd()
    }

    internal fun resetForTest() = synchronized(lock) {
        handshakes.clear()
        replies.clear()
    }
}
