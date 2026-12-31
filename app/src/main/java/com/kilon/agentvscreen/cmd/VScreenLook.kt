package com.kilon.agentvscreen.cmd

import com.kilon.agentvscreen.S
import com.kilon.agentvscreen.core.BackgroundOperation
import com.kilon.agentvscreen.core.BackgroundOperation.ActionError
import com.kilon.agentvscreen.core.Clock
import com.kilon.agentvscreen.core.VScreenPerception
import com.kilon.agentvscreen.core.VScreenShell
import com.kilon.agentvscreen.tr

// [vscreen] 1.4.0-beta2: one image request.
//
// Pictures used to come from seven places, each with its own size, quality, count and layout, and options that meant
// the same thing under different names (frames --big, zoom --scale, nothing at all for the reply picture). Every fix
// in one place drifted from the others. Now a picture is always a request with the same few parameters:
//   what     nothing = the screen now; x1,y1,x2,y2 = a region; --last / --from / --to = a stretch of the recording
//   how many --count, --every (a stretch)
//   detail   --detail low | normal | high (size and JPEG quality together; frames --big = high)
//   layout   --layout auto | single | strip | grid CxR (a stretch: how cells are put on pictures)
//   marks    --marks on | off (coordinate ruler, action rings)
//   page     --page N (a stretch that needs more pictures than one reply carries)
// and one budget: a reply that comes by itself carries one compact picture, only when something changed (api/
// ImagePolicy); a `look` carries what it asked for, up to [LookBudget.MAX_PICS] pictures / [LookBudget.MAX_BYTES],
// and says what is left and how to get it. `zoom` and `frames` are the same request written the old way.

/** Size and quality together: what "clearer" means for every kind of picture. */
internal enum class Detail(val key: String, val use: com.kilon.agentvscreen.core.Pictures.Use, val cellSide: Int, val zoomSide: Int) {
    LOW("low", com.kilon.agentvscreen.core.Pictures.Use.LOOK_LOW, 240, 768),
    NORMAL("normal", com.kilon.agentvscreen.core.Pictures.Use.LOOK, 360, 1280),
    HIGH("high", com.kilon.agentvscreen.core.Pictures.Use.LOOK_HIGH, 560, 2048);
    val quality: Int get() = use.quality
    val nowSide: Int get() = use.side
    companion object {
        fun of(args: OffloadArgs): Detail = args.get("detail")?.let { v -> entries.firstOrNull { it.key == v.lowercase() }
            ?: LOW } // xl23: 默认低清省传输，显式传 normal/high 再升档
            ?: if (args.hasFlag("big")) HIGH else LOW
    }
}

/** How a stretch's cells are put on pictures: [per] cells a picture, [cols] columns (null = by orientation). */
internal class Layout(val per: Int?, val cols: Int?) {
    companion object {
        fun of(args: OffloadArgs): Layout {
            // 1.4.0-beta3: one token (`3x4`). beta2 documented `grid 3x4`, which a shell splits in two: `3x4` then
            // landed among the positionals and was refused as a region.
            val v = args.get("layout")?.lowercase()?.replace(" ", "")?.trim() ?: return Layout(null, null)
            Regex("^(?:grid)?(\\d{1,2})[x×*](\\d{1,2})$").matchEntire(v)?.let { m ->
                val c = m.groupValues[1].toInt().coerceIn(1, 8); val r = m.groupValues[2].toInt().coerceIn(1, 8)
                return Layout(c * r, c)
            }
            return when (v) {
                "auto" -> Layout(null, null)
                "single" -> Layout(1, 1)
                "strip" -> Layout(6, 6)
                else -> Layout(null, null) // xl8: 坏 layout 丢弃
            }
        }
    }
}

private val REGION = Regex("^-?\\d+(\\.\\d+)?(,-?\\d+(\\.\\d+)?){3}$")

internal object LookBudget {
    const val MAX_PICS = 8
    const val MAX_BYTES = 3_000_000L
}

internal fun OffloadArgs.marks(): Boolean = when (get("marks")?.lowercase()) { null, "on", "true", "1" -> true; "off", "false", "0" -> false
    else -> true } // xl8: 坏 marks 丢弃

internal fun OffloadArgs.isReplay(): Boolean = get("last", "from", "to", "count", "every", "page") != null

