package moe.shizuku.manager.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingNotificationSessionTest {
    @Test
    fun duplicateCommandKeepsWorkingAndCompletionStopsNewestStart() {
        val state = PairingNotificationSession()
        state.startCommand(12)
        val attempt = requireNotNull(state.beginAttempt())

        state.startCommand(13)
        assertTrue(state.isWorking)
        assertNull(state.beginAttempt())
        assertEquals(13, state.finishAttempt(attempt))
        assertFalse(state.isWorking)
        assertNull(state.finishAttempt(attempt))
    }

    @Test
    fun stoppedAttemptCannotClaimResultOrStopReplacement() {
        val state = PairingNotificationSession()
        state.startCommand(1)
        val previous = requireNotNull(state.beginAttempt())

        state.startCommand(2)
        state.invalidateAttempt()
        assertNull(state.finishAttempt(previous))

        state.startCommand(3)
        val replacement = requireNotNull(state.beginAttempt())
        assertNotSame(previous, replacement)
        assertNull(state.finishAttempt(previous))
        assertTrue(state.isWorking)
        assertEquals(3, state.finishAttempt(replacement))
    }

    @Test
    fun repeatedStartPreservesPromptUntilDiscoveryReportsLoss() {
        val state = PairingNotificationSession()
        state.startCommand(1)
        state.updateDiscovery("127.0.0.1" to 33001)
        state.startCommand(2)
        assertEquals("127.0.0.1" to 33001, state.discoveredEndpoint)

        state.updateDiscovery("" to -1)
        assertNull(state.discoveredEndpoint)
        state.updateDiscovery("127.0.0.1" to 33002)
        assertEquals("127.0.0.1" to 33002, state.discoveredEndpoint)

        state.clearDiscovery()
        assertNull(state.discoveredEndpoint)
    }
}
