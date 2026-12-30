package com.kilon.agentvscreen.cmd

/**
 * xl6: one-line page verdict put FIRST in every screen reply.
 * Real-device failure: AP truncates long MCP replies and the model could not tell whether
 * sign-in was done, so it looped launch -> act -> look -> done -> launch for 60 steps.
 * The first line now says: app, page, sign-in state, and the single next step.
 * Pure Kotlin (no Android deps) so it is unit-testable. No per-app hardcoding: generic
 * sign-in / popup / loading vocabulary only.
 */
object PageState {
    data class Verdict(val header: String, val signIn: String, val next: String)

    private val DONE_WORDS = listOf("已签到", "签到成功", "今日已签", "今天已签", "已打卡", "打卡成功", "明日再来", "明天再来")
    private val TODO_WORDS = listOf("立即签到", "去签到", "马上签到", "签到领", "点击签到", "签到打卡", "立即打卡", "去打卡")
    private val POPUP_WORDS = listOf("恭喜", "开通会员", "立即开通", "广告", "领取奖励", "限时")
    private val CLOSE_WORDS = listOf("关闭", "取消", "以后再说", "跳过", "暂不", "知道了")
    private val LOADING_WORDS = listOf("加载中", "请稍候", "正在加载")

    fun analyze(texts: List<String>, clickable: List<String>, appLabel: String?, title: String?): Verdict {
        val clean = texts.map { ScreenText.clean(it, maxLen = 40) }.filter { it.isNotEmpty() }.distinct()
        val click = clickable.map { ScreenText.clean(it, maxLen = 40) }.filter { it.isNotEmpty() }.distinct()
        val all = clean.joinToString(" ")
        val app = ScreenText.clean(appLabel.orEmpty(), maxLen = 24).ifEmpty { "?" }
        val page = ScreenText.clean(title.orEmpty(), maxLen = 24)

        val streak = Regex("连签\\s*\\d+\\s*天").find(all)?.value
        val doneWord = DONE_WORDS.firstOrNull { it in all }
        val todoBtn = click.firstOrNull { c -> TODO_WORDS.any { it in c } }
            ?: click.firstOrNull { it == "签到" || it == "打卡" }
        val signRelated = "签到" in all || "打卡" in all || "福利" in all
        val closeBtn = click.firstOrNull { c -> CLOSE_WORDS.any { c == it || c.startsWith(it) } }
        val popup = closeBtn != null && POPUP_WORDS.any { it in all }
        val loading = LOADING_WORDS.any { it in all } && clean.size <= 6

        val (signIn, next) = when {
            doneWord != null -> ("已完成（$doneWord${streak?.let { "，$it" } ?: ""}）" to
                "签到已完成，汇报用户后发 vscreen_done，不要再 launch 同一应用")
            todoBtn != null -> ("未签到，有按钮「$todoBtn」" to
                "act tap $todoBtn，然后 look 核对出现已签到；任务没完成前不要 done")
            popup -> ("有弹窗挡着" to "先 act tap $closeBtn 关弹窗，再 look；不要 done")
            loading -> ("页面加载中" to "wait 2 秒后 look，不要重复 launch，不要 done")
            signRelated -> ("没看到签到按钮" to
                "act scroll down 后 look 还没有就 tap 福利或进我的/个人中心找；不要 done，不要重复 launch")
            clean.isEmpty() -> ("没读到文字" to "look 再看一次；还空就 act 不带步骤看元素表；不要 done")
            else -> ("无签到相关" to "按目标 act；任务没完成前不要 done，不要重复 launch 已打开的应用")
        }
        val pagePart = if (page.isNotEmpty() && page != app) " 页面=$page" else ""
        val header = "【状态】应用=$app$pagePart 签到=$signIn 下一步=$next"
        return Verdict(header.take(220), signIn, next)
    }

    // ── done / launch loop guard ─────────────────────────────────────────────
    @Volatile private var lastDonePkg: String? = null
    @Volatile private var lastDoneAtMs: Long = 0L
    @Volatile private var lastLaunchPkg: String? = null
    @Volatile private var lastLaunchAtMs: Long = 0L

    fun noteDone(pkg: String?, nowMs: Long) {
        if (!pkg.isNullOrBlank()) { lastDonePkg = pkg; lastDoneAtMs = nowMs }
    }

    fun noteLaunch(pkg: String, nowMs: Long) { lastLaunchPkg = pkg; lastLaunchAtMs = nowMs }

    /** True when relaunching [pkg] right now would just reopen the page already showing. */
    fun relaunchIsLoop(pkg: String, nowMs: Long, windowMs: Long = 180_000L): Boolean =
        (pkg == lastDonePkg && nowMs - lastDoneAtMs in 0..windowMs) ||
            (pkg == lastLaunchPkg && nowMs - lastLaunchAtMs in 0..windowMs)

    internal fun resetForTest() {
        lastDonePkg = null; lastDoneAtMs = 0L; lastLaunchPkg = null; lastLaunchAtMs = 0L
        tasks.clear()
    }

    // ── xl6 task state machine ───────────────────────────────────────────────
    // One task = one session, fixed flow: 打开(launch) -> 读屏(look) -> 点目标(act)
    // -> 验证(look/act核对) -> 完成或失败明说(done). Hard cap so a confused model
    // must wrap up instead of looping (real device: 60 steps, never finished).
    const val MAX_TASK_STEPS = 12
    class Task(var steps: Int = 0, var phase: String = "打开", var pkg: String? = null, var startedMs: Long = 0L)
    private val tasks = HashMap<String, Task>()

    /** Record one tool call in [sid]'s task; returns progress text for the reply header. */
    @Synchronized
    fun step(sid: String, command: String, pkg: String?, nowMs: Long): String {
        val t = tasks.getOrPut(sid) { Task(startedMs = nowMs) }
        if (nowMs - t.startedMs > 900_000L) { t.steps = 0; t.startedMs = nowMs }
        t.steps++
        if (!pkg.isNullOrBlank()) t.pkg = pkg
        t.phase = when (command) {
            "launch" -> "打开"
            "look" -> if (t.steps <= 2) "读屏" else "验证"
            "act" -> "点目标"
            "done" -> "收尾"
            else -> t.phase
        }
        val over = t.steps >= MAX_TASK_STEPS
        return if (over) "任务第${t.steps}步/$MAX_TASK_STEPS 阶段=${t.phase} ⚠已到步数上限：立即收尾，成功汇报结果、没成功明说卡在哪，然后 done，不要再试"
        else "任务第${t.steps}步/$MAX_TASK_STEPS 阶段=${t.phase}"
    }

    @Synchronized fun endTask(sid: String) { tasks.remove(sid) }
    @Synchronized fun taskSteps(sid: String): Int = tasks[sid]?.steps ?: 0
}
