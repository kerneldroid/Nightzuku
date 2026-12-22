package moe.shizuku.manager.starter

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StarterConfirmationTest {
    @Test fun existingBinderConfirmsImmediately() = runTest {
        assertTrue(awaitStarterConfirmation { true })
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test fun slowerBinderCanConfirmWithinDeadline() = runTest {
        assertTrue(awaitStarterConfirmation { testScheduler.currentTime >= 8_000L })
        assertEquals(8_000L, testScheduler.currentTime)
    }

    @Test fun missingBinderCannotHangForever() = runTest {
        assertFalse(awaitStarterConfirmation { false })
        assertEquals(STARTER_CONFIRMATION_TIMEOUT_MS, testScheduler.currentTime)
    }

    @Test fun binderArrivingAtDeadlineIsCheckedBeforeReportingFailure() = runTest {
        assertTrue(awaitStarterConfirmation { testScheduler.currentTime >= STARTER_CONFIRMATION_TIMEOUT_MS })
        assertEquals(STARTER_CONFIRMATION_TIMEOUT_MS, testScheduler.currentTime)
    }

    @Test fun leavingStarterDoesNotTurnCancellationIntoFailure() = runTest {
        var completed = false
        val job = launch {
            awaitStarterConfirmation { false }
            completed = true
        }
        runCurrent()
        job.cancelAndJoin()
        assertFalse(completed)
        assertEquals(0L, testScheduler.currentTime)
    }
}
