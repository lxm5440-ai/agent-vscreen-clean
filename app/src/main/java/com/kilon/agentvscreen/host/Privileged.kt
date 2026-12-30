package com.kilon.agentvscreen.host

import com.kilon.agentvscreen.S
import android.app.Application
import android.content.Context
import com.kilon.agentvscreen.tr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 1.4.2-beta3: the ONE source of privilege. Everything that needs the shell (screens, input, commands, setup grants)
 * asks here, never Shizuku or root directly.
 *
 * Two ways in, chosen by the user, one at a time:
 *  - [Via.SHIZUKU]: Shizuku / Sui / AXManager hosts the screen service and spawns commands ([ShizukuManager]).
 *  - [Via.ROOT]: `su` starts the same screen service and commands run through it ([RootBackend]); Shizuku is not
 *    needed at all.
 * The state has the same four values either way, so readiness, setup and the agent-facing checks need no branch.
 */
object Privileged {
    enum class Via(val key: String) { SHIZUKU("shizuku"), ROOT("root") }

    data class Snapshot(
        val via: Via,
        val state: ShizukuManager.State,
        /** What is serving, for status rows: "Shizuku v13", "Sui", "Root（shell）" … */
        val label: String = "",
    )

    private const val PREFS = "privilege"
    private const val K_VIA = "via"

    @Volatile private var prefs: android.content.SharedPreferences? = null
    @Volatile var via: Via = Via.SHIZUKU; private set

    private val _snapshot = MutableStateFlow(Snapshot(Via.SHIZUKU, ShizukuManager.State.NOT_INSTALLED))
    val snapshot: StateFlow<Snapshot> = _snapshot.asStateFlow()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Synchronized fun init(app: Application) {
        if (prefs != null) return
        val p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        via = Via.SHIZUKU // 精简版只用青屿/Shizuku
        ShizukuManager.init(app)
        RootBackend.init { recompute() }
        RootBackend.remember(app)
        scope.launch { ShizukuManager.snapshot.collect { recompute() } }
        // Root 模式已停用
        recompute()
    }

    fun isReady(): Boolean = _snapshot.value.state == ShizukuManager.State.READY

    /** True when Root was authorized and intentionally stopped for on-demand sleep (or waking back up from it). */
    fun isRootSleeping(): Boolean = false

    /** Restart Root when it is sleeping on demand (or also from IDLE when coming back from Off). */
    fun wakeRootIfNeeded(ctx: Context, reason: String, includeIdle: Boolean = false) { /* Root 已停用 */ }

    internal fun setViaForTest(next: Via) {
        via = next
        recompute()
    }

    fun refresh() {
        ShizukuManager.refresh()
        recompute()
    }

    /**
     * Switch the way in. The old service's screen is released and, for root, the old process is stopped (it gives
     * the sound back and closes its screens); the new way starts at once (root asks the root manager the first time).
     */
    fun choose(ctx: Context, next: Via) { if (via != Via.SHIZUKU) { via = Via.SHIZUKU; prefs?.edit()?.putString(K_VIA, Via.SHIZUKU.key)?.apply(); recompute() } }

    internal fun launchShell(request: String) {
        check(via == Via.SHIZUKU && ShizukuManager.isReady())
        ShizukuManager.launchShell(request)
    }

    fun runProcess(argv: Array<String>, env: Array<String>? = null, cwd: String? = null, timeoutMs: Long = 5_000L): ShizukuManager.ProcessResult =
        when (via) {
            Via.SHIZUKU -> ShizukuManager.runProcess(argv, env, cwd, timeoutMs)
            Via.ROOT -> com.kilon.agentvscreen.core.VScreenRemoteDisplay.exec(argv, env, cwd, timeoutMs)
        }

    /** The way in's name, for messages ("Shizuku 不可用" / "AXManager 不可用" / "Root 不可用"). */
    fun name(): String = when (via) { Via.SHIZUKU -> ShizukuManager.providerLabel() ?: "青屿"; Via.ROOT -> "Root" }

    /** Why it is not ready and what the user does, in one sentence. */
    fun notReadyHint(): String = when (via) {
        Via.ROOT -> when (RootBackend.phase) {
            RootBackend.Phase.STARTING -> tr(S.privileged_starting_the_screen_service_with)
            RootBackend.Phase.SLEEPING -> tr(S.service_control_starts_when_an_agent_uses)
            else -> RootBackend.lastError ?: tr(S.privileged_not_started_with_root_yet)
        }
        Via.SHIZUKU -> when (ShizukuManager.snapshot.value.state) {
            ShizukuManager.State.NOT_INSTALLED -> tr(S.privileged_shizuku_or_a_compatible_fork)
            ShizukuManager.State.NOT_RUNNING -> ShizukuManager.missingBinderHint()
            ShizukuManager.State.NEED_PERMISSION -> tr(S.privileged_agent_vscreen_has_no_permission, name())
            ShizukuManager.State.READY -> ""
        }
    }

    fun diagnostics(ctx: Context): String =
        "Privilege: via=${via.key} state=${_snapshot.value.state} label=${_snapshot.value.label}\n" +
            ShizukuManager.diagnostics(ctx) + "\n" + RootBackend.diagnostics()

    @Volatile private var announced = false

    private fun recompute() {
        val next = when (via) {
            Via.SHIZUKU -> {
                val s = ShizukuManager.snapshot.value
                val provider = ShizukuManager.providerLabel() ?: "青屿"
                val label = when {
                    s.state != ShizukuManager.State.READY -> ""
                    s.isSui -> "Sui"
                    s.version > 0 -> "$provider v${s.version}"
                    else -> provider
                }
                Snapshot(via, s.state, label)
            }
            Via.ROOT -> Snapshot(via, rootState(RootBackend.phase, RootBackend.binder?.isBinderAlive == true),
                if (RootBackend.binder != null) "Root" + if (RootBackend.uid == 2000) tr(S.privileged_as_shell) else "" else "")
        }
        val prev = _snapshot.value
        _snapshot.value = next
        // The first reading is logged too (it equals the placeholder when Shizuku is missing): support and CI read it.
        if (!announced || prev.via != next.via || prev.state != next.state) AppLogger.info("Privileged", "via=${next.via.key} state=${next.state} ${next.label}")
        if (prev.via != next.via || prev.state != next.state) HostService.server?.onPrivilegeChanged()
        announced = true
    }

    /** The root phase in the shared four states. Pure, for tests. */
    internal fun rootState(phase: RootBackend.Phase, alive: Boolean): ShizukuManager.State = when {
        alive -> ShizukuManager.State.READY
        phase == RootBackend.Phase.NO_SU -> ShizukuManager.State.NOT_INSTALLED
        phase == RootBackend.Phase.STARTING || phase == RootBackend.Phase.FAILED || phase == RootBackend.Phase.SLEEPING -> ShizukuManager.State.NOT_RUNNING
        else -> ShizukuManager.State.NEED_PERMISSION
    }
}
