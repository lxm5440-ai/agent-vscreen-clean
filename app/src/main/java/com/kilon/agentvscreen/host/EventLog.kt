package com.kilon.agentvscreen.host

import android.content.Context
import android.os.Build
import android.os.SystemClock
import com.kilon.agentvscreen.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * xl26: categorized event log for the faults that kept needing a logcat nobody could grab:
 * black/flat frames (with luminance), focus steals, IME state, connection timings/timeouts,
 * reconnects and crashes. One line per event, wall-clock timestamp with milliseconds plus
 * elapsedRealtime, rolling file files/logs/events.log (+ .1). Viewable in Diagnostics,
 * included in the diagnostics report, exportable as one full package.
 * Repeated identical events inside [DEDUPE_MS] are counted, not rewritten (no flooding).
 */
object EventLog {
    enum class Kind { FRAME, FOCUS, IME, CONN, RECONNECT, CRASH }

    private const val DEDUPE_MS = 3_000L
    private const val MAX_BYTES = 2_000_000L

    @Volatile private var file: File? = null
    private val changes = MutableStateFlow(0L)
    val revision = changes.asStateFlow()
    private val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private val lastAt = HashMap<String, Long>()
    private val suppressed = HashMap<String, Int>()

    @Synchronized fun init(ctx: Context) {
        file = File(ctx.filesDir, "logs").apply { mkdirs() }.let { File(it, "events.log") }
        changes.value++
    }

    fun frame(msg: String) = note(Kind.FRAME, msg)
    fun focus(msg: String) = note(Kind.FOCUS, msg)
    fun ime(msg: String) = note(Kind.IME, msg)
    fun conn(msg: String) = note(Kind.CONN, msg)
    fun reconnect(msg: String) = note(Kind.RECONNECT, msg)
    fun crash(msg: String) = note(Kind.CRASH, msg, force = true)

    @Synchronized fun note(kind: Kind, msg: String, force: Boolean = false) {
        val f = file ?: return
        val now = System.currentTimeMillis()
        val key = "${kind.name}|$msg"
        if (!force) {
            val prev = lastAt[key]
            if (prev != null && now - prev < DEDUPE_MS) {
                suppressed[key] = (suppressed[key] ?: 0) + 1
                return
            }
        }
        val extra = suppressed.remove(key)?.let { " (x${it + 1} in ${DEDUPE_MS}ms)" } ?: ""
        lastAt[key] = now
        runCatching {
            if (f.length() > MAX_BYTES) {
                val old = File(f.parentFile, "events.1.log")
                old.delete(); f.renameTo(old)
            }
            f.appendText("${fmt.format(Date(now))} [${kind.name}] up=${SystemClock.elapsedRealtime()}ms $msg$extra\n")
            changes.value++
        }
        AppLogger.info("Event/${kind.name}", msg)
    }

    /** Last [lines] events, chronological. */
    fun tail(lines: Int = 300): String = synchronized(this) {
        val f = file ?: return ""
        RollingLogTail.newest(listOf(f, File(f.parentFile, "events.1.log")), lines)
    }.asReversed().joinToString("\n")

    fun counts(): String {
        val text = tail(2_000)
        if (text.isBlank()) return "no events recorded"
        return Kind.entries.joinToString(" ") { k -> "${k.name}=${text.lineSequence().count { it.contains("[${k.name}]") }}" }
    }

    /** One exportable package: header, counts, all recent events, app log tail, last crash. */
    fun exportPackage(): String = buildString {
        appendLine("Agent-VScreen full log package")
        appendLine("exported=${fmt.format(Date())} version=${BuildConfig.VERSION_NAME}/${BuildConfig.VERSION_CODE}")
        appendLine("device=${Build.MANUFACTURER} ${Build.MODEL} android=${Build.VERSION.RELEASE} sdk=${Build.VERSION.SDK_INT}")
        appendLine("events: ${counts()}")
        appendLine()
        appendLine("== events (frame luminance / focus / ime / connection / reconnect / crash) ==")
        appendLine(tail(2_000).ifBlank { "(none)" })
        appendLine()
        appendLine("== last crash ==")
        appendLine(CrashStore.latest()?.formatted(40) ?: "(none recorded)")
        appendLine()
        appendLine("== app log (last 300 lines) ==")
        appendLine(AppLogger.tail(300).ifBlank { "(none)" })
    }
}
