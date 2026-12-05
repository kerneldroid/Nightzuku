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

    private companion object {
        const val OLD_APK = "/data/app/~~old==/kerneldroid.nightzuku-old==/base.apk"
        const val NEW_APK = "/data/app/~~new==/kerneldroid.nightzuku-new==/base.apk"
    }

    private val baseline = PackageSignatureVerifier.Baseline(
        packageName = "kerneldroid.nightzuku",
        appId = 10123,
        certDigests = setOf("aabbccdd00112233")
    )

    private val matchingSnapshot = PackageSignatureVerifier.Snapshot(
        packageName = "kerneldroid.nightzuku",
        userId = 0,
        appId = 10123,
        sourceDir = OLD_APK,
        certDigests = setOf("aabbccdd00112233"),
        hasMultipleSigners = false,
        rotationLineageDigests = null
    )

    private val tamperedSnapshot = matchingSnapshot.copy(
        sourceDir = "/data/app/~~tampered==/kerneldroid.nightzuku-tampered==/base.apk",
        certDigests = setOf("deadbeef99887766")
    )

    private fun makePackageInfo(sourceDir: String, lastUpdateTime: Long): PackageInfo =
        PackageInfo().apply {
            packageName = "kerneldroid.nightzuku"
            this.lastUpdateTime = lastUpdateTime
            applicationInfo = ApplicationInfo().apply {
                packageName = "kerneldroid.nightzuku"
                this.sourceDir = sourceDir
            }
        }

    private fun withWatchdog(
        initialSourceDir: String = OLD_APK,
        initialLastUpdateTime: Long = 1_000L,
        probeManager: () -> PackageSignatureVerifier.ProbeResult = {
            PackageSignatureVerifier.ProbeResult.Present(matchingSnapshot)
        },
        getManagerPackageInfo: () -> PackageInfo? = { makePackageInfo(initialSourceDir, initialLastUpdateTime) },
        isFileReadable: (String) -> Boolean = { true },
        onExit: (Int) -> Unit = {},
        sleepFn: (Long) -> Unit = {},
        gracePeriodMs: Long = 100L,
        clockElapsedRealtimeMs: () -> Long = { 10_000L },
        verificationCacheTtlMs: Long = 10_000L,
        block: (ManagerIntegrityWatchdog) -> Unit
    ) {
        val watchdog = ManagerIntegrityWatchdog(
            managerBaseline = baseline,
            initialManagerSourceDir = initialSourceDir,
            initialManagerLastUpdateTime = initialLastUpdateTime,
            mainHandler = null,
            probeManager = probeManager,
            getManagerPackageInfo = getManagerPackageInfo,
            isFileReadable = isFileReadable,
            onExit = onExit,
            sleepFn = sleepFn,
            gracePeriodMs = gracePeriodMs,
            clockElapsedRealtimeMs = clockElapsedRealtimeMs,
            verificationCacheTtlMs = verificationCacheTtlMs
        )
        try {
            block(watchdog)
        } finally {
            watchdog.shutdown()
        }
    }

    @Test
    fun `matching signature with unchanged APK returns true without exiting`() {
        val exits = mutableListOf<Int>()
        withWatchdog(onExit = exits::add) { watchdog ->
            assertTrue(watchdog.verifyManagerSignature(allowGraceRetry = true))
            assertTrue("No exit expected when manager APK is unchanged", exits.isEmpty())
        }
    }

    @Test
    fun `verified manager APK update triggers MANAGER_APK_UPDATED only once new APK is readable`() {
        val exits = mutableListOf<Int>()
        var newApkReadable = false
        withWatchdog(
            getManagerPackageInfo = { makePackageInfo(NEW_APK, 2_000L) },
            isFileReadable = { path -> path == NEW_APK && newApkReadable },
            onExit = exits::add
        ) { watchdog ->
            assertTrue(watchdog.verifyManagerSignature(allowGraceRetry = false))
            assertTrue("Must not exit before new APK is readable", exits.isEmpty())

            newApkReadable = true
            assertTrue(watchdog.verifyManagerSignature(allowGraceRetry = false, forceFresh = true))
            assertEquals(listOf(ServerConstants.MANAGER_APK_UPDATED), exits)
        }
    }

    @Test
    fun `tampered manager signer immediately terminates server with MANAGER_APP_NOT_FOUND`() {
        val exits = mutableListOf<Int>()
        withWatchdog(
            probeManager = { PackageSignatureVerifier.ProbeResult.Present(tamperedSnapshot) },
            getManagerPackageInfo = { null },
            onExit = exits::add
        ) { watchdog ->
            assertFalse(watchdog.verifyManagerSignature(allowGraceRetry = true))
            assertEquals(listOf(ServerConstants.MANAGER_APP_NOT_FOUND), exits)
        }
    }

    @Test
    fun `absent manager during in-place update recovers on grace retry and triggers APK handoff`() {
        val exits = mutableListOf<Int>()
        val sleeps = mutableListOf<Long>()
        var probeCount = 0
        withWatchdog(
            probeManager = {
                if (++probeCount == 1) {
                    PackageSignatureVerifier.ProbeResult.Absent("replacing")
                } else {
                    PackageSignatureVerifier.ProbeResult.Present(matchingSnapshot)
                }
            },
            getManagerPackageInfo = { makePackageInfo(NEW_APK, 2_500L) },
            onExit = exits::add,
            sleepFn = sleeps::add,
            gracePeriodMs = 250L
        ) { watchdog ->
            assertTrue(watchdog.verifyManagerSignature(allowGraceRetry = true))
            assertEquals(listOf(250L), sleeps)
            assertEquals(listOf(ServerConstants.MANAGER_APK_UPDATED), exits)
        }
    }

    @Test
    fun `persistently absent manager after grace retry exits with MANAGER_APP_NOT_FOUND`() {
        val exits = mutableListOf<Int>()
        withWatchdog(
            probeManager = { PackageSignatureVerifier.ProbeResult.Absent("uninstalled") },
            getManagerPackageInfo = { null },
            isFileReadable = { false },
            onExit = exits::add
        ) { watchdog ->
            assertFalse(watchdog.verifyManagerSignature(allowGraceRetry = true))
            assertEquals(listOf(ServerConstants.MANAGER_APP_NOT_FOUND), exits)
        }
    }

    @Test
    fun `transient lookup error returns false without terminating server`() {
        val exits = mutableListOf<Int>()
        withWatchdog(
            probeManager = { PackageSignatureVerifier.ProbeResult.LookupError(RuntimeException("binder busy")) },
            getManagerPackageInfo = { null },
            onExit = exits::add
        ) { watchdog ->
            assertFalse(watchdog.verifyManagerSignature(allowGraceRetry = true))
            assertTrue("Transient lookup error must not kill server", exits.isEmpty())
        }
    }

    @Test
    fun `signature cache skips probes within TTL, respects forceFresh, and expires at TTL boundary`() {
        var probeCount = 0
        var nowMs = 50_000L
        withWatchdog(
            probeManager = {
                probeCount++
                PackageSignatureVerifier.ProbeResult.Present(matchingSnapshot)
            },
            clockElapsedRealtimeMs = { nowMs },
            verificationCacheTtlMs = 10_000L
        ) { watchdog ->
            assertTrue(watchdog.verifyManagerSignature())
            assertEquals(1, probeCount)

            nowMs += 9_999L
            assertTrue(watchdog.verifyManagerSignature())
            assertEquals("Cached verification within TTL must skip probeManager()", 1, probeCount)

            nowMs += 1L
            assertTrue(watchdog.verifyManagerSignature())
            assertEquals("TTL expiry must force fresh cryptographic verification", 2, probeCount)

            assertTrue(watchdog.verifyManagerSignature(forceFresh = true))
            assertEquals("forceFresh=true must bypass valid cache", 3, probeCount)
        }
    }

    @Test
    fun `signature cache invalidates when lastUpdateTime or sourceDir changes`() {
        var probeCount = 0
        var nowMs = 10_000L
        var currentSourceDir = OLD_APK
        var currentLastUpdateTime = 1_000L
        withWatchdog(
            probeManager = {
                probeCount++
                PackageSignatureVerifier.ProbeResult.Present(matchingSnapshot)
            },
            getManagerPackageInfo = { makePackageInfo(currentSourceDir, currentLastUpdateTime) },
            isFileReadable = { false },
            clockElapsedRealtimeMs = { nowMs }
        ) { watchdog ->
            assertTrue(watchdog.verifyManagerSignature())
            assertEquals(1, probeCount)

            nowMs += 1_000L
            currentLastUpdateTime = 2_000L
            assertTrue(watchdog.verifyManagerSignature())
            assertEquals("lastUpdateTime change must force re-verification", 2, probeCount)

            nowMs += 1_000L
            currentSourceDir = NEW_APK
            assertTrue(watchdog.verifyManagerSignature())
            assertEquals("sourceDir change must force re-verification", 3, probeCount)
        }
    }
}
