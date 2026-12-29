package dev.tvdive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** When a new version may install itself. */
class UpkeepTest {
    private val hour = 3600 * 1000L
    private val now = 1_800_000_000_000L

    /** A box on 0.2.18 that has known about 0.2.19 for two hours, and was last used four hours ago. */
    private fun decide(
        wanted: Boolean = true,
        latest: String? = "0.2.19",
        installed: String = "0.2.18",
        clock: Int = 3,
        lastUseAt: Long = now - 4 * hour,
        busy: Boolean = false,
        firstSeenAt: Long = now - 2 * hour,
        triedVersion: String = "",
        triedAt: Long = 0L
    ) = UpdatePlan.decide(wanted, latest, installed, clock, now, lastUseAt, busy, firstSeenAt, triedVersion, triedAt)

    @Test
    fun aNewVersionGoesInAtNightWhenNobodyIsUsingTheTv() {
        for (clock in listOf(2, 3, 4)) assertTrue("at $clock", decide(clock = clock).install)
    }

    @Test
    fun itWaitsForTheNight() {
        for (clock in listOf(0, 1, 5, 9, 14, 20, 23)) {
            val decision = decide(clock = clock)
            assertFalse("at $clock", decision.install)
            assertTrue(decision.why, decision.why.contains("waiting for the night"))
        }
    }

    @Test
    fun itDoesNotInterruptSomeoneWhoIsUsingTheTv() {
        assertFalse(decide(lastUseAt = now - 5 * 60 * 1000L).install)
        assertFalse(decide(lastUseAt = now - 29 * 60 * 1000L).install)
        assertTrue(decide(lastUseAt = now - 31 * 60 * 1000L).install)
        val running = decide(busy = true)
        assertFalse(running.install)
        assertEquals("a command is running", running.why)
    }

    @Test
    fun aBoxThatHasNeverBeenUsedCountsAsQuiet() {
        assertTrue(decide(lastUseAt = 0L).install)
    }

    @Test
    fun aClockThatJumpedBackDoesNotCountAsQuiet() {
        assertFalse(decide(lastUseAt = now + 10 * hour).install)
    }

    @Test
    fun nothingHappensWithoutANewerVersion() {
        assertFalse(decide(latest = "0.2.18").install)
        assertFalse(decide(latest = "0.2.17").install)
        assertFalse(decide(latest = null).install)
        assertFalse(decide(latest = "not a version").install)
        assertTrue(decide(latest = "0.3.0").install)
        assertTrue(decide(latest = "0.2.100").install)
    }

    @Test
    fun turningItOffTurnsItOff() {
        val decision = decide(wanted = false)
        assertFalse(decision.install)
        assertEquals("automatic updates are off", decision.why)
    }

    @Test
    fun aVersionThatDidNotGoInIsNotTriedAgainAllNight() {
        assertFalse(decide(triedVersion = "0.2.19", triedAt = now - hour).install)
        assertFalse(decide(triedVersion = "0.2.19", triedAt = now - 19 * hour).install)
        assertTrue(decide(triedVersion = "0.2.19", triedAt = now - 21 * hour).install)
        // A newer version than the one that failed gets its own try.
        assertTrue(decide(latest = "0.2.20", triedVersion = "0.2.19", triedAt = now - hour).install)
    }

    @Test
    fun aBoxThatSleepsThroughTheNightStillGetsItsUpdate() {
        // Seen two days ago, never installed because the box is asleep between 2 and 5.
        val waited = now - 40 * hour
        assertTrue(decide(clock = 15, firstSeenAt = waited, lastUseAt = now - 3 * hour).install)
        // But not while someone has only just been using it.
        assertFalse(decide(clock = 15, firstSeenAt = waited, lastUseAt = now - hour).install)
        // And not on the first day.
        assertFalse(decide(clock = 15, firstSeenAt = now - 30 * hour, lastUseAt = now - 3 * hour).install)
        // A version with no "first seen" time has not waited at all.
        assertFalse(decide(clock = 15, firstSeenAt = 0L, lastUseAt = now - 3 * hour).install)
    }
}
