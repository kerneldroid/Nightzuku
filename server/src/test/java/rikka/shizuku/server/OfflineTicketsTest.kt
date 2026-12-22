package rikka.shizuku.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineTicketsTest {
    @Test
    fun onlyNewestPreparationCanCommitOnce() {
        val tickets = OfflineTickets()
        assertFalse(tickets.claim(0, 76, 0))
        val stale = tickets.issue(1)
        val valid = tickets.issue(2)
        assertFalse(tickets.claim(stale, 76, 3))
        assertTrue(tickets.claim(valid, 76, 4))
        assertFalse(tickets.claim(valid, 76, 5))
        assertEquals(0L, tickets.issue(6))
    }

    @Test
    fun rejectsExpiredAndOutOfOrderCommits() {
        val tickets = OfflineTickets()
        val id = tickets.issue(40_000)
        assertFalse(tickets.claim(id, 76, 39_999))
        assertFalse(tickets.claim(id, 76, 50_001))
    }

    @Test
    fun rejectsStopCrashAndUpdateExitCodes() {
        for (code in 0..255) {
            val tickets = OfflineTickets()
            assertEquals(code in 76..80, tickets.claim(tickets.issue(0), code, 1))
        }
    }
}
