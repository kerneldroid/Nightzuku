package rikka.shizuku.server

import android.content.pm.PackageManager
import android.os.Handler
import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap
import kerneldroid.nightzuku.api.LegacyParcelCodec
import rikka.hidden.compat.ActivityManagerApis
import rikka.hidden.compat.PackageManagerApis
import rikka.shizuku.ShizukuApiConstants
import rikka.shizuku.server.util.Android17Compat
import rikka.shizuku.server.util.OsUtils
import rikka.shizuku.server.util.UserHandleCompat

/**
 * Coordinates permission prompt anti-forgery windows, timed access grant countdowns,
 * one-time grants, global pause propagation, and runtime permission synchronization.
 */
internal class PermissionGrantCoordinator(
    private val configManager: ShizukuConfigManager,
    private val clientManager: ShizukuClientManager,
    private val userServiceManager: ShizukuUserServiceManager,
    private val nightEndpointProvider: () -> NightServiceEndpoint?,
    private val mainHandler: Handler?,
    private val onPermissionRevokedForUid: (uid: Int, fallbackPackages: List<String>) -> Unit,
    private val elapsedRealtimeMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val currentTimeMillis: () -> Long = { System.currentTimeMillis() },
    private val packagesForUid: (Int) -> List<String> = { uid -> PackageManagerApis.getPackagesForUidNoThrow(uid) },
    private val forceStopPackage: (String, Int) -> Unit = { pkg, userId ->
        ActivityManagerApis.forceStopPackageNoThrow(pkg, userId)
    },
    private val syncRuntimePermissions: (uid: Int, allowed: Boolean) -> Unit = { uid, allowed ->
        defaultSyncRuntimePermissionsForUid(uid, allowed)
    },
    private val onPermissionGrantedForUid: (uid: Int) -> Unit = { uid ->
        BinderSender.dispatchToUid(uid)
    }
) {

    internal enum class PromptValidation {
        VALID,
        MISSING,
        EXPIRED
    }

    /** Tracks active permission prompts by (uid, pid, requestCode) -> elapsedRealtimeMs to block forged/expired replies. */
    private val openPrompts = ConcurrentHashMap<Triple<Int, Int, Int>, Long>()

    /** Tracks timed access grants by uid -> expiration elapsedRealtimeMs and scheduled revocation callbacks. */
    private val accessTimerExpiry = ConcurrentHashMap<Int, Long>()
    private val accessTimerRunnables = ConcurrentHashMap<Int, Runnable>()

    internal fun registerOpenPrompt(uid: Int, pid: Int, requestCode: Int) {
        val now = elapsedRealtimeMs()
        openPrompts.entries.removeIf { now - it.value > PROMPT_ANSWER_WINDOW_MS }
        openPrompts[Triple(uid, pid, requestCode)] = now
    }

    internal fun consumeOpenPrompt(uid: Int, pid: Int, requestCode: Int): PromptValidation {
        val openedAt = openPrompts.remove(Triple(uid, pid, requestCode))
            ?: return PromptValidation.MISSING
        return if (elapsedRealtimeMs() - openedAt > PROMPT_ANSWER_WINDOW_MS) {
            PromptValidation.EXPIRED
        } else {
            PromptValidation.VALID
        }
    }

    internal fun isTemporaryGrantActive(uid: Int): Boolean {
        return clientManager.isOneTimeGranted(uid) || getAccessTimerRemainingMs(uid) > 0L
    }

    internal fun getAccessTimerRemainingMs(uid: Int): Long {
        val expiry = accessTimerExpiry[uid] ?: return 0L
        val remaining = expiry - elapsedRealtimeMs()
        if (remaining <= 0L) {
            accessTimerExpiry.remove(uid)
            return 0L
        }
        return remaining
    }

    internal fun cancelAccessTimer(uid: Int) {
        accessTimerExpiry.remove(uid)
        accessTimerRunnables.remove(uid)?.let { mainHandler?.removeCallbacks(it) }
        configManager.setAccessExpiry(uid, null, 0L)
    }

    internal fun restorePersistedAccessTimers() {
        val nowEpochMs = currentTimeMillis()
        for ((uid, expiresAtEpochMs) in configManager.entriesWithActiveExpiry()) {
            val remainingMs = expiresAtEpochMs - nowEpochMs
            if (remainingMs <= 0L) {
                revokeTimedGrantNow(uid)
            } else {
                scheduleAccessTimerCountdown(uid, remainingMs)
            }
        }
    }

    internal fun reconcileExpiredAccessTimers() {
        val now = elapsedRealtimeMs()
        for ((uid, expiry) in accessTimerExpiry) {
            if (expiry <= now) {
                val handler = mainHandler
                if (handler != null) {
                    handler.post { revokeTimedGrantNow(uid, expiry) }
                } else {
                    revokeTimedGrantNow(uid, expiry)
                }
            }
        }
    }

    internal fun revokeTimedGrantNow(uid: Int, expectedExpiry: Long? = null) {
        if (expectedExpiry != null) {
            if (!accessTimerExpiry.remove(uid, expectedExpiry)) return
        } else {
            accessTimerExpiry.remove(uid)
        }
        accessTimerRunnables.remove(uid)?.let { mainHandler?.removeCallbacks(it) }
        Service.LOGGER.i("Access timer expired for uid=%d, revoking grant", uid)
        clientManager.clearOneTimeGrant(uid)
        val pkgs = packagesForUid(uid).toMutableList()
        configManager.update(uid, pkgs, ConfigManager.MASK_PERMISSION, 0)
        configManager.setAccessExpiry(uid, pkgs, 0L)
        for (record in clientManager.findClients(uid)) {
            record.allowed = false
            pushPermissionState(record, false, 0)
            forceStopPackage(record.packageName, UserHandleCompat.getUserId(record.uid))
        }
        onPermissionRevokedForUid(uid, pkgs)
        syncRuntimePermissions(uid, false)
    }

    private fun scheduleAccessTimerCountdown(uid: Int, durationMs: Long) {
        val expiry = elapsedRealtimeMs() + durationMs
        accessTimerExpiry[uid] = expiry
        val runnable = Runnable {
            revokeTimedGrantNow(uid, expiry)
        }
        accessTimerRunnables[uid] = runnable
        mainHandler?.postDelayed(runnable, durationMs)
    }

    internal fun setAccessTimerForUid(uid: Int, durationMs: Long) {
        cancelAccessTimer(uid)
        if (durationMs <= 0L) {
            notifyCapabilitiesUpdated(uid)
            val stillAllowed = configManager.find(uid)?.isAllowed() == true || clientManager.isOneTimeGranted(uid)
            syncRuntimePermissions(uid, configManager.find(uid)?.isAllowed() == true)
            if (!stillAllowed) {
                val uidPackages = packagesForUid(uid)
                onPermissionRevokedForUid(uid, uidPackages)
            }
            return
        }

        val uidPackages = packagesForUid(uid).toMutableList()
        val expiresAtEpochMs = currentTimeMillis() + durationMs

        // Do not write permanent FLAG_ALLOWED to shizuku.json for timed grants.
        // Persist `expiresAt` and track the active countdown in `accessTimerExpiry` so
        // `isTemporaryGrantActive(uid)` is true while the timer runs and a server restart
        // never turns a temporary timer into a permanent grant.
        configManager.setAccessExpiry(uid, uidPackages, expiresAtEpochMs)
        scheduleAccessTimerCountdown(uid, durationMs)

        val paused = configManager.isAccessPaused()
        val caps = TransactGuard.effectiveCapabilities(configManager.find(uid), paused, oneTimeGranted = true)
        for (record in clientManager.findClients(uid)) {
            record.allowed = !paused
            pushPermissionState(record, false, caps)
        }
        syncRuntimePermissions(uid, true)
        if (!paused) {
            onPermissionGrantedForUid(uid)
        }
    }

    internal fun setOneTimeGrantForUid(uid: Int, enabled: Boolean) {
        cancelAccessTimer(uid)
        val uidPackages = packagesForUid(uid).toMutableList()
        val paused = configManager.isAccessPaused()
        if (enabled) {
            configManager.update(uid, uidPackages, ConfigManager.MASK_PERMISSION, 0)
            clientManager.markOneTimeGrant(uid)
            val entry = configManager.find(uid)
            val caps = TransactGuard.effectiveCapabilities(entry, paused, oneTimeGranted = true)
            for (record in clientManager.findClients(uid)) {
                record.allowed = !paused
                pushPermissionState(record, false, caps)
            }
            // Keep Android's runtime permission in sync with the one-time grant; it is revoked
            // again when the client process dies.
            syncRuntimePermissions(uid, true)
        } else {
            clientManager.clearOneTimeGrant(uid)
            configManager.update(uid, uidPackages, ConfigManager.MASK_PERMISSION, ConfigManager.FLAG_ALLOWED)
            val caps = TransactGuard.effectiveCapabilities(configManager.find(uid), paused)
            for (record in clientManager.findClients(uid)) {
                record.allowed = !paused
                pushPermissionState(record, false, caps)
            }
            syncRuntimePermissions(uid, true)
        }
        if (!paused) {
            onPermissionGrantedForUid(uid)
        }
    }

    internal fun setAccessPaused(paused: Boolean) {
        Service.LOGGER.i("setAccessPaused: %s", paused)
        configManager.setAccessPaused(paused)
        userServiceManager.setAccessPaused(paused)

        val activeClientUids = HashSet<Int>()
        for (record in clientManager.getActiveClients()) {
            activeClientUids.add(record.uid)
            val entry = configManager.find(record.uid)
            val tempGrant = isTemporaryGrantActive(record.uid)
            val allowed = !paused && (entry?.isAllowed() == true || tempGrant)
            val denied = !tempGrant && (entry?.isDenied() == true)
            val caps = TransactGuard.effectiveCapabilities(entry, paused, tempGrant)
            record.allowed = allowed
            pushPermissionState(record, denied, caps)
        }
        if (!paused) {
            val authorizedUids = LinkedHashSet<Int>()
            configManager.allowedUids()?.let { authorizedUids.addAll(it) }
            for (uid in accessTimerExpiry.keys) {
                if (getAccessTimerRemainingMs(uid) > 0L) {
                    authorizedUids.add(uid)
                }
            }
            for (uid in authorizedUids) {
                if (uid !in activeClientUids) {
                    onPermissionGrantedForUid(uid)
                }
            }
        }
    }

    internal fun notifyCapabilitiesUpdated(uid: Int) {
        val paused = configManager.isAccessPaused()
        val entry = configManager.find(uid)
        val tempGrant = isTemporaryGrantActive(uid)
        val allowed = !paused && (entry?.isAllowed() == true || tempGrant)
        val denied = !tempGrant && (entry?.isDenied() == true)
        val caps = TransactGuard.effectiveCapabilities(entry, paused, tempGrant)
        for (record in clientManager.findClients(uid)) {
            record.allowed = allowed
            pushPermissionState(record, denied, caps)
        }
    }

    internal fun pushPermissionState(record: ClientRecord, shouldShowRationale: Boolean, capabilities: Int) {
        val notifiedNight = nightEndpointProvider()?.notifyPermissionChanged(
            record.uid,
            record.pid,
            record.allowed,
            shouldShowRationale,
            capabilities
        ) ?: false
        val legacyClient = clientManager.getLegacyApplication(record.uid, record.pid)
            ?: if (!notifiedNight) record.client else null
        if (legacyClient != null) {
            try {
                LegacyParcelCodec.sendLegacyBindApplication(
                    legacyClient.asBinder(),
                    OsUtils.getUid(),
                    if (record.apiVersion == -1) 12 else ShizukuApiConstants.SERVER_VERSION,
                    ShizukuApiConstants.SERVER_PATCH_VERSION,
                    OsUtils.getSELinuxContext(),
                    record.allowed,
                    shouldShowRationale
                )
            } catch (t: Throwable) {
                Service.LOGGER.w(t, "Failed to push legacy permission state to uid=%d pid=%d", record.uid, record.pid)
            }
        }
    }

    internal fun handleClientProcessDied(uid: Int, packageName: String?) {
        val nightEndpoint = nightEndpointProvider()
        val remaining = clientManager.findClients(uid).filter { record ->
            record.client?.asBinder()?.pingBinder() == true || (nightEndpoint?.hasNightCallback(record.pid) == true)
        }
        if (remaining.isNotEmpty()) {
            return
        }
        val hasActiveTimer = getAccessTimerRemainingMs(uid) > 0L
        val wasOneTime = if (!hasActiveTimer) clientManager.clearOneTimeGrant(uid) else false
        val hasPermanentGrant = configManager.find(uid)?.isAllowed() == true || hasActiveTimer
        if (wasOneTime || !hasPermanentGrant) {
            val packages = if (packageName != null) {
                listOf(packageName)
            } else {
                packagesForUid(uid)
            }
            onPermissionRevokedForUid(uid, packages)
            syncRuntimePermissions(uid, false)
        }
    }

    /**
     * Checks all UIDs currently marked allowed in `ShizukuConfigManager`: if the user revoked
     * `kerneldroid.nightzuku.permission.API` via Android system Settings, revokes the in-memory
     * grant, pushes the updated state to live clients, and tears down running UserServices for that UID.
     */
    internal fun reconcileRuntimePermissionRevocations() {
        if (!Android17Compat.isPermissionOwnedAsDangerous(ServerConstants.PERMISSION, ManagerIdentity.packageName)) {
            return
        }
        for (uid in configManager.allowedUids()) {
            val packages = configManager.packagesForUid(uid)
            if (packages.isEmpty()) continue

            val userId = UserHandleCompat.getUserId(uid)
            var declaresRuntimePermission = false
            var anyGranted = false
            var anyUnknown = false

            for (pkg in packages) {
                val pi = Android17Compat.getPackageInfo(
                    pkg,
                    PackageManager.GET_PERMISSIONS.toLong(),
                    userId
                ) ?: continue
                if (pi.requestedPermissions?.contains(ServerConstants.PERMISSION) == true) {
                    declaresRuntimePermission = true
                    val permResult = try {
                        Android17Compat.checkPermissionOrNull(ServerConstants.PERMISSION, pkg, userId)
                    } catch (_: Throwable) {
                        null
                    }
                    if (permResult == null) {
                        anyUnknown = true
                        break
                    }
                    if (permResult == PackageManager.PERMISSION_GRANTED) {
                        anyGranted = true
                        break
                    }
                }
            }

            if (declaresRuntimePermission && !anyGranted && !anyUnknown) {
                Service.LOGGER.i("Runtime permission revoked in system settings for uid=%d, revoking grant", uid)
                configManager.update(uid, null, ConfigManager.MASK_PERMISSION, ConfigManager.FLAG_DENIED)
                val denied = true
                for (record in clientManager.findClients(uid)) {
                    record.allowed = false
                    pushPermissionState(record, denied, 0)
                }
                onPermissionRevokedForUid(uid, packages)
            }
        }
    }

    internal fun enforceUserPolicyOnActiveClients() {
        val paused = configManager.isAccessPaused()
        for (record in clientManager.getActiveClients()) {
            val userId = UserHandleCompat.getUserId(record.uid)
            val userAllowed = configManager.isUserAllowed(userId)
            if (!userAllowed) {
                record.allowed = false
                pushPermissionState(record, true, 0)
                onPermissionRevokedForUid(record.uid, listOf(record.packageName))
            } else if (!paused) {
                val entry = configManager.find(record.uid)
                val tempGrant = isTemporaryGrantActive(record.uid)
                val allowed = entry?.isAllowed() == true || tempGrant
                record.allowed = allowed
                val caps = TransactGuard.effectiveCapabilities(entry, false, tempGrant)
                pushPermissionState(record, entry?.isDenied() == true && !tempGrant, caps)
            }
        }
    }

    internal fun syncRuntimePermissionsForUid(uid: Int, allowed: Boolean) {
        syncRuntimePermissions(uid, allowed)
    }

    companion object {
        internal const val PROMPT_ANSWER_WINDOW_MS = 5 * 60 * 1000L

        private fun defaultSyncRuntimePermissionsForUid(uid: Int, allowed: Boolean) {
            if (!Android17Compat.isPermissionOwnedAsDangerous(ServerConstants.PERMISSION, ManagerIdentity.packageName)) {
                return
            }
            val userId = UserHandleCompat.getUserId(uid)
            for (packageName in PackageManagerApis.getPackagesForUidNoThrow(uid)) {
                val pi = Android17Compat.getPackageInfo(
                    packageName, PackageManager.GET_PERMISSIONS.toLong(), userId
                ) ?: continue
                val requestedPermissions = pi.requestedPermissions ?: continue

                if (requestedPermissions.contains(ServerConstants.PERMISSION)) {
                    try {
                        if (allowed) {
                            Android17Compat.grantRuntimePermission(packageName, ServerConstants.PERMISSION, userId)
                        } else {
                            Android17Compat.revokeRuntimePermission(packageName, ServerConstants.PERMISSION, userId)
                        }
                    } catch (t: Throwable) {
                        Service.LOGGER.w(t, "Failed to sync %s for %s", ServerConstants.PERMISSION, packageName)
                    }
                }
            }
        }
    }
}
