package moe.shizuku.manager.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionPolicyTest {
    @Test
    fun preferencesFailClosedAndRoundTrip() {
        for (bad in listOf(null, "", "true", "unknown", "77")) {
            assertEquals(OfflineMode.DISABLED, OfflineMode.restore(bad))
        }
        for (mode in OfflineMode.entries) assertEquals(mode, OfflineMode.restore(mode.name))
    }

    @Test
    fun supportsOnlySelectedShellOperations() {
        for (mode in OfflineMode.entries) {
            val session = SessionState(mode)
            assertTrue(session.actions(false, true, 2000).isEmpty())
            assertTrue(session.actions(true, true, 0).isEmpty())
            assertTrue(session.actions(true, false, 2000).isEmpty())
            assertTrue(session.actions(true, true, -1).isEmpty())
            assertEquals(mode != OfflineMode.DISABLED, session.canRequest(false))
            val actions = session.actions(true, true, 2000)
            assertEquals(session.canRequest(false), SessionAction.RESTART in actions)
            assertEquals(session.canRequest(true), SessionAction.SUSPEND in actions)
        }
    }

    @Test
    fun exitCodesStayCompatibleWithRust() {
        assertEquals(listOf(0, 76, 77, 78, 79, 80), OfflineMode.entries.map { it.exitCode })
        assertFalse(OfflineMode.RESTART.allowsStandby)
        assertTrue(OfflineMode.SESSION.allowsStandby)
    }

    @Test
    fun standbyOnlyExposesResumeAndEndToOwner() {
        val parked = SessionState(OfflineMode.HOUR, SessionPhase.STANDBY)
        assertEquals(listOf(SessionAction.RESUME, SessionAction.END), parked.actions(true, false, -1))
        assertTrue(parked.actions(false, false, -1).isEmpty())
        assertFalse(parked.canRequest(true))
        assertFalse(parked.canRequest(false))
    }

    @Test
    fun noRepeatActionsDuringTransitions() {
        for (phase in listOf(SessionPhase.STOPPING, SessionPhase.STARTING)) {
            val state = SessionState(OfflineMode.SESSION, phase)
            assertTrue(state.active)
            assertTrue(state.actions(true, true, 2000).isEmpty())
            assertFalse(state.canRequest(false))
            assertFalse(state.canRequest(true))
        }
    }

    @Test
    fun terminalStatesReleaseTheNormalStartPath() {
        for (phase in listOf(SessionPhase.FAILED, SessionPhase.EXPIRED, SessionPhase.IDLE)) {
            val state = SessionState(OfflineMode.HOUR, phase)
            assertFalse(state.active)
            assertTrue(state.actions(true, false, -1).isEmpty())
            assertTrue(state.canRequest(false))
        }
    }
}
