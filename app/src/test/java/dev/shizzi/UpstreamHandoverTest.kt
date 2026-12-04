package dev.shizzi

import org.junit.Assert.*
import org.junit.Test

class UpstreamHandoverTest {
    @Test fun `restart precedes verification even if the old upstream looks ready`() {
        val events = mutableListOf<String>()
        assertTrue(restartAndConfirmTetheringUpstream(
            restartHotspot = { events += "restart" },
            checkSelected = { events += "verify"; true },
        ))
        assertEquals(listOf("restart", "verify"), events)
    }

    @Test fun `a failed verification does not trigger another restart`() {
        var checks = 0
        var restarts = 0
        assertFalse(restartAndConfirmTetheringUpstream({ restarts++ }, { checks++; false }))
        assertEquals(1, restarts)
        assertEquals(1, checks)
    }

    @Test fun `a failed restart cannot be reported as a successful handover`() {
        assertThrows(IllegalStateException::class.java) {
            restartAndConfirmTetheringUpstream({ error("restart failed") }, { fail("verified after failed restart"); true })
        }
    }

    @Test fun `user closing the hotspot during verification does not restart it again`() {
        var restarts = 0
        assertThrows(HotspotClosedException::class.java) {
            restartAndConfirmTetheringUpstream({ restarts++ }, { throw HotspotClosedException() })
        }
        assertEquals(1, restarts)
    }

    @Test fun `a different system reported network cannot be filtered into an absent reading`() {
        val observed = UpstreamObservation("callback", listOf("network:123"), false, authoritative = true)
        val names = observed.liveInterfaceNames("testtun0")
        assertEquals(UpstreamReading.DRIFTED, classifyUpstream(names, "testtun0", observed.didTimeout))
    }

    @Test fun `awaitHotspotStopped waits when state stays enabled before disabling`() {
        val states = ArrayDeque(listOf(
            WifiHotspotState.ENABLED,
            WifiHotspotState.ENABLED,
            WifiHotspotState.DISABLING,
            WifiHotspotState.DISABLED,
        ))
        var now = 0L
        var stops = 0
        awaitHotspotStopped(
            readState = { states.removeFirst() },
            stopHotspot = { stops++; true },
            nowMs = { now },
            sleepMs = { now += it },
            timeoutMs = 5_000L,
            pollMs = 200L,
        )
        assertEquals(1, stops)
        assertEquals(400L, now)
    }

    @Test fun `awaitHotspotStopped does not fail on UNKNOWN state after stop succeeds`() {
        var stops = 0
        awaitHotspotStopped(
            readState = { WifiHotspotState.UNKNOWN },
            stopHotspot = { stops++; true },
            nowMs = { 0L },
            sleepMs = { fail("should not poll when initial state is UNKNOWN") },
            timeoutMs = 5_000L,
            pollMs = 200L,
        )
        assertEquals(1, stops)
    }

    @Test fun `awaitHotspotStopped aborts immediately when start is cancelled`() {
        var now = 0L
        var cancelled = false
        assertThrows(StartCancelledException::class.java) {
            awaitHotspotStopped(
                readState = { WifiHotspotState.ENABLED },
                stopHotspot = { cancelled = true; true },
                isCancelled = { cancelled },
                nowMs = { now },
                sleepMs = { now += it },
                timeoutMs = 5_000L,
                pollMs = 200L,
            )
        }
        assertEquals(0L, now)
    }

    @Test fun `awaitHotspotStopped throws when hotspot never leaves enabled before deadline`() {
        var now = 0L
        assertThrows(IllegalStateException::class.java) {
            awaitHotspotStopped(
                readState = { WifiHotspotState.ENABLED },
                stopHotspot = { true },
                nowMs = { now },
                sleepMs = { now += it },
                timeoutMs = 600L,
                pollMs = 200L,
            )
        }
        assertEquals(600L, now)
    }
}
