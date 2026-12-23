package rikka.shizuku.server

import android.os.Binder
import android.os.Bundle
import android.os.Parcel
import android.os.Parcelable
import kerneldroid.nightzuku.api.NightProtocol
import kerneldroid.nightzuku.util.PackageSignatureVerifier
import rikka.hidden.compat.ActivityManagerApis
import rikka.hidden.compat.PackageManagerApis
import rikka.shizuku.ShizukuApiConstants
import rikka.shizuku.nightdog.NightDog
import rikka.shizuku.server.util.Android17Compat
import rikka.shizuku.server.util.OsUtils
import rikka.shizuku.server.util.ServerSmartLogCollector
import rikka.shizuku.server.util.UserHandleCompat

/**
 * Dispatches custom Nightzuku manager and server control Binder transactions
 * ([ServerConstants.BINDER_TRANSACTION_getApplications]..[ServerConstants.BINDER_TRANSACTION_commitOffline]).
 */
internal class ManagerTransactionDispatcher(
    private val service: ShizukuService
) {

    internal fun dispatch(code: Int, data: Parcel, reply: Parcel?): Boolean {
        when (code) {
            ServerConstants.BINDER_TRANSACTION_prepareOffline,
            ServerConstants.BINDER_TRANSACTION_commitOffline -> {
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                if (!service.checkCallerManagerPermission("offlineRestart", Binder.getCallingUid(), Binder.getCallingPid()) ||
                    !service.verifyManagerSignature(forceFresh = true)
                ) {
                    throw SecurityException("Manager identity required")
                }
                if (code == ServerConstants.BINDER_TRANSACTION_prepareOffline) {
                    if (reply == null || data.dataAvail() != 0) return true
                    OfflineSession.prepare(reply)
                } else {
                    if (data.dataAvail() != 12) return true
                    val ticket = data.readLong()
                    val reason = data.readInt()
                    if (OfflineSession.claim(ticket, reason)) service.exitForOfflineSession(reason)
                }
                return true
            }
            ServerConstants.BINDER_TRANSACTION_getApplications -> {
                val replyParcel = reply ?: return true
                val callingUid = Binder.getCallingUid()
                val callingPid = Binder.getCallingPid()
                if (!service.checkCallerPermission(
                        "getApplications",
                        callingUid,
                        callingPid,
                        service.clientManager.findClient(callingUid, callingPid)
                    )
                ) {
                    replyParcel.writeException(SecurityException("Permission denied"))
                    return true
                }
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                val userId = data.readInt()
                val result = service.getApplications(userId)
                replyParcel.writeNoException()
                result.writeToParcel(replyParcel, Parcelable.PARCELABLE_WRITE_RETURN_VALUE)
                return true
            }
            ServerConstants.BINDER_TRANSACTION_setNightDogEnabled -> {
                val replyParcel = reply ?: return true
                if (!service.checkCallerManagerPermission("setNightDogEnabled", Binder.getCallingUid(), Binder.getCallingPid())) {
                    replyParcel.writeException(SecurityException("Permission denied"))
                    return true
                }
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                val enabled = data.readInt() != 0
                Service.LOGGER.i("setNightDogEnabled: %s", enabled)
                synchronized(service.configManager) {
                    service.configManager.setNightDogEnabled(enabled)
                    service.applyNightDogState(enabled)
                }
                replyParcel.writeNoException()
                return true
            }
            ServerConstants.BINDER_TRANSACTION_getNightDogEnabled -> {
                val replyParcel = reply ?: return true
                if (!service.checkCallerManagerPermission("getNightDogEnabled", Binder.getCallingUid(), Binder.getCallingPid())) {
                    replyParcel.writeException(SecurityException("Permission denied"))
                    return true
                }
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                replyParcel.writeNoException()
                replyParcel.writeInt(if (service.configManager.getNightDogEnabled()) 1 else 0)
                return true
            }
            ServerConstants.BINDER_TRANSACTION_getNightDogStatus -> {
                val replyParcel = reply ?: return true
                if (!service.checkCallerManagerPermission("getNightDogStatus", Binder.getCallingUid(), Binder.getCallingPid())) {
                    replyParcel.writeException(SecurityException("Permission denied"))
                    return true
                }
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                val services = ArrayList(NightDog.getBoundServiceNames())
                val statusBundle = Bundle().apply {
                    putBoolean("enabled", service.configManager.getNightDogEnabled())
                    putBoolean("started", NightDog.isStarted())
                    putInt("boundServicesCount", services.size)
                    putInt("totalRebinds", NightDog.getTotalRebinds())
                    putLong("beatCount", NightDog.getBeatCount())
                    putLong("uptimeMs", NightDog.getUptimeMs())
                    putStringArrayList("boundServices", services)
                }
                replyParcel.writeNoException()
                replyParcel.writeBundle(statusBundle)
                return true
            }
            ServerConstants.BINDER_TRANSACTION_claimUserServiceLaunch -> {
                val replyParcel = reply ?: return true
                if (Binder.getCallingUid() != OsUtils.getUid()) {
                    replyParcel.writeException(SecurityException("Permission denied"))
                    return true
                }
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                val token = data.readString()
                val claimed = token != null && service.userServiceManager.claimUserServiceLaunch(token, Binder.getCallingPid())
                replyParcel.writeNoException()
                replyParcel.writeInt(if (claimed) 1 else 0)
                return true
            }
            ServerConstants.BINDER_TRANSACTION_setAccessPaused -> {
                val replyParcel = reply ?: return true
                if (!service.checkCallerManagerPermission("setAccessPaused", Binder.getCallingUid(), Binder.getCallingPid())) {
                    replyParcel.writeException(SecurityException("Permission denied"))
                    return true
                }
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                val paused = data.readInt() != 0
                service.setAccessPaused(paused)
                replyParcel.writeNoException()
                return true
            }
            ServerConstants.BINDER_TRANSACTION_getAccessPaused -> {
                val replyParcel = reply ?: return true
                if (!service.checkCallerManagerPermission("getAccessPaused", Binder.getCallingUid(), Binder.getCallingPid())) {
                    replyParcel.writeException(SecurityException("Permission denied"))
                    return true
                }
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                replyParcel.writeNoException()
                replyParcel.writeInt(if (service.configManager.isAccessPaused()) 1 else 0)
                return true
            }
            ServerConstants.BINDER_TRANSACTION_setOneTimeGrant -> {
                val replyParcel = reply ?: return true
                if (!service.checkCallerManagerPermission("setOneTimeGrant", Binder.getCallingUid(), Binder.getCallingPid())) {
                    replyParcel.writeException(SecurityException("Permission denied"))
                    return true
                }
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                val targetUid = data.readInt()
                val enabled = data.readInt() != 0
                service.setOneTimeGrantForUid(targetUid, enabled)
                replyParcel.writeNoException()
                return true
            }
            ServerConstants.BINDER_TRANSACTION_isOneTimeGrant -> {
                val replyParcel = reply ?: return true
                if (!service.checkCallerManagerPermission("isOneTimeGrant", Binder.getCallingUid(), Binder.getCallingPid())) {
                    replyParcel.writeException(SecurityException("Permission denied"))
                    return true
                }
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                val targetUid = data.readInt()
                replyParcel.writeNoException()
                replyParcel.writeInt(if (service.clientManager.isOneTimeGranted(targetUid)) 1 else 0)
                return true
            }
            ServerConstants.BINDER_TRANSACTION_setAccessTimer -> {
                val replyParcel = reply ?: return true
                if (!service.checkCallerManagerPermission("setAccessTimer", Binder.getCallingUid(), Binder.getCallingPid())) {
                    replyParcel.writeException(SecurityException("Permission denied"))
                    return true
                }
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                val targetUid = data.readInt()
                val durationMs = data.readLong()
                service.setAccessTimerForUid(targetUid, durationMs)
                replyParcel.writeNoException()
                return true
            }
            ServerConstants.BINDER_TRANSACTION_getAccessTimerRemaining -> {
                val replyParcel = reply ?: return true
                if (!service.checkCallerManagerPermission("getAccessTimerRemaining", Binder.getCallingUid(), Binder.getCallingPid())) {
                    replyParcel.writeException(SecurityException("Permission denied"))
                    return true
                }
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                val targetUid = data.readInt()
                replyParcel.writeNoException()
                replyParcel.writeLong(service.getAccessTimerRemainingMs(targetUid))
                return true
            }
            ServerConstants.BINDER_TRANSACTION_forceStopApp -> {
                val replyParcel = reply ?: return true
                if (!service.checkCallerManagerPermission("forceStopApp", Binder.getCallingUid(), Binder.getCallingPid())) {
                    replyParcel.writeException(SecurityException("Permission denied"))
                    return true
                }
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                val packageName = data.readString()
                val targetUid = data.readInt()
                val userId = UserHandleCompat.getUserId(targetUid)
                val pkgs = if (!packageName.isNullOrBlank()) {
                    listOf(packageName)
                } else {
                    PackageManagerApis.getPackagesForUidNoThrow(targetUid)
                }
                for (pkg in pkgs) {
                    ActivityManagerApis.forceStopPackageNoThrow(pkg, userId)
                }
                service.onPermissionRevokedForUid(targetUid, pkgs)
                replyParcel.writeNoException()
                return true
            }
            ServerConstants.BINDER_TRANSACTION_getAppControlInfo -> {
                val replyParcel = reply ?: return true
                if (!service.checkCallerManagerPermission("getAppControlInfo", Binder.getCallingUid(), Binder.getCallingPid())) {
                    replyParcel.writeException(SecurityException("Permission denied"))
                    return true
                }
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                val targetUid = data.readInt()
                val entry = service.configManager.find(targetUid)
                val rawCaps = (entry?.flags ?: 0) and NightProtocol.MASK_CAPABILITIES
                val caps = if (rawCaps == 0) NightProtocol.DEFAULT_CAPABILITIES else rawCaps
                val activePids = service.clientManager.findClients(targetUid)
                    .filter { it.client?.asBinder()?.pingBinder() == true || service.nightEndpoint.hasNightCallback(it.pid) }
                    .map { it.pid }
                    .distinct()
                    .toIntArray()
                val signer = entry?.signers?.firstOrNull() ?: run {
                    val userId = UserHandleCompat.getUserId(targetUid)
                    val pkg = PackageManagerApis.getPackagesForUidNoThrow(targetUid).firstOrNull()
                    if (pkg != null) {
                        val pi = Android17Compat.getPackageInfo(pkg, PackageSignatureVerifier.signatureLookupFlags(), userId)
                        if (pi != null) PackageSignatureVerifier.extractSignerDigests(pi)?.firstOrNull().orEmpty() else ""
                    } else ""
                }
                val timerRemainingMs = service.getAccessTimerRemainingMs(targetUid)
                val oneTime = service.clientManager.isOneTimeGranted(targetUid)
                val bundle = Bundle().apply {
                    putBoolean("allowed", entry?.isAllowed() == true || oneTime || timerRemainingMs > 0L)
                    putBoolean("oneTime", oneTime)
                    putLong("timerRemainingMs", timerRemainingMs)
                    putInt("capabilities", caps)
                    putLong("lastConnectedAt", service.configManager.getLastConnectedAt(targetUid))
                    putIntArray("activePids", activePids)
                    putString("signerSha256", signer)
                }
                replyParcel.writeNoException()
                replyParcel.writeBundle(bundle)
                return true
            }
            ServerConstants.BINDER_TRANSACTION_requestBinderForClient -> {
                val replyParcel = reply ?: return true
                val callingUid = Binder.getCallingUid()
                val callingPid = Binder.getCallingPid()
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                val targetUid = data.readInt()
                val targetPid = data.readInt()
                if (!service.checkCallerManagerPermission("requestBinderForClient", callingUid, callingPid) && callingUid != targetUid) {
                    replyParcel.writeException(SecurityException("Permission denied"))
                    return true
                }
                BinderSender.dispatchToUid(targetUid, targetPid)
                replyParcel.writeNoException()
                return true
            }
            ServerConstants.BINDER_TRANSACTION_getSmartLogs -> {
                val replyParcel = reply ?: return true
                if (!service.checkCallerManagerPermission("getSmartLogs", Binder.getCallingUid(), Binder.getCallingPid())) {
                    replyParcel.writeException(SecurityException("Permission denied"))
                    return true
                }
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                val bundle = ServerSmartLogCollector.buildSmartLogsBundle()
                replyParcel.writeNoException()
                replyParcel.writeBundle(bundle)
                return true
            }
            ServerConstants.BINDER_TRANSACTION_clearSmartLogs -> {
                val replyParcel = reply ?: return true
                if (!service.checkCallerManagerPermission("clearSmartLogs", Binder.getCallingUid(), Binder.getCallingPid())) {
                    replyParcel.writeException(SecurityException("Permission denied"))
                    return true
                }
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                ServerSmartLogCollector.clearSmartLogs()
                replyParcel.writeNoException()
                return true
            }
            ServerConstants.BINDER_TRANSACTION_getSecurityPolicy -> {
                val replyParcel = reply ?: return true
                if (!service.checkCallerManagerPermission("getSecurityPolicy", Binder.getCallingUid(), Binder.getCallingPid())) {
                    replyParcel.writeException(SecurityException("Permission denied"))
                    return true
                }
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                val bundle = service.configManager.getSecurityPolicyBundle()
                replyParcel.writeNoException()
                replyParcel.writeBundle(bundle)
                return true
            }
            ServerConstants.BINDER_TRANSACTION_setSecurityPolicy -> {
                val replyParcel = reply ?: return true
                if (!service.checkCallerManagerPermission("setSecurityPolicy", Binder.getCallingUid(), Binder.getCallingPid())) {
                    replyParcel.writeException(SecurityException("Permission denied"))
                    return true
                }
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                val bundle = data.readBundle(ShizukuService::class.java.classLoader)
                if (bundle != null) {
                    if (bundle.containsKey("accessPaused")) {
                        service.setAccessPaused(bundle.getBoolean("accessPaused"))
                    }
                    val policyChanged = service.configManager.updateSecurityPolicy(bundle)
                    if (policyChanged) {
                        service.enforceUserPolicyOnActiveClients()
                        BinderSender.dispatchTask {
                            service.sendBinderToClient()
                        }
                    }
                }
                replyParcel.writeNoException()
                return true
            }
            ServerConstants.BINDER_TRANSACTION_getDeviceUsers -> {
                val replyParcel = reply ?: return true
                if (!service.checkCallerManagerPermission("getDeviceUsers", Binder.getCallingUid(), Binder.getCallingPid())) {
                    replyParcel.writeException(SecurityException("Permission denied"))
                    return true
                }
                data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
                val snapshots = service.configManager.getDeviceUsersSnapshot()
                val bundle = Bundle().apply {
                    putIntArray("userIds", snapshots.map { it.userId }.toIntArray())
                    putStringArrayList("userNames", ArrayList(snapshots.map { it.name }))
                    putStringArrayList("userKinds", ArrayList(snapshots.map { it.kind.wireName }))
                    putBooleanArray("userAllowed", snapshots.map { it.allowed }.toBooleanArray())
                }
                replyParcel.writeNoException()
                replyParcel.writeBundle(bundle)
                return true
            }
            else -> return false
        }
    }
}
