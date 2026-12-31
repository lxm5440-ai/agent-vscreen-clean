package com.kilon.agentvscreen.core

import org.junit.Assert.assertEquals
import org.junit.Test

class SessionLeaseTest {
    private fun d(owner: String? = "tok.old", sid: String = "tok.new", inTurn: Boolean = true,
                  running: Boolean = false, known: Boolean = true, same: Boolean = true,
                  holding: Boolean = false) =
        SessionLease.decide(owner, sid, inTurn, running, known, same, holding)

    @Test fun sameOwnerKeeps() = assertEquals(SessionLease.Decision.SAME_OWNER, d(owner = "tok.new"))
    @Test fun noOwnerAdopts() = assertEquals(SessionLease.Decision.ADOPT_IDLE, d(owner = null))
    @Test fun idleOwnerAdopts() = assertEquals(SessionLease.Decision.ADOPT_IDLE, d(inTurn = false))
    @Test fun runningOwnerIsBusyEvenSamePrincipal() =
        assertEquals(SessionLease.Decision.BUSY, d(running = true))
    @Test fun quietSamePrincipalPreempts() =
        assertEquals(SessionLease.Decision.PREEMPT_QUIET, d())
    @Test fun quietDifferentPrincipalWaits() =
        assertEquals(SessionLease.Decision.BUSY, d(same = false))
    @Test fun staleLeasePreemptsForAnyone() =
        assertEquals(SessionLease.Decision.PREEMPT_QUIET, d(same = false, known = false))
    @Test fun userHoldingNeverPreempted() =
        assertEquals(SessionLease.Decision.BUSY, d(holding = true, known = false))
}
