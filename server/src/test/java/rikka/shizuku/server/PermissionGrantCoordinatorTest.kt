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

    private class Harness(
        var nowElapsed: Long = 10_000L,
        var nowEpoch: Long = 1_700_000_000_000L,
        packagesForUid: (Int) -> List<String> = { emptyList() }
    ) {
        val configManager: ShizukuConfigManager = mock(ShizukuConfigManager::class.java)
        val clientManager: ShizukuClientManager = mock(ShizukuClientManager::class.java)
        val userServiceManager: ShizukuUserServiceManager = mock(ShizukuUserServiceManager::class.java)
        val revokedUids = mutableListOf<Pair<Int, List<String>>>()
        val grantedUids = mutableListOf<Int>()
        val syncedRuntime = mutableListOf<Pair<Int, Boolean>>()
        val forceStopped = mutableListOf<Pair<String, Int>>()

        val coordinator = PermissionGrantCoordinator(
            configManager = configManager,
            clientManager = clientManager,
            userServiceManager = userServiceManager,
            nightEndpointProvider = { null },
            mainHandler = null,
            onPermissionRevokedForUid = { uid, pkgs -> revokedUids.add(uid to pkgs) },
            elapsedRealtimeMs = { nowElapsed },
            currentTimeMillis = { nowEpoch },
            packagesForUid = packagesForUid,
            forceStopPackage = { pkg, userId -> forceStopped.add(pkg to userId) },
            syncRuntimePermissions = { uid, allowed -> syncedRuntime.add(uid to allowed) },
            onPermissionGrantedForUid = { uid -> grantedUids.add(uid) }
        )
    }

    @Test
    fun `open prompt tracking blocks unsolicited replies, replays, and expired prompts`() {
        val h = Harness()

        assertEquals(
            PermissionGrantCoordinator.PromptValidation.MISSING,
            h.coordinator.consumeOpenPrompt(10100, 2001, 42)
        )

        h.coordinator.registerOpenPrompt(10100, 2001, 42)
        assertEquals(
            PermissionGrantCoordinator.PromptValidation.VALID,
            h.coordinator.consumeOpenPrompt(10100, 2001, 42)
        )
        assertEquals(
            PermissionGrantCoordinator.PromptValidation.MISSING,
            h.coordinator.consumeOpenPrompt(10100, 2001, 42)
        )

        h.coordinator.registerOpenPrompt(10100, 2001, 99)
        h.nowElapsed += PermissionGrantCoordinator.PROMPT_ANSWER_WINDOW_MS + 1L
        assertEquals(
            PermissionGrantCoordinator.PromptValidation.EXPIRED,
            h.coordinator.consumeOpenPrompt(10100, 2001, 99)
        )
    }

    @Test
    fun `timed access grant tracks remaining time, dispatches binder, and revokes cleanly on expiration`() {
        val h = Harness(nowElapsed = 50_000L, packagesForUid = { listOf("com.example.timed") })
        val clientRecord = ClientRecord(10200, 3001, null, "com.example.timed", 13).apply { allowed = false }

        `when`(h.configManager.isAccessPaused()).thenReturn(false)
        `when`(h.configManager.find(10200)).thenReturn(null)
        `when`(h.clientManager.findClients(10200)).thenReturn(listOf(clientRecord))
        `when`(h.clientManager.isOneTimeGranted(10200)).thenReturn(false)

        h.coordinator.setAccessTimerForUid(10200, 60_000L)
        assertTrue(h.coordinator.isTemporaryGrantActive(10200))
        assertEquals(60_000L, h.coordinator.getAccessTimerRemainingMs(10200))
        assertTrue(clientRecord.allowed)
        assertEquals(listOf(10200), h.grantedUids)
        assertEquals(listOf(10200 to true), h.syncedRuntime)
        verify(h.configManager).setAccessExpiry(10200, mutableListOf("com.example.timed"), h.nowEpoch + 60_000L)

        h.nowElapsed += 60_001L
        h.coordinator.reconcileExpiredAccessTimers()

        assertFalse(h.coordinator.isTemporaryGrantActive(10200))
        assertEquals(0L, h.coordinator.getAccessTimerRemainingMs(10200))
        assertFalse(clientRecord.allowed)
        assertEquals(listOf(10200 to listOf("com.example.timed")), h.revokedUids)
        assertEquals(listOf("com.example.timed" to 0), h.forceStopped)
        assertEquals(listOf(10200 to true, 10200 to false), h.syncedRuntime)
    }

    @Test
    fun `one-time and timed grants dispatch binder to already-running clients when not paused`() {
        val h = Harness(packagesForUid = { listOf("com.example.client") })
        `when`(h.clientManager.findClients(10600)).thenReturn(emptyList())
        `when`(h.configManager.find(10600)).thenReturn(null)

        // While paused, granting should not push the binder yet.
        `when`(h.configManager.isAccessPaused()).thenReturn(true)
        h.coordinator.setOneTimeGrantForUid(10600, true)
        h.coordinator.setAccessTimerForUid(10600, 30_000L)
        assertEquals(emptyList<Int>(), h.grantedUids)

        // When unpaused, both one-time and permanent transitions dispatch the binder.
        `when`(h.configManager.isAccessPaused()).thenReturn(false)
        h.coordinator.setOneTimeGrantForUid(10600, true)
        h.coordinator.setOneTimeGrantForUid(10600, false)
        assertEquals(listOf(10600, 10600), h.grantedUids)
    }

    @Test
    fun `restorePersistedAccessTimers revokes expired entries and restores active countdowns`() {
        val h = Harness(nowElapsed = 1_000L, packagesForUid = { listOf("com.example.app") })

        `when`(h.configManager.entriesWithActiveExpiry()).thenReturn(
            listOf(
                10301 to (h.nowEpoch - 5_000L),
                10302 to (h.nowEpoch + 30_000L)
            )
        )
        `when`(h.clientManager.findClients(10301)).thenReturn(emptyList())
        `when`(h.clientManager.isOneTimeGranted(10302)).thenReturn(false)

        h.coordinator.restorePersistedAccessTimers()

        assertEquals(listOf(10301), h.revokedUids.map { it.first })
        assertEquals(0L, h.coordinator.getAccessTimerRemainingMs(10301))
        assertEquals(30_000L, h.coordinator.getAccessTimerRemainingMs(10302))
        assertTrue(h.coordinator.isTemporaryGrantActive(10302))
    }

    @Test
    fun `setAccessPaused suspends active clients and restores allowed clients on unpause`() {
        val h = Harness()
        val allowedRecord = ClientRecord(10401, 4001, null, "com.example.allowed", 13).apply { allowed = true }
        val deniedRecord = ClientRecord(10402, 4002, null, "com.example.denied", 13).apply { allowed = false }

        `when`(h.clientManager.getActiveClients()).thenReturn(listOf(allowedRecord, deniedRecord))
        `when`(h.configManager.find(10401)).thenReturn(ShizukuConfig.PackageEntry(10401, ConfigManager.FLAG_ALLOWED))
        `when`(h.configManager.find(10402)).thenReturn(ShizukuConfig.PackageEntry(10402, ConfigManager.FLAG_DENIED))
        `when`(h.configManager.allowedUids()).thenReturn(listOf(10401, 10403))
        `when`(h.clientManager.isOneTimeGranted(10401)).thenReturn(false)
        `when`(h.clientManager.isOneTimeGranted(10402)).thenReturn(false)

        h.coordinator.setAccessPaused(true)
        assertFalse(allowedRecord.allowed)
        assertFalse(deniedRecord.allowed)
        assertEquals(emptyList<Int>(), h.grantedUids)
        verify(h.configManager).setAccessPaused(true)
        verify(h.userServiceManager).setAccessPaused(true)

        h.coordinator.setAccessPaused(false)
        assertTrue(allowedRecord.allowed)
        assertFalse(deniedRecord.allowed)
        assertEquals(listOf(10403), h.grantedUids)
        verify(h.configManager).setAccessPaused(false)
        verify(h.userServiceManager).setAccessPaused(false)
    }

    @Test
    fun `enforceUserPolicyOnActiveClients revokes disallowed secondary user clients`() {
        val h = Harness()
        val user0Record = ClientRecord(10500, 5001, null, "com.example.primary", 13).apply { allowed = true }
        val user10Record = ClientRecord(1_010_500, 5002, null, "com.example.work", 13).apply { allowed = true }

        `when`(h.configManager.isAccessPaused()).thenReturn(false)
        `when`(h.clientManager.getActiveClients()).thenReturn(listOf(user0Record, user10Record))
        `when`(h.configManager.isUserAllowed(0)).thenReturn(true)
        `when`(h.configManager.isUserAllowed(10)).thenReturn(false)
        `when`(h.configManager.find(10500)).thenReturn(ShizukuConfig.PackageEntry(10500, ConfigManager.FLAG_ALLOWED))
        `when`(h.clientManager.isOneTimeGranted(10500)).thenReturn(false)

        h.coordinator.enforceUserPolicyOnActiveClients()

        assertTrue(user0Record.allowed)
        assertFalse(user10Record.allowed)
        assertEquals(listOf(1_010_500), h.revokedUids.map { it.first })
    }
}
