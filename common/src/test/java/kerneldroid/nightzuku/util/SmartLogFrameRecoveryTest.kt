package kerneldroid.nightzuku.util

import org.junit.Assert.assertEquals
import org.junit.Test

class SmartLogFrameRecoveryTest {

    private val complete = SmartLogEngine.SmartLogSnapshot(
        id = "complete",
        timestampMs = 42L,
        source = "MANAGER",
        category = "TEST",
        severity = "ERROR",
        summary = "A complete report",
        details = "Complete diagnostics"
    )

    @Test
    fun incompleteFrameDoesNotSwallowNextCompleteFrame() {
        val abandoned = SmartLogEngine.serializeSnapshot(
            complete.copy(id = "abandoned", details = "Partial write")
        ).substringBefore(SmartLogEngine.END_MARKER)
        val raw = abandoned + SmartLogEngine.serializeSnapshot(complete) + abandoned

        assertEquals(listOf(complete), SmartLogEngine.parseSnapshots(raw))
    }

    @Test
    fun markerTextWithinSummaryIsNotAFrameBoundary() {
        val snapshot = complete.copy(
            summary = "Literal ${SmartLogEngine.BEGIN_MARKER} and ${SmartLogEngine.END_MARKER}"
        )
        val raw = SmartLogEngine.serializeSnapshot(snapshot).replace("\n", "\r\n").trimEnd()

        assertEquals(listOf(snapshot), SmartLogEngine.parseSnapshots(raw))
    }
}
