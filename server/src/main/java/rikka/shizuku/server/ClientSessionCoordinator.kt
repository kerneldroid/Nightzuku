package rikka.shizuku.server

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.UserInfo
import android.os.Binder
import android.os.Build
import android.os.Bundle
import kerneldroid.nightzuku.api.LegacyParcelCodec
import kerneldroid.nightzuku.api.NightProtocol
import moe.shizuku.server.IShizukuApplication
import rikka.hidden.compat.ActivityManagerApis
import rikka.hidden.compat.PackageManagerApis
import rikka.shizuku.ShizukuApiConstants
import rikka.shizuku.server.util.Android17Compat
import rikka.shizuku.server.util.OsUtils
import rikka.shizuku.server.util.UserHandleCompat
import rikka.shizuku.server.util.UsersCompat

/**
 * Coordinates client attachment (Nightzuku native wire and legacy Shizuku wire) and
 * permission confirmation prompt lifecycles for [ShizukuService].
 */
internal class ClientSessionCoordinator(
    private val service: ShizukuService,
    private val permissionCoordinator: PermissionGrantCoordinator
) {

    fun attachNightClient(
        callingUid: Int,
        callingPid: Int,
        bridgeApp: IShizukuApplication,
        packageName: String,
        protocolVersion: Int
    ): ClientRecord? {
        val isManager = ManagerIdentity.packageName == packageName &&
            service.checkCallerManagerPermission("attachNightClient", callingUid, callingPid)
        if (!isManager && !service.configManager.isUserAllowed(UserHandleCompat.getUserId(callingUid))) {
            Service.LOGGER.w(
                "Rejected attachNightClient from disallowed user %d (%s)",
                UserHandleCompat.getUserId(callingUid),
                packageName
            )
            return null
        }

        var record = service.clientManager.findClient(callingUid, callingPid)
        var existed = record != null
        if (record == null) {
            synchronized(service) {
                record = service.clientManager.findClient(callingUid, callingPid)
                if (record != null) {
                    existed = true
                } else {
                    record = service.clientManager.addClient(
                        callingUid,
                        callingPid,
                        bridgeApp,
                        packageName,
                        ShizukuApiConstants.SERVER_VERSION
                    )
                }
            }
        }
        if (existed) {
            // Re-verify client identity if attaching on Night wire after legacy attach
            if (!isManager) {
                if (service.configManager.isAccessPaused()) {
                    record?.allowed = false
                } else if (service.isTemporaryGrantActive(callingUid)) {
                    record?.allowed = true
                    service.configManager.recordConnection(callingUid)
                } else if (!service.configManager.verifyClientIdentity(callingUid, packageName)) {
                    record?.allowed = false
                } else if (record?.allowed == true) {
                    service.configManager.recordConnection(callingUid)
                }
            }
        }
        if (!isManager && !service.configManager.isAccessPaused() && service.isTemporaryGrantActive(callingUid)) {
            record?.allowed = true
        }
        if (isManager) {
            grantManagerSecureSettings(callingUid)
        }
        return record
    }

    fun attachApplication(application: IShizukuApplication?, args: Bundle?) {
        if (application == null || args == null) {
            return
        }

        val requestPackageName = args.getString(ShizukuApiConstants.ATTACH_APPLICATION_PACKAGE_NAME) ?: return
        val apiVersion = args.getInt(ShizukuApiConstants.ATTACH_APPLICATION_API_VERSION, -1)

        val callingPid = Binder.getCallingPid()
        val callingUid = Binder.getCallingUid()
        var clientRecord: ClientRecord?

        val packages = PackageManagerApis.getPackagesForUidNoThrow(callingUid)
        if (!packages.contains(requestPackageName)) {
            Service.LOGGER.w("Request package $requestPackageName does not belong to uid $callingUid")
            throw SecurityException("Request package $requestPackageName does not belong to uid $callingUid")
        }

        val isManager = ManagerIdentity.packageName == requestPackageName &&
            service.checkCallerManagerPermission("attachApplication", callingUid, callingPid)
        // rish launched by the same authorized shell UID as the server already has that UID's
        // privileges. Let it attach without admitting app UIDs from the headless system user.
        val isServerUid = ManagerIdentity.userId != 0 && callingUid == OsUtils.getUid()
        if (!isManager) {
            val callingUserId = UserHandleCompat.getUserId(callingUid)
            if (!isServerUid && !service.configManager.isUserAllowed(callingUserId)) {
                Service.LOGGER.w("Rejected attachApplication from disallowed user %d (%s)", callingUserId, requestPackageName)
                return
            }
            if (!service.configManager.isLegacyWireAllowed()) {
                Service.LOGGER.w("Rejected legacy attachApplication for %s (legacy wire disabled)", requestPackageName)
                return
            }
        }

        service.clientManager.registerLegacyApplication(callingUid, callingPid, application)

        clientRecord = service.clientManager.findClient(callingUid, callingPid)
        if (clientRecord == null) {
            synchronized(service) {
                clientRecord = service.clientManager.findClient(callingUid, callingPid)
                    ?: service.clientManager.addClient(callingUid, callingPid, application, requestPackageName, apiVersion)
            }
            if (clientRecord == null) {
                Service.LOGGER.w("Add client failed")
                return
            }
        }

        if (!isManager && !service.configManager.isAccessPaused() && service.isTemporaryGrantActive(callingUid)) {
            clientRecord?.allowed = true
        }

        Service.LOGGER.d("attachApplication: %s %d %d", requestPackageName, callingUid, callingPid)

        var replyServerVersion = ShizukuApiConstants.SERVER_VERSION
        if (apiVersion == -1) {
            replyServerVersion = 12
        }

        if (!isManager) {
            val allowed = !service.configManager.isAccessPaused() && (isServerUid || clientRecord?.allowed == true)
            val denied = !allowed && (service.configManager.find(callingUid)?.isDenied() == true)
            try {
                LegacyParcelCodec.sendLegacyBindApplication(
                    application.asBinder(),
                    OsUtils.getUid(),
                    replyServerVersion,
                    ShizukuApiConstants.SERVER_PATCH_VERSION,
                    OsUtils.getSELinuxContext(),
                    allowed,
                    denied
                )
            } catch (e: Throwable) {
                Service.LOGGER.w(e, "attachApplication")
            }
        } else {
            grantManagerSecureSettings(callingUid)
            val reply = Bundle()
            reply.putInt(ShizukuApiConstants.BIND_APPLICATION_SERVER_UID, OsUtils.getUid())
            reply.putInt(ShizukuApiConstants.BIND_APPLICATION_SERVER_VERSION, replyServerVersion)
            reply.putString(ShizukuApiConstants.BIND_APPLICATION_SERVER_SECONTEXT, OsUtils.getSELinuxContext())
            reply.putInt(ShizukuApiConstants.BIND_APPLICATION_SERVER_PATCH_VERSION, ShizukuApiConstants.SERVER_PATCH_VERSION)
            try {
                application.bindApplication(reply)
            } catch (e: Throwable) {
                Service.LOGGER.w(e, "attachApplication manager")
            }
        }
    }

    private fun grantManagerSecureSettings(callingUid: Int) {
        val userId = UserHandleCompat.getUserId(callingUid)
        val managerPkg = ManagerIdentity.packageName
        for (permission in managerAutoGrantPermissions()) {
            try {
                if (Android17Compat.checkPermission(permission, managerPkg, userId) == PackageManager.PERMISSION_GRANTED) {
                    continue
                }
                if (!Android17Compat.grantRuntimePermission(managerPkg, permission, userId)) {
                    Service.LOGGER.w("grant %s did not reach permission service for user %d", permission, userId)
                }
            } catch (t: Throwable) {
                Service.LOGGER.w(t, "grant %s failed for user %d", permission, userId)
            }
        }
    }

    fun requestPermissionFromNightWire(callingUid: Int, callingPid: Int, requestCode: Int) {
        if (callingUid == OsUtils.getUid() || callingPid == OsUtils.getPid()) {
            return
        }
        val clientRecord = service.clientManager.requireClient(callingUid, callingPid)
        if (service.configManager.isAccessPaused()) {
            if (!service.nightEndpoint.notifyRequestPermissionResult(callingUid, callingPid, requestCode, false, 0)) {
                clientRecord.dispatchRequestPermissionResult(requestCode, false)
            }
            return
        }
        if (clientRecord.allowed || service.isTemporaryGrantActive(callingUid)) {
            clientRecord.allowed = true
            val caps = TransactGuard.effectiveCapabilities(
                service.configManager.find(callingUid),
                false,
                service.isTemporaryGrantActive(callingUid)
            )
            if (!service.nightEndpoint.notifyRequestPermissionResult(callingUid, callingPid, requestCode, true, caps)) {
                clientRecord.dispatchRequestPermissionResult(requestCode, true)
            }
            return
        }
        val entry = service.configManager.find(callingUid)
        if (entry != null && entry.isDenied()) {
            if (!service.nightEndpoint.notifyRequestPermissionResult(callingUid, callingPid, requestCode, false, 0)) {
                clientRecord.dispatchRequestPermissionResult(requestCode, false)
            }
            return
        }
        showPermissionConfirmation(requestCode, clientRecord, callingUid, callingPid, UserHandleCompat.getUserId(callingUid))
    }

    fun showPermissionConfirmation(
        requestCode: Int,
        clientRecord: ClientRecord,
        callingUid: Int,
        callingPid: Int,
        userId: Int
    ) {
        if (service.configManager.isAccessPaused() || !service.configManager.isUserAllowed(userId)) {
            if (!service.nightEndpoint.notifyRequestPermissionResult(callingUid, callingPid, requestCode, false, 0)) {
                clientRecord.dispatchRequestPermissionResult(requestCode, false)
            }
            return
        }

        val ai = Android17Compat.getApplicationInfo(clientRecord.packageName, 0L, userId) ?: return

        val pi = Android17Compat.getPackageInfo(ManagerIdentity.packageName, 0L, userId)
        val userInfo = UsersCompat.getUserInfo(userId)
        val isWorkProfileUser = if (userInfo != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                "android.os.usertype.profile.MANAGED" == userInfo.userType
            } else {
                (userInfo.flags and UserInfo.FLAG_MANAGED_PROFILE) != 0
            }
        } else {
            false
        }

        val promptUserId = if (isWorkProfileUser) ManagerIdentity.userId else userId
        val promptUserAllowed = ManagerIdentity.userId == 0 || when {
            isWorkProfileUser -> UsersCompat.getProfileParentId(userId) == ManagerIdentity.userId
            else -> userId == ManagerIdentity.userId
        }
        if (!promptUserAllowed || (pi == null && !isWorkProfileUser)) {
            Service.LOGGER.w("No eligible manager to display the permission prompt for user %d", userId)
            if (!service.nightEndpoint.notifyRequestPermissionResult(callingUid, callingPid, requestCode, false, 0)) {
                clientRecord.dispatchRequestPermissionResult(requestCode, false)
            }
            return
        }

        // Avoid launching prompts for a background secondary user.
        if (promptUserId != 0 && !UsersCompat.isUserForeground(promptUserId)) {
            Service.LOGGER.w("Cannot display permission confirmation for background secondary user %d", userId)
            if (!service.nightEndpoint.notifyRequestPermissionResult(callingUid, callingPid, requestCode, false, 0)) {
                clientRecord.dispatchRequestPermissionResult(requestCode, false)
            }
            return
        }

        permissionCoordinator.registerOpenPrompt(callingUid, callingPid, requestCode)

        val intent = Intent(ManagerIdentity.requestPermissionAction)
            .setPackage(ManagerIdentity.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NEW_DOCUMENT)
            .putExtra("uid", callingUid)
            .putExtra("pid", callingPid)
            .putExtra("requestCode", requestCode)
            .putExtra("applicationInfo", ai)
        ActivityManagerApis.startActivityNoThrow(intent, null, promptUserId)
    }

    fun dispatchPermissionConfirmationResult(
        requestUid: Int,
        requestPid: Int,
        requestCode: Int,
        data: Bundle?
    ) {
        if (data == null) {
            return
        }

        when (permissionCoordinator.consumeOpenPrompt(requestUid, requestPid, requestCode)) {
            PermissionGrantCoordinator.PromptValidation.MISSING -> {
                Service.LOGGER.w(
                    "Rejected unsolicited permission confirmation for uid=%d pid=%d code=%d (no active prompt)",
                    requestUid, requestPid, requestCode
                )
                return
            }
            PermissionGrantCoordinator.PromptValidation.EXPIRED -> {
                Service.LOGGER.w("Prompt expired for uid=%d pid=%d code=%d", requestUid, requestPid, requestCode)
                if (!service.nightEndpoint.notifyRequestPermissionResult(requestUid, requestPid, requestCode, false, 0)) {
                    service.clientManager.findClient(requestUid, requestPid)?.dispatchRequestPermissionResult(requestCode, false)
                }
                return
            }
            PermissionGrantCoordinator.PromptValidation.VALID -> Unit
        }

        val allowed = data.getBoolean(ShizukuApiConstants.REQUEST_PERMISSION_REPLY_ALLOWED)
        val onetime = data.getBoolean(ShizukuApiConstants.REQUEST_PERMISSION_REPLY_IS_ONETIME)

        Service.LOGGER.i(
            "dispatchPermissionConfirmationResult: uid=%d, pid=%d, requestCode=%d, allowed=%s, onetime=%s",
            requestUid, requestPid, requestCode, allowed.toString(), onetime.toString()
        )

        permissionCoordinator.cancelAccessTimer(requestUid)
        val uidPackages = PackageManagerApis.getPackagesForUidNoThrow(requestUid).toMutableList()
        if (!onetime) {
            service.clientManager.clearOneTimeGrant(requestUid)
            service.configManager.update(
                requestUid, uidPackages, ConfigManager.MASK_PERMISSION,
                if (allowed) ConfigManager.FLAG_ALLOWED else ConfigManager.FLAG_DENIED
            )
            if (allowed) {
                service.configManager.recordConnection(requestUid)
            }
        } else if (allowed) {
            service.clientManager.markOneTimeGrant(requestUid)
        } else {
            service.clientManager.clearOneTimeGrant(requestUid)
        }

        val paused = service.configManager.isAccessPaused()
        val effectiveAllowed = allowed && !paused
        val entry = service.configManager.find(requestUid)
        val denied = !effectiveAllowed && (entry?.isDenied() == true)
        val caps = if (effectiveAllowed) {
            TransactGuard.effectiveCapabilities(entry, paused, onetime || service.isTemporaryGrantActive(requestUid))
        } else {
            0
        }

        val records = service.clientManager.findClients(requestUid)
        if (records.isEmpty()) {
            Service.LOGGER.w("dispatchPermissionConfirmationResult: no client for uid %d was found", requestUid)
        } else {
            for (record in records) {
                record.allowed = effectiveAllowed
                permissionCoordinator.pushPermissionState(record, denied, caps)
                if (record.pid == requestPid) {
                    val sentNight = service.nightEndpoint.notifyRequestPermissionResult(
                        requestUid, requestPid, requestCode, effectiveAllowed, caps
                    )
                    val legacyApp = service.clientManager.getLegacyApplication(requestUid, requestPid)
                    if (!sentNight || legacyApp != null) {
                        record.dispatchRequestPermissionResult(requestCode, effectiveAllowed)
                    }
                }
            }
        }

        if (!allowed) {
            service.onPermissionRevokedForUid(requestUid, uidPackages)
        }

        if (!onetime) {
            permissionCoordinator.syncRuntimePermissionsForUid(requestUid, allowed)
        }
    }

    companion object {
        private const val SDK_ANDROID_16 = 36
        private const val SDK_ANDROID_17 = 37
        internal const val PERMISSION_ACCESS_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"

        internal fun managerAutoGrantPermissions(sdkInt: Int = Build.VERSION.SDK_INT): List<String> = buildList {
            add(Manifest.permission.WRITE_SECURE_SETTINGS)
            if (sdkInt >= SDK_ANDROID_16) {
                add(Manifest.permission.NEARBY_WIFI_DEVICES)
            }
            if (sdkInt >= SDK_ANDROID_17) {
                add(PERMISSION_ACCESS_LOCAL_NETWORK)
            }
        }
    }
}
