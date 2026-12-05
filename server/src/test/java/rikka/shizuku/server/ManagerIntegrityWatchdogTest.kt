package rikka.shizuku.server

import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import kerneldroid.nightzuku.util.PackageSignatureVerifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class ManagerIntegrityWatchdogTest {

    private val baseline = PackageSignatureVerifier.Baseline(
        packageName = "kerneldroid.nightzuku",
        appId = 10123,
        certDigests = setOf("aabbccdd00112233")
    )

    private val matchingSnapshot = PackageSignatureVerifier.Snapshot(
        packageName = "kerneldroid.nightzuku",
        userId = 0,
        appId = 10123,
        sourceDir = "/data/app/~~old==/kerneldroid.nightzuku-old==/base.apk",
        certDigests = setOf("aabbccdd00112233"),
        hasMultipleSigners = false,
        rotationLineageDigests = null
    )

    private val tamperedSnapshot = PackageSignatureVerifier.Snapshot(
        packageName = "kerneldroid.nightzuku",
        userId = 0,
        appId = 10123,
        sourceDir = "/data/app/~~tampered==/kerneldroid.nightzuku-tampered==/base.apk",
        certDigests = setOf("deadbeef99887766"),
        hasMultipleSigners = false,
        rotationLineageDigests = null
    )

    private fun makePackageInfo(sourceDir: String, lastUpdateTime: Long): PackageInfo {
        return PackageInfo().apply {
            packageName = "kerneldroid.nightzuku"
            this.lastUpdateTime = lastUpdateTime
            applicationInfo = ApplicationInfo().apply {
                packageName = "kerneldroid.nightzuku"
                this.sourceDir = sourceDir
            }
        }
    }

    @Test
    fun `exit code constants match native Rust starter handoff contract`() {
        assertEquals(50, ServerConstants.MANAGER_APP_NOT_FOUND)
        assertEquals(75, ServerConstants.MANAGER_APK_UPDATED)
    }

    @Test
    fun `matching signature with unchanged APK returns true without exiting`() {
        val exits = mutableListOf<Int>()
        val initialApk = "/data/app/~~old==/kerneldroid.nightzuku-old==/base.apk"
        val watchdog = ManagerIntegrityWatchdog(
            managerBaseline = baseline,
            initialManagerSourceDir = initialApk,
            initialManagerLastUpdateTime = 1_000L,
            mainHandler = null,
            probeManager = { PackageSignatureVerifier.ProbeResult.Present(matchingSnapshot) },
            getManagerPackageInfo = { makePackageInfo(initialApk, 1_000L) },
            isFileReadable = { true },
            onExit = { exits.add(it) },
            sleepFn = {}
        )
        try {
            assertTrue(watchdog.verifyManagerSignature(allowGraceRetry = true))
            assertTrue("No exit expected when manager APK is unchanged", exits.isEmpty())
        } finally {
            watchdog.shutdown()
        }
    }

    @Test
    fun `verified manager APK update triggers MANAGER_APK_UPDATED handoff exit`() {
        val exits = mutableListOf<Int>()
        val oldApk = "/data/app/~~old==/kerneldroid.nightzuku-old==/base.apk"
        val newApk = "/data/app/~~new==/kerneldroid.nightzuku-new==/base.apk"
        val watchdog = ManagerIntegrityWatchdog(
            managerBaseline = baseline,
            initialManagerSourceDir = oldApk,
            initialManagerLastUpdateTime = 1_000L,
            mainHandler = null,
            probeManager = { PackageSignatureVerifier.ProbeResult.Present(matchingSnapshot) },
            getManagerPackageInfo = { makePackageInfo(newApk, 2_000L) },
            isFileReadable = { path -> path == newApk },
            onExit = { exits.add(it) },
            sleepFn = {}
        )
        try {
            assertTrue(watchdog.verifyManagerSignature(allowGraceRetry = false))
            assertEquals(listOf(ServerConstants.MANAGER_APK_UPDATED), exits)
        } finally {
            watchdog.shutdown()
        }
    }

    @Test
    fun `updated APK path that is not yet readable defers handoff exit`() {
        val exits = mutableListOf<Int>()
        val oldApk = "/data/app/~~old==/kerneldroid.nightzuku-old==/base.apk"
        val newApk = "/data/app/~~new==/kerneldroid.nightzuku-new==/base.apk"
        val watchdog = ManagerIntegrityWatchdog(
            managerBaseline = baseline,
            initialManagerSourceDir = oldApk,
            initialManagerLastUpdateTime = 1_000L,
            mainHandler = null,
            probeManager = { PackageSignatureVerifier.ProbeResult.Present(matchingSnapshot) },
            getManagerPackageInfo = { makePackageInfo(newApk, 2_000L) },
            isFileReadable = { false },
            onExit = { exits.add(it) },
            sleepFn = {}
        )
        try {
            assertTrue(watchdog.verifyManagerSignature(allowGraceRetry = false))
            assertTrue("Must not exit before new APK is readable", exits.isEmpty())
        } finally {
            watchdog.shutdown()
        }
    }

    @Test
    fun `tampered manager signer immediately terminates server with MANAGER_APP_NOT_FOUND`() {
        val exits = mutableListOf<Int>()
        val watchdog = ManagerIntegrityWatchdog(
            managerBaseline = baseline,
            initialManagerSourceDir = "/data/app/pkg/base.apk",
            initialManagerLastUpdateTime = 1_000L,
            mainHandler = null,
            probeManager = { PackageSignatureVerifier.ProbeResult.Present(tamperedSnapshot) },
            getManagerPackageInfo = { null },
            isFileReadable = { true },
            onExit = { exits.add(it) },
            sleepFn = {}
        )
        try {
            assertFalse(watchdog.verifyManagerSignature(allowGraceRetry = true))
            assertEquals(listOf(ServerConstants.MANAGER_APP_NOT_FOUND), exits)
        } finally {
            watchdog.shutdown()
        }
    }

    @Test
    fun `absent manager during in-place update recovers on grace retry and triggers APK handoff`() {
        val exits = mutableListOf<Int>()
        val sleeps = mutableListOf<Long>()
        var probeCount = 0
        val oldApk = "/data/app/~~old==/kerneldroid.nightzuku-old==/base.apk"
        val newApk = "/data/app/~~new==/kerneldroid.nightzuku-new==/base.apk"
        val watchdog = ManagerIntegrityWatchdog(
            managerBaseline = baseline,
            initialManagerSourceDir = oldApk,
            initialManagerLastUpdateTime = 1_000L,
            mainHandler = null,
            probeManager = {
                probeCount++
                if (probeCount == 1) {
                    PackageSignatureVerifier.ProbeResult.Absent("replacing")
                } else {
                    PackageSignatureVerifier.ProbeResult.Present(matchingSnapshot)
                }
            },
            getManagerPackageInfo = { makePackageInfo(newApk, 2_500L) },
            isFileReadable = { true },
            onExit = { exits.add(it) },
            sleepFn = { ms -> sleeps.add(ms) },
            gracePeriodMs = 250L
        )
        try {
            assertTrue(watchdog.verifyManagerSignature(allowGraceRetry = true))
            assertEquals(listOf(250L), sleeps)
            assertEquals(listOf(ServerConstants.MANAGER_APK_UPDATED), exits)
        } finally {
            watchdog.shutdown()
        }
    }

    @Test
    fun `persistently absent manager after grace retry exits with MANAGER_APP_NOT_FOUND`() {
        val exits = mutableListOf<Int>()
        val watchdog = ManagerIntegrityWatchdog(
            managerBaseline = baseline,
            initialManagerSourceDir = "/data/app/pkg/base.apk",
            initialManagerLastUpdateTime = 1_000L,
            mainHandler = null,
            probeManager = { PackageSignatureVerifier.ProbeResult.Absent("uninstalled") },
            getManagerPackageInfo = { null },
            isFileReadable = { false },
            onExit = { exits.add(it) },
            sleepFn = {},
            gracePeriodMs = 100L
        )
        try {
            assertFalse(watchdog.verifyManagerSignature(allowGraceRetry = true))
            assertEquals(listOf(ServerConstants.MANAGER_APP_NOT_FOUND), exits)
        } finally {
            watchdog.shutdown()
        }
    }

    @Test
    fun `transient lookup error returns false without terminating server`() {
        val exits = mutableListOf<Int>()
        val watchdog = ManagerIntegrityWatchdog(
            managerBaseline = baseline,
            initialManagerSourceDir = "/data/app/pkg/base.apk",
            initialManagerLastUpdateTime = 1_000L,
            mainHandler = null,
            probeManager = { PackageSignatureVerifier.ProbeResult.LookupError(RuntimeException("binder busy")) },
            getManagerPackageInfo = { null },
            isFileReadable = { true },
            onExit = { exits.add(it) },
            sleepFn = {}
        )
        try {
            assertFalse(watchdog.verifyManagerSignature(allowGraceRetry = true))
            assertTrue("Transient lookup error must not kill server", exits.isEmpty())
        } finally {
            watchdog.shutdown()
        }
    }
}