/** `look [x1,y1,x2,y2] [--last|--from|--to|--count|--every|--page] [--detail] [--layout] [--marks]`. [as]: zoom or frames when called by their old names. */
internal fun VScreenOffloadHandler.lookCmd(sid: String?, args: OffloadArgs, `as`: String = "look"): NativeOffloadResult {
    if (args.hasFlag("field") || args.get("field") != null) return readField(sid, args)
    // xl8: 非区域参数（模型写「签到页/current/红果」）直接看当前屏，不报错未执行。
    val region = args.positional.firstOrNull()?.takeIf { REGION.matches(it.replace(" ", "")) }
    try { BackgroundOperation.requireNotParked(sid) } catch (e: ActionError) {
        if (e.code in setOf("APP_PARKED", "NO_SCREEN", "NO_APP"))
            return NativeOffloadResult(0, "【状态】副屏还没打开应用（" + e.code + "）。下一步: 先 vscreen_launch 打开应用，再 look。不要原样重试 look。\n", "OK",
                org.json.JSONObject().put("page_state", "no_screen").put("next_step", "launch"))
        throw e
    }
    val stretch = `as` == "frames" || args.isReplay()
    return when {
        region != null && stretch -> zoomCmd(sid, args) // xl8: 区域+回放参数并存时优先看区域，不报错
        // 1.4.0-beta5: a scale alone means the whole screen at that scale (beta4 refused `zoom --scale 1.5`).
        region != null || args.get("scale") != null -> zoomCmd(sid, args)
        `as` == "zoom" -> throw ActionError("INVALID_ARGS", "look x1,y1,x2,y2 [--detail high]")
        stretch -> framesCmd(sid, args)
        else -> lookNow(sid, args)
    }
}

/** The screen now, as asked (detail, ruler on or off), with no stretch strip. */
private fun VScreenOffloadHandler.lookNow(sid: String?, args: OffloadArgs): NativeOffloadResult {
    val s = sid ?: return NativeOffloadResult(0, "【状态】副屏会话未建立。下一步: 先 vscreen_launch 打开应用。\n", "OK",
        org.json.JSONObject().put("page_state", "no_session").put("next_step", "launch"))
    val detail = Detail.of(args); val marks = args.marks()
    return BackgroundOperation.agentAction(s, null, isRead = true, describe = tr(S.vscreen_look_look_at_the_screen)) { d ->
        // xl6: look must return words, not only a picture — a text model (or a client that drops
        // images / truncates) otherwise cannot judge the page and loops. State header first.
        val snap = snapshot(d)
        val readable = snap.els.filter { !it.placeholder && it.text.isNotBlank() }.distinctBy { it.text }.take(40)
        // xl23: default to slim a11y text+coords; attach low-res image only on demand (--pic/--detail/--marks/--big) or when <3 texts exist.
        val wantPic = args.hasFlag("pic") || args.hasFlag("image") || args.hasFlag("big") ||
            args.get("detail") != null || args.get("marks") != null || readable.size < 3
        val frame = if (wantPic) (snap.frame ?: freshFrameOf(d)) else null
        val ref = if (wantPic && frame != null) picture(s, d, frame, null, "look", emptyList(), detail, marks) else null
        val hint = if (ref == null) null else KeptRecall.lookHint(
            s, VScreenShell.topPackage(d.displayId), d.displayId, Clock.monoMs(), VScreenPerception.mask(d.displayId)?.mostly == true,
        )
        val pkg = snap.activity?.substringBefore('/')
        val verdict = PageState.analyze(
            snap.els.filter { !it.placeholder }.map { it.text },
            snap.els.filter { it.clickable && !it.placeholder }.map { it.text },
            pkg?.let { com.kilon.agentvscreen.core.VScreenKnowledge.label(it) ?: it },
            null,
        ).let { v -> v.copy(header = v.header + " " + PageState.step(s, "look", pkg, System.currentTimeMillis())) }
        val words = readable.joinToString("\n") { el ->
            val clean = ScreenText.clean(el.text, maxLen = 60)
            if (el.clickable) "[可点](${el.box.centerX()},${el.box.centerY()}) $clean" else clean
        }
        val picLine = when {
            ref != null -> tr(S.vscreen_look_the_screen_now, detail.key) + ref
            !wantPic -> "【画面】已省略（默认瘦身无障碍树+坐标；要看低清图加 --pic）"
            else -> tr(S.vscreen_look_the_screen_now, detail.key) + tr(S.vscreen_look_not_saved)
        }
        val body = (if (args.hasFlag("full")) "【全文】" else "") + verdict.header + "\n" + picLine +
            (if (words.isEmpty()) "\n（没读到文字）" else "\n【屏幕文字】\n$words") +
            hint?.let { "\n$it" }.orEmpty()
        NativeOffloadResult(0, body.trimEnd() + "\n", "OK",
            org.json.JSONObject().put("page_state", verdict.header).put("sign_in", verdict.signIn).put("next_step", verdict.next))
    }
}
