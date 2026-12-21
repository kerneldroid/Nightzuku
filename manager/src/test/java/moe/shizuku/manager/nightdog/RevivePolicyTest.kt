package moe.shizuku.manager.nightdog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RevivePolicyTest {
    private val policy = RevivePolicy()

    @Test
    fun nativeRecoveryCancelsPendingDispatch() {
        policy.connected(0)
        val ticket = policy.died(1_000)!!
        assertEquals(8_000L, ticket.delayMs)
        assertNull(policy.died(1_100))
        policy.connected(7_000)
        assertFalse(policy.claim(ticket, 9_000))
        assertFalse(policy.isCurrent(ticket.id))
    }

    @Test
    fun manualStopInvalidatesQueuedAndDispatchedWork() {
        policy.connected(0)
        val first = policy.died(400)!!
        policy.cancel()
        assertFalse(policy.claim(first, 8_400))
        policy.connected(10_000)
        val second = policy.died(10_100)!!
        assertTrue(policy.claim(second, 18_100))
        assertFalse(policy.claim(second, 18_101))
        assertTrue(policy.isCurrent(second.id))
        policy.cancel()
        assertFalse(policy.isCurrent(second.id))
        assertNull(policy.died(19_000))
    }

    @Test
    fun rapidReconnectsRespectCooldownAndOnlyStableConnectionResetsBudget() {
        var now = 0L
        repeat(3) { index ->
            policy.connected(now)
            val ticket = policy.died(++now)!!
            assertEquals(if (index == 0) 8_000L else 14_999L, ticket.delayMs)
            now += ticket.delayMs
            assertTrue(policy.claim(ticket, now))
        }
        policy.connected(now)
        assertNull(policy.died(now + 59_999))
        policy.connected(now + 60_000)
        val next = policy.died(now + 120_000)!!
        assertTrue(policy.claim(next, now + 128_000))
    }
}
