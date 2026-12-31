package com.kilon.agentvscreen.core

/**
 * xl30: session lease for the one background screen (own design, idea borrowed from
 * independent-session/lease models: a lease is only as strong as the work behind it).
 *
 * Before, a session that had merely gone quiet kept the screen for the whole quiet
 * window (3 min): the same agent opening a new conversation met BUSY from its own
 * previous conversation and could not act at all. Now:
 *  - an owner with a command actually running keeps the screen (real BUSY);
 *  - a quiet owner yields at once to a new session of the same principal (same token:
 *    the user just switched conversations, it is still their agent);
 *  - a quiet owner whose turn record is gone (desync/stale lease) yields to anyone;
 *  - a quiet owner still blocks a different principal until its quiet window ends,
 *    so two different agents do not steal a page from each other mid-thought;
 *  - the user holding the screen (takeover / manual) is never preempted.
 */
internal object SessionLease {
    enum class Decision { SAME_OWNER, BUSY, PREEMPT_QUIET, ADOPT_IDLE }

    fun decide(
        owner: String?,
        sid: String,
        ownerInTurn: Boolean,
        ownerRunning: Boolean,
        ownerTurnKnown: Boolean,
        samePrincipal: Boolean,
        userHolding: Boolean,
    ): Decision = when {
        owner == null || owner == sid -> if (owner == sid) Decision.SAME_OWNER else Decision.ADOPT_IDLE
        userHolding -> Decision.BUSY
        !ownerInTurn -> Decision.ADOPT_IDLE
        ownerRunning -> Decision.BUSY
        !ownerTurnKnown -> Decision.PREEMPT_QUIET // stale lease: in tasks, but no live turn behind it
        samePrincipal -> Decision.PREEMPT_QUIET
        else -> Decision.BUSY
    }
}
