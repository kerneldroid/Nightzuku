package rikka.shizuku.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class PermissionGrantCoordinatorTest {

    @Test
    fun `open prompt tracking blocks unsolicited replies, replays, and expired prompts`() {
        var nowElapsed = 10_000L
        val configManager = mock(ShizukuConfigManager::class.java)
        val clientManager = mock(ShizukuClientManager::class.java)
        val userServiceManager = mock(ShizukuUserServiceManager::class.java)

        val coordinator = PermissionGrantCoordinator(
            configManager = configManager,
            clientManager = clientManager,
            userServiceManager = userServiceManager,
            nightEndpointProvider = { null },
            mainHandler = null,
            onPermissionRevokedForUid = { _, _ -> },
            elapsedRealtimeMs = { nowElapsed },
            currentTimeMillis = { 1_000_000L },
            packagesForUid = { emptyList() },
            forceStopPackage = { _, _ -> },
            syncRuntimePermissions = { _, _ -> }
        )

        // Unsolicited confirmation is rejected.
        assertEquals(
            PermissionGrantCoordinator.PromptValidation.MISSING,
            coordinator.consumeOpenPrompt(10100, 2001, 42)
        )

        // Registered prompt is accepted exactly once; replay is rejected.
        coordinator.registerOpenPrompt(10100, 2001, 42)
        assertEquals(
            PermissionGrantCoordinator.PromptValidation.VALID,
            coordinator.consumeOpenPrompt(10100, 2001, 42)
        )
        assertEquals(
            PermissionGrantCoordinator.PromptValidation.MISSING,
            coordinator.consumeOpenPrompt(10100, 2001, 42)
        )

        // Prompt older than PROMPT_ANSWER_WINDOW_MS is rejected as EXPIRED.
        coordinator.registerOpenPrompt(10100, 2001, 99)
        nowElapsed += PermissionGrantCoordinator.PROMPT_ANSWER_WINDOW_MS + 1L
        assertEquals(
            PermissionGrantCoordinator.PromptValidation.EXPIRED,
            coordinator.consumeOpenPrompt(10100, 2001, 99)
        )
    }

    @Test
    fun `timed access grant tracks remaining time and revokes cleanly on expiration`() {
        var nowElapsed = 50_000L
        val nowEpoch = 1_700_000_000_000L
        val configManager = mock(ShizukuConfigManager::class.java)
        val clientManager = mock(ShizukuClientManager::class.java)
        val userServiceManager = mock(ShizukuUserServiceManager::class.java)
        val revokedUids = mutableListOf<Pair<Int, List<String>>>()
        val syncedRuntime = mutableListOf<Pair<Int, Boolean>>()
        val forceStopped = mutableListOf<Pair<String, Int>>()

        `when`(configManager.isAccessPaused()).thenReturn(false)
        `when`(configManager.find(10200)).thenReturn(null)
        val clientRecord = ClientRecord(10200, 3001, null, "com.example.timed", 13).apply {
            allowed = false
        }
        `when`(clientManager.findClients(10200)).thenReturn(listOf(clientRecord))
        `when`(clientManager.isOneTimeGranted(10200)).thenReturn(false)

        val coordinator = PermissionGrantCoordinator(
            configManager = configManager,
            clientManager = clientManager,
            userServiceManager = userServiceManager,
            nightEndpointProvider = { null },
            mainHandler = null,
            onPermissionRevokedForUid = { uid, pkgs -> revokedUids.add(uid to pkgs) },
            elapsedRealtimeMs = { nowElapsed },
            currentTimeMillis = { nowEpoch },
            packagesForUid = { listOf("com.example.timed") },
            forceStopPackage = { pkg, userId -> forceStopped.add(pkg to userId) },
            syncRuntimePermissions = { uid, allowed -> syncedRuntime.add(uid to allowed) }
        )

        coordinator.setAccessTimerForUid(10200, 60_000L)
        assertTrue(coordinator.isTemporaryGrantActive(10200))
        assertEquals(60_000L, coordinator.getAccessTimerRemainingMs(10200))
        assertTrue(clientRecord.allowed)
        assertEquals(listOf(10200 to true), syncedRuntime)
        verify(configManager).setAccessExpiry(10200, mutableListOf("com.example.timed"), nowEpoch + 60_000L)

        // Advance clock past expiration and run reconciliation.
        nowElapsed += 60_001L
        coordinator.reconcileExpiredAccessTimers()

        assertFalse(coordinator.isTemporaryGrantActive(10200))
        assertEquals(0L, coordinator.getAccessTimerRemainingMs(10200))
        assertFalse(clientRecord.allowed)
        assertEquals(listOf(10200 to listOf("com.example.timed")), revokedUids)
        assertEquals(listOf("com.example.timed" to 0), forceStopped)
        assertEquals(listOf(10200 to true, 10200 to false), syncedRuntime)
    }

    @Test
    fun `restorePersistedAccessTimers revokes expired entries and restores active countdowns`() {
        val nowElapsed = 1_000L
        val nowEpoch = 1_700_000_000_000L
        val configManager = mock(ShizukuConfigManager::class.java)
        val clientManager = mock(ShizukuClientManager::class.java)
        val userServiceManager = mock(ShizukuUserServiceManager::class.java)
        val revokedUids = mutableListOf<Int>()

        `when`(configManager.entriesWithActiveExpiry()).thenReturn(
            listOf(
                10301 to (nowEpoch - 5_000L),  // already expired before restart
                10302 to (nowEpoch + 30_000L)  // still active
            )
        )
        `when`(clientManager.findClients(10301)).thenReturn(emptyList())
        `when`(clientManager.isOneTimeGranted(10302)).thenReturn(false)

        val coordinator = PermissionGrantCoordinator(
            configManager = configManager,
            clientManager = clientManager,
            userServiceManager = userServiceManager,
            nightEndpointProvider = { null },
            mainHandler = null,
            onPermissionRevokedForUid = { uid, _ -> revokedUids.add(uid) },
            elapsedRealtimeMs = { nowElapsed },
            currentTimeMillis = { nowEpoch },
            packagesForUid = { listOf("com.example.app") },
            forceStopPackage = { _, _ -> },
            syncRuntimePermissions = { _, _ -> }
        )

        coordinator.restorePersistedAccessTimers()

        assertEquals(listOf(10301), revokedUids)
        assertEquals(0L, coordinator.getAccessTimerRemainingMs(10301))
        assertEquals(30_000L, coordinator.getAccessTimerRemainingMs(10302))
        assertTrue(coordinator.isTemporaryGrantActive(10302))
    }

    @Test
    fun `setAccessPaused suspends active clients and restores allowed clients on unpause`() {
        val configManager = mock(ShizukuConfigManager::class.java)
        val clientManager = mock(ShizukuClientManager::class.java)
        val userServiceManager = mock(ShizukuUserServiceManager::class.java)

        val allowedRecord = ClientRecord(10401, 4001, null, "com.example.allowed", 13).apply {
            allowed = true
        }
        val deniedRecord = ClientRecord(10402, 4002, null, "com.example.denied", 13).apply {
            allowed = false
        }
        `when`(clientManager.getActiveClients()).thenReturn(listOf(allowedRecord, deniedRecord))
        `when`(configManager.find(10401)).thenReturn(ShizukuConfig.PackageEntry(10401, ConfigManager.FLAG_ALLOWED))
        `when`(configManager.find(10402)).thenReturn(ShizukuConfig.PackageEntry(10402, ConfigManager.FLAG_DENIED))
        `when`(clientManager.isOneTimeGranted(10401)).thenReturn(false)
        `when`(clientManager.isOneTimeGranted(10402)).thenReturn(false)

        val coordinator = PermissionGrantCoordinator(
            configManager = configManager,
            clientManager = clientManager,
            userServiceManager = userServiceManager,
            nightEndpointProvider = { null },
            mainHandler = null,
            onPermissionRevokedForUid = { _, _ -> },
            packagesForUid = { emptyList() },
            forceStopPackage = { _, _ -> },
            syncRuntimePermissions = { _, _ -> }
        )

        coordinator.setAccessPaused(true)
        assertFalse(allowedRecord.allowed)
        assertFalse(deniedRecord.allowed)
        verify(configManager).setAccessPaused(true)
        verify(userServiceManager).setAccessPaused(true)

        coordinator.setAccessPaused(false)
        assertTrue(allowedRecord.allowed)
        assertFalse(deniedRecord.allowed)
        verify(configManager).setAccessPaused(false)
        verify(userServiceManager).setAccessPaused(false)
    }

    @Test
    fun `enforceUserPolicyOnActiveClients revokes disallowed secondary user clients`() {
        val configManager = mock(ShizukuConfigManager::class.java)
        val clientManager = mock(ShizukuClientManager::class.java)
        val userServiceManager = mock(ShizukuUserServiceManager::class.java)
        val revokedUids = mutableListOf<Int>()

        // uid 10_10500 belongs to user 10; uid 10500 belongs to user 0.
        val user0Record = ClientRecord(10500, 5001, null, "com.example.primary", 13).apply { allowed = true }
        val user10Record = ClientRecord(1_010_500, 5002, null, "com.example.work", 13).apply { allowed = true }

        `when`(configManager.isAccessPaused()).thenReturn(false)
        `when`(clientManager.getActiveClients()).thenReturn(listOf(user0Record, user10Record))
        `when`(configManager.isUserAllowed(0)).thenReturn(true)
        `when`(configManager.isUserAllowed(10)).thenReturn(false)
        `when`(configManager.find(10500)).thenReturn(ShizukuConfig.PackageEntry(10500, ConfigManager.FLAG_ALLOWED))
        `when`(clientManager.isOneTimeGranted(10500)).thenReturn(false)

        val coordinator = PermissionGrantCoordinator(
            configManager = configManager,
            clientManager = clientManager,
            userServiceManager = userServiceManager,
            nightEndpointProvider = { null },
            mainHandler = null,
            onPermissionRevokedForUid = { uid, _ -> revokedUids.add(uid) },
            packagesForUid = { emptyList() },
            forceStopPackage = { _, _ -> },
            syncRuntimePermissions = { _, _ -> }
        )

        coordinator.enforceUserPolicyOnActiveClients()

        assertTrue(user0Record.allowed)
        assertFalse(user10Record.allowed)
        assertEquals(listOf(1_010_500), revokedUids)
    }
}
