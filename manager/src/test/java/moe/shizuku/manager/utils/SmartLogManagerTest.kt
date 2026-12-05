package moe.shizuku.manager.utils

import android.app.Application
import android.content.pm.PackageInfo
import androidx.test.core.app.ApplicationProvider
import kerneldroid.nightzuku.util.SmartLogEngine
import kerneldroid.nightzuku.util.SmartLogEngine.SmartLogSnapshot
import moe.shizuku.manager.BuildConfig
import moe.shizuku.manager.ShizukuSettings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class SmartLogManagerTest {

    private val context = ApplicationProvider.getApplicationContext<Application>()

    private fun installPackageVersion(versionName: String, lastUpdateTime: Long) {
        val pkgInfo = PackageInfo().apply {
            packageName = context.packageName
            this.versionName = versionName
            this.lastUpdateTime = lastUpdateTime
        }
        shadowOf(context.packageManager).installPackage(pkgInfo)
    }

    private fun pushSnapshot(index: Int, timestampMs: Long = 1_750_000_000_000L + index * 1_000L): Boolean {
        val snapshot = SmartLogSnapshot(
            id = "snap-$index",
            timestampMs = timestampMs,
            source = "MANAGER",
            category = "TEST_ERROR_$index",
            severity = "ERROR",
            summary = "Synthetic test error #$index",
            details = "Details for error #$index"
        )
        return SmartLogManager.ingestPushedPayload(context, SmartLogEngine.serializeSnapshot(snapshot))
    }

    @Before
    fun setUp() {
        ShizukuSettings.initialize(context)
        SmartLogManager.resetForTesting(context)
        installPackageVersion(versionName = BuildConfig.VERSION_NAME, lastUpdateTime = 1_700_000_000_000L)
    }

    @After
    fun tearDown() {
        SmartLogManager.resetForTesting(context)
    }

    @Test
    fun `autoClearStaleLogsOnAppUpdate clears snapshots when versionCode signature changes`() {
        ShizukuSettings.getPreferences().edit()
            .putString("smart_log_last_app_update_sig", "${BuildConfig.VERSION_CODE - 1}:${BuildConfig.VERSION_NAME}:1700000000000")
            .commit()

        assertTrue(pushSnapshot(1))
        assertEquals(1, SmartLogManager.uiState.value.snapshots.size)

        SmartLogManager.autoClearStaleLogsOnAppUpdate(context)

        assertTrue(SmartLogManager.uiState.value.snapshots.isEmpty())
        assertFalse(SmartLogManager.uiState.value.shouldShowRecoveryDialog)
        assertEquals(
            "${BuildConfig.VERSION_CODE}:${BuildConfig.VERSION_NAME}:1700000000000",
            ShizukuSettings.getPreferences().getString("smart_log_last_app_update_sig", null)
        )
    }

    @Test
    fun `autoClearStaleLogsOnAppUpdate clears snapshots when versionName changes`() {
        // First run records baseline signature
        SmartLogManager.autoClearStaleLogsOnAppUpdate(context)
        assertTrue(pushSnapshot(1))
        assertEquals(1, SmartLogManager.uiState.value.snapshots.size)

        // Simulate APK update with a new versionName
        installPackageVersion(versionName = "${BuildConfig.VERSION_NAME}-hotfix", lastUpdateTime = 1_700_000_000_000L)
        SmartLogManager.autoClearStaleLogsOnAppUpdate(context)

        assertTrue(SmartLogManager.uiState.value.snapshots.isEmpty())
        assertEquals(0, SmartLogManager.uiState.value.unseenCount)
    }

    @Test
    fun `autoClearStaleLogsOnAppUpdate retains snapshots when version signature is unchanged`() {
        SmartLogManager.autoClearStaleLogsOnAppUpdate(context)
        assertTrue(pushSnapshot(1))
        assertTrue(pushSnapshot(2))
        assertEquals(2, SmartLogManager.uiState.value.snapshots.size)

        // Re-running with identical versionCode, versionName, and lastUpdateTime must keep logs
        SmartLogManager.autoClearStaleLogsOnAppUpdate(context)

        val state = SmartLogManager.uiState.value
        assertEquals(2, state.snapshots.size)
        assertEquals(2, state.unseenCount)
        assertTrue(state.isMultiError)
        assertTrue(state.shouldShowRecoveryDialog)
    }

    @Test
    fun `ingestPushedPayload enforces snapshot ring-buffer bound and keeps newest entries`() {
        val totalPushed = SmartLogEngine.MAX_SNAPSHOTS_RETAINED + 15
        for (i in 1..totalPushed) {
            assertTrue(pushSnapshot(i))
        }

        val retained = SmartLogManager.uiState.value.snapshots
        assertEquals(SmartLogEngine.MAX_SNAPSHOTS_RETAINED, retained.size)
        assertEquals("TEST_ERROR_16", retained.first().category)
        assertEquals("TEST_ERROR_$totalPushed", retained.last().category)
    }

    @Test
    fun `ingestPushedPayload rejects invalid or oversized payloads and acknowledgeRecoveryDialog clears prompt`() {
        assertFalse(SmartLogManager.ingestPushedPayload(context, null))
        assertFalse(SmartLogManager.ingestPushedPayload(context, "   "))
        assertFalse(SmartLogManager.ingestPushedPayload(context, "not-a-valid-snapshot"))
        assertFalse(SmartLogManager.ingestPushedPayload(context, "x".repeat(128 * 1024 + 1)))

        assertTrue(pushSnapshot(1))
        assertTrue(SmartLogManager.uiState.value.shouldShowRecoveryDialog)

        SmartLogManager.acknowledgeRecoveryDialog()
        assertFalse(SmartLogManager.uiState.value.shouldShowRecoveryDialog)
        assertEquals(0, SmartLogManager.uiState.value.unseenCount)
        assertEquals(1, SmartLogManager.uiState.value.snapshots.size)
    }
}
