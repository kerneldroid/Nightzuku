package rikka.shizuku.server

import android.Manifest
import android.content.Context
import android.content.IContentProvider
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.UserInfo
import android.ddm.DdmHandleAppName
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.RemoteException
import android.os.ServiceManager
import java.io.File
import kerneldroid.nightzuku.api.LegacyParcelCodec
import kerneldroid.nightzuku.api.NightProtocol
import kerneldroid.nightzuku.util.HiddenApiIntrospector
import kerneldroid.nightzuku.util.PackageSignatureVerifier
import moe.shizuku.api.BinderContainer
import moe.shizuku.server.IRemoteProcess
import moe.shizuku.server.IShizukuApplication
import moe.shizuku.server.IShizukuServiceConnection
import rikka.hidden.compat.ActivityManagerApis
import rikka.hidden.compat.DeviceIdleControllerApis
import rikka.hidden.compat.PackageManagerApis
import rikka.parcelablelist.ParcelableListSlice
import rikka.rish.RishConfig
import rikka.shizuku.ShizukuApiConstants
import rikka.shizuku.common.util.InstalledPackagesCompat
import rikka.shizuku.common.util.PlatformUsers
import rikka.shizuku.server.util.Android17Compat
import rikka.shizuku.server.util.HandlerUtil
import rikka.shizuku.server.util.IContentProviderUtils
import rikka.shizuku.server.util.OsUtils
import rikka.shizuku.server.util.ServerSmartLogCollector
import rikka.shizuku.server.util.UserHandleCompat
import rikka.shizuku.server.util.UsersCompat

class ShizukuService : Service<ShizukuUserServiceManager, ShizukuClientManager, ShizukuConfigManager>() {

    private val mainHandler: Handler = Handler(Looper.myLooper()!!)
    private val managerUid: Int
    private val managerBaseline: PackageSignatureVerifier.Baseline
    private val integrityWatchdog: ManagerIntegrityWatchdog
    private val permissionCoordinator: PermissionGrantCoordinator
    private val transactionDispatcher: ManagerTransactionDispatcher
    val nightEndpoint: NightServiceEndpoint

    init {
        HandlerUtil.setMainHandler(mainHandler)

        Service.LOGGER.i("starting server...")
        waitSystemService(Context.ACTIVITY_SERVICE)
        waitSystemService(Context.APP_OPS_SERVICE)

        val managerPi = getManagerPackageInfo()
        val foundAi = managerPi?.applicationInfo
        if (managerPi == null || foundAi == null || UserHandleCompat.getUserId(foundAi.uid) != ManagerIdentity.userId) {
            ServerSmartLogCollector.recordServerError(
                category = "MANAGER_LOOKUP_FAILED",
                summary = "shizuku_server could not resolve manager PackageInfo/ApplicationInfo on startup",
                extraDetails = ServerSmartLogCollector.getOrRunQprCompatAudit()
            )
            System.exit(ServerConstants.MANAGER_APP_NOT_FOUND)
        }
        // On headless devices provider discovery must identify the package this starter loaded.
        // A provider belonging to another APK cannot become the manager baseline.
        val matchesStarterApk = ManagerIdentity.userId == 0 || runCatching {
            val classPath = System.getenv("CLASSPATH") ?: return@runCatching false
            val managerPath = foundAi!!.sourceDir ?: return@runCatching false
            File(classPath).canonicalFile == File(managerPath).canonicalFile
        }.getOrDefault(false)
        if (!matchesStarterApk) {
            Service.LOGGER.e("The designated user's manager APK does not match the starter APK")
            System.exit(ServerConstants.MANAGER_APP_NOT_FOUND)
        }
        val snapshot = PackageSignatureVerifier.extractSnapshot(managerPi!!, ManagerIdentity.userId)
        if (snapshot == null) {
            Service.LOGGER.e("Failed to extract cryptographic signature for manager app, exiting...")
            ServerSmartLogCollector.recordServerError(
                category = "MANAGER_SIGNATURE_EXTRACTION_FAILED",
                summary = "Failed to extract cryptographic signing certificate for manager package",
                extraDetails = "packageName=${managerPi.packageName}"
            )
            System.exit(ServerConstants.MANAGER_APP_NOT_FOUND)
        }
        managerBaseline = PackageSignatureVerifier.Baseline.fromSnapshot(snapshot!!)
        val ai = foundAi!!
        managerUid = ai.uid

        integrityWatchdog = ManagerIntegrityWatchdog(
            managerBaseline = managerBaseline,
            initialManagerSourceDir = ai.sourceDir,
            initialManagerLastUpdateTime = managerPi.lastUpdateTime,
            mainHandler = mainHandler
        )
        permissionCoordinator = PermissionGrantCoordinator(
            configManager = configManager,
            clientManager = clientManager,
            userServiceManager = userServiceManager,
            nightEndpointProvider = { nightEndpoint },
            mainHandler = mainHandler,
            onPermissionRevokedForUid = { uid, packages -> onPermissionRevokedForUid(uid, packages) }
        )
        transactionDispatcher = ManagerTransactionDispatcher(this)

        clientManager.onClientDiedCallback = { uid, _, packageName ->
            permissionCoordinator.handleClientProcessDied(uid, packageName)
        }
        userServiceManager.setManagerBaseline(managerBaseline)
        userServiceManager.setAccessPaused(configManager.isAccessPaused())

        nightEndpoint = NightServiceEndpoint(this)

        permissionCoordinator.restorePersistedAccessTimers()

        // Package changes are handled by startPackageReconciler() every 3s. inotify
        // (FileObserver) on /data/app is blocked by SELinux for uid 2000 (shell), so
        // watching the APK directory only produced an AVC denial and no events.

        BinderSender.register(this, nightEndpoint)

        if (configManager.getNightDogEnabled()) {
            applyNightDogState(true)
        }

        integrityWatchdog.startPackageReconciler { reconcileManagerAndClients() }

        BinderSender.dispatchTask {
            sendBinderToManager()
            sendBinderToClient()
        }
    }

    override fun onCreateUserServiceManager(): ShizukuUserServiceManager {
        return ShizukuUserServiceManager()
    }

    override fun onCreateClientManager(): ShizukuClientManager {
        return ShizukuClientManager(configManager)
    }

    override fun onCreateConfigManager(): ShizukuConfigManager {
        return ShizukuConfigManager()
    }

    internal fun isTemporaryGrantActive(uid: Int): Boolean {
        return permissionCoordinator.isTemporaryGrantActive(uid)
    }

    override fun isOneTimeGrantedForCaller(uid: Int, pid: Int): Boolean {
        return isTemporaryGrantActive(uid) || super.isOneTimeGrantedForCaller(uid, pid)
    }

    internal fun enforceShellExecution(operation: String, callingUid: Int, callingPid: Int) {
        enforceCallingPermission(operation, callingUid, callingPid)
        TransactGuard.enforceCapability(
            configManager,
            callingUid,
            checkCallerManagerPermission(operation, callingUid, callingPid),
            NightProtocol.CAP_SHELL_EXEC,
            operation,
            isTemporaryGrantActive(callingUid)
        )
    }

    override fun newProcess(cmd: Array<String>, env: Array<String>?, dir: String?): IRemoteProcess {
        enforceShellExecution("newProcess", Binder.getCallingUid(), Binder.getCallingPid())
        val prepared = LargeCommandTransport.prepare(cmd, env, resolveManagerApkPathNoThrow())
        return try {
            super.newProcess(prepared.cmd, prepared.env, dir)
        } catch (t: Throwable) {
            prepared.cleanup()
            throw t
        }
    }

    internal fun resolveManagerApkPathNoThrow(): String? {
        return runCatching { getManagerApplicationInfo()?.sourceDir }.getOrNull()
    }

    override fun getSystemProperty(name: String, defaultValue: String?): String {
        val callingUid = Binder.getCallingUid()
        val callingPid = Binder.getCallingPid()
        enforceCallingPermission("getSystemProperty")
        TransactGuard.enforceCapability(
            configManager,
            callingUid,
            checkCallerManagerPermission("getSystemProperty", callingUid, callingPid),
            NightProtocol.CAP_SYSTEM_PROPS,
            "getSystemProperty",
            isTemporaryGrantActive(callingUid)
        )
        return super.getSystemProperty(name, defaultValue)
    }

    override fun setSystemProperty(name: String, value: String) {
        val callingUid = Binder.getCallingUid()
        val callingPid = Binder.getCallingPid()
        enforceCallingPermission("setSystemProperty")
        TransactGuard.enforceCapability(
            configManager,
            callingUid,
            checkCallerManagerPermission("setSystemProperty", callingUid, callingPid),
            NightProtocol.CAP_SYSTEM_PROPS,
            "setSystemProperty",
            isTemporaryGrantActive(callingUid)
        )
        super.setSystemProperty(name, value)
    }

    override fun enforceCallingPermission(func: String, callingUid: Int, rawCallingPid: Int) {
        // An existing client record must not override the headless user boundary.
        if (ManagerIdentity.userId != 0 && callingUid != OsUtils.getUid() &&
            !configManager.isUserAllowed(UserHandleCompat.getUserId(callingUid))
        ) {
            throw SecurityException("Permission Denial: $func for a blocked Android user")
        }
        super.enforceCallingPermission(func, callingUid, rawCallingPid)
    }

    override fun isCallerAllowedForUserService(callingUid: Int, callingPid: Int): Boolean {
        if (callingUid == OsUtils.getUid()) {
            return true
        }
        val isManager = checkCallerManagerPermission("addUserService", callingUid, callingPid)
        if (isManager) {
            return true
        }
        if (configManager.isAccessPaused() ||
            (ManagerIdentity.userId != 0 && !configManager.isUserAllowed(UserHandleCompat.getUserId(callingUid)))
        ) {
            return false
        }
        if (!super.isCallerAllowedForUserService(callingUid, callingPid)) {
            return false
        }
        val caps = TransactGuard.effectiveCapabilities(
            configManager.find(callingUid),
            accessPaused = false,
            oneTimeGranted = isTemporaryGrantActive(callingUid)
        )
        return (caps and NightProtocol.CAP_USER_SERVICE) != 0
    }

    override fun addUserService(conn: IShizukuServiceConnection?, options: Bundle): Int {
        val callingUid = Binder.getCallingUid()
        val callingPid = Binder.getCallingPid()
        enforceCallingPermission("addUserService")
        TransactGuard.enforceCapability(
            configManager,
            callingUid,
            checkCallerManagerPermission("addUserService", callingUid, callingPid),
            NightProtocol.CAP_USER_SERVICE,
            "addUserService",
            isTemporaryGrantActive(callingUid)
        )
        return super.addUserService(conn, options)
    }

    override fun removeUserService(conn: IShizukuServiceConnection?, options: Bundle): Int {
        val callingUid = Binder.getCallingUid()
        val callingPid = Binder.getCallingPid()
        enforceCallingPermission("removeUserService")
        TransactGuard.enforceCapability(
            configManager,
            callingUid,
            checkCallerManagerPermission("removeUserService", callingUid, callingPid),
            NightProtocol.CAP_USER_SERVICE,
            "removeUserService",
            isTemporaryGrantActive(callingUid)
        )
        return super.removeUserService(conn, options)
    }

    override fun checkSelfPermission(): Boolean {
        val callingUid = Binder.getCallingUid()
        val callingPid = Binder.getCallingPid()
        if (callingUid == OsUtils.getUid() || callingPid == OsUtils.getPid()) {
            return true
        }
        if (checkCallerManagerPermission("checkSelfPermission", callingUid, callingPid)) {
            return true
        }
        if (configManager.isAccessPaused()) {
            return false
        }
        if (!configManager.isUserAllowed(UserHandleCompat.getUserId(callingUid))) {
            return false
        }
        if (isTemporaryGrantActive(callingUid)) {
            return true
        }
        val clientRecord = clientManager.findClient(callingUid, callingPid)
        if (clientRecord != null) {
            return clientRecord.allowed
        }
        if (checkCallingPermission() == PackageManager.PERMISSION_GRANTED &&
            configManager.find(callingUid)?.isAllowed() == true
        ) {
            val packages = PackageManagerApis.getPackagesForUidNoThrow(callingUid)
            if (packages.any { configManager.verifyClientIdentity(callingUid, it) }) {
                configManager.recordConnection(callingUid)
                return true
            }
        }
        return false
    }

    internal fun verifyManagerSignature(allowGraceRetry: Boolean = false): Boolean {
        return integrityWatchdog.verifyManagerSignature(allowGraceRetry)
    }

    internal fun reconcileManagerAndClients() {
        verifyManagerSignature(allowGraceRetry = true)
        userServiceManager.reconcileUserServicePackages()
        permissionCoordinator.reconcileRuntimePermissionRevocations()
        permissionCoordinator.reconcileExpiredAccessTimers()
    }

    internal fun onClientProcessDied(uid: Int, pid: Int) {
        clientManager.notifyProcessDied(uid, pid)
    }

    override fun checkCallerManagerPermission(func: String, callingUid: Int, callingPid: Int): Boolean {
        if (callingUid != managerUid) {
            return false
        }
        return verifyManagerSignature()
    }

    private fun checkCallingPermission(
        callingUid: Int = Binder.getCallingUid(),
        callingPid: Int = Binder.getCallingPid()
    ): Int {
        return try {
            ActivityManagerApis.checkPermission(
                ServerConstants.PERMISSION,
                callingPid,
                callingUid
            )
        } catch (tr: Throwable) {
            Service.LOGGER.w(tr, "checkCallingPermission")
            PackageManager.PERMISSION_DENIED
        }
    }

    override fun checkCallerPermission(
        func: String,
        callingUid: Int,
        callingPid: Int,
        clientRecord: ClientRecord?
    ): Boolean {
        if (checkCallerManagerPermission(func, callingUid, callingPid)) {
            return true
        }
        if (configManager.isAccessPaused()) {
            return false
        }
        if (!configManager.isUserAllowed(UserHandleCompat.getUserId(callingUid))) {
            return false
        }
        if (isTemporaryGrantActive(callingUid)) {
            configManager.recordConnection(callingUid)
            return true
        }
        if (clientRecord == null &&
            checkCallingPermission(callingUid, callingPid) == PackageManager.PERMISSION_GRANTED &&
            configManager.find(callingUid)?.isAllowed() == true
        ) {
            val packages = PackageManagerApis.getPackagesForUidNoThrow(callingUid)
            if (packages.any { configManager.verifyClientIdentity(callingUid, it) }) {
                configManager.recordConnection(callingUid)
                return true
            }
            return false
        }
        if (clientRecord != null && clientRecord.allowed) {
            configManager.recordConnection(callingUid)
            return true
        }
        return false
    }

    internal fun setAccessPaused(paused: Boolean) {
        permissionCoordinator.setAccessPaused(paused)
    }

    override fun exit() {
        enforceManagerPermission("exit")
        Service.LOGGER.i("exit")
        integrityWatchdog.shutdown()
        nightEndpoint.shutdown()
        System.exit(0)
    }

    override fun attachUserService(binder: IBinder, options: Bundle) {
        enforceManagerPermission("attachUserService")
        super.attachUserService(binder, options)
    }

    internal fun attachNightClient(
        callingUid: Int,
        callingPid: Int,
        bridgeApp: IShizukuApplication,
        packageName: String,
        protocolVersion: Int
    ): ClientRecord? {
        val isManager = ManagerIdentity.packageName == packageName &&
            checkCallerManagerPermission("attachNightClient", callingUid, callingPid)
        if (!isManager && !configManager.isUserAllowed(UserHandleCompat.getUserId(callingUid))) {
            Service.LOGGER.w("Rejected attachNightClient from disallowed user %d (%s)", UserHandleCompat.getUserId(callingUid), packageName)
            return null
        }

        var record = clientManager.findClient(callingUid, callingPid)
        var existed = record != null
        if (record == null) {
            synchronized(this) {
                record = clientManager.findClient(callingUid, callingPid)
                if (record != null) {
                    existed = true
                } else {
                    record = clientManager.addClient(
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
                if (configManager.isAccessPaused()) {
                    record?.allowed = false
                } else if (isTemporaryGrantActive(callingUid)) {
                    record?.allowed = true
                    configManager.recordConnection(callingUid)
                } else if (!configManager.verifyClientIdentity(callingUid, packageName)) {
                    record?.allowed = false
                } else if (record?.allowed == true) {
                    configManager.recordConnection(callingUid)
                }
            }
        }
        if (!isManager && !configManager.isAccessPaused() && isTemporaryGrantActive(callingUid)) {
            record?.allowed = true
        }
        if (isManager) {
            grantManagerSecureSettings(callingUid)
        }
        return record
    }

    override fun attachApplication(application: IShizukuApplication?, args: Bundle?) {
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
            checkCallerManagerPermission("attachApplication", callingUid, callingPid)
        // rish launched by the same authorized shell UID as the server already has that UID's
        // privileges. Let it attach without admitting app UIDs from the headless system user.
        val isServerUid = ManagerIdentity.userId != 0 && callingUid == OsUtils.getUid()
        if (!isManager) {
            val callingUserId = UserHandleCompat.getUserId(callingUid)
            if (!isServerUid && !configManager.isUserAllowed(callingUserId)) {
                Service.LOGGER.w("Rejected attachApplication from disallowed user %d (%s)", callingUserId, requestPackageName)
                return
            }
            if (!configManager.isLegacyWireAllowed()) {
                Service.LOGGER.w("Rejected legacy attachApplication for %s (legacy wire disabled)", requestPackageName)
                return
            }
        }

        clientManager.registerLegacyApplication(callingUid, callingPid, application)

        clientRecord = clientManager.findClient(callingUid, callingPid)
        if (clientRecord == null) {
            synchronized(this) {
                clientRecord = clientManager.findClient(callingUid, callingPid)
                    ?: clientManager.addClient(callingUid, callingPid, application, requestPackageName, apiVersion)
            }
            if (clientRecord == null) {
                Service.LOGGER.w("Add client failed")
                return
            }
        }

        if (!isManager && !configManager.isAccessPaused() && isTemporaryGrantActive(callingUid)) {
            clientRecord?.allowed = true
        }

        Service.LOGGER.d("attachApplication: %s %d %d", requestPackageName, callingUid, callingPid)

        var replyServerVersion = ShizukuApiConstants.SERVER_VERSION
        if (apiVersion == -1) {
            replyServerVersion = 12
        }

        if (!isManager) {
            val allowed = !configManager.isAccessPaused() && (isServerUid || clientRecord?.allowed == true)
            val denied = !allowed && (configManager.find(callingUid)?.isDenied() == true)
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
        try {
            Android17Compat.grantRuntimePermission(
                ManagerIdentity.packageName,
                Manifest.permission.WRITE_SECURE_SETTINGS,
                UserHandleCompat.getUserId(callingUid)
            )
        } catch (e: RemoteException) {
            Service.LOGGER.w(e, "grant WRITE_SECURE_SETTINGS")
        }
    }

    internal fun requestPermissionFromNightWire(callingUid: Int, callingPid: Int, requestCode: Int) {
        if (callingUid == OsUtils.getUid() || callingPid == OsUtils.getPid()) {
            return
        }
        val clientRecord = clientManager.requireClient(callingUid, callingPid)
        if (configManager.isAccessPaused()) {
            if (!nightEndpoint.notifyRequestPermissionResult(callingUid, callingPid, requestCode, false, 0)) {
                clientRecord.dispatchRequestPermissionResult(requestCode, false)
            }
            return
        }
        if (clientRecord.allowed || isTemporaryGrantActive(callingUid)) {
            clientRecord.allowed = true
            val caps = TransactGuard.effectiveCapabilities(
                configManager.find(callingUid),
                false,
                isTemporaryGrantActive(callingUid)
            )
            if (!nightEndpoint.notifyRequestPermissionResult(callingUid, callingPid, requestCode, true, caps)) {
                clientRecord.dispatchRequestPermissionResult(requestCode, true)
            }
            return
        }
        val entry = configManager.find(callingUid)
        if (entry != null && entry.isDenied()) {
            if (!nightEndpoint.notifyRequestPermissionResult(callingUid, callingPid, requestCode, false, 0)) {
                clientRecord.dispatchRequestPermissionResult(requestCode, false)
            }
            return
        }
        showPermissionConfirmation(requestCode, clientRecord, callingUid, callingPid, UserHandleCompat.getUserId(callingUid))
    }

    override fun showPermissionConfirmation(
        requestCode: Int,
        clientRecord: ClientRecord,
        callingUid: Int,
        callingPid: Int,
        userId: Int
    ) {
        if (configManager.isAccessPaused() || !configManager.isUserAllowed(userId)) {
            if (!nightEndpoint.notifyRequestPermissionResult(callingUid, callingPid, requestCode, false, 0)) {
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
            if (!nightEndpoint.notifyRequestPermissionResult(callingUid, callingPid, requestCode, false, 0)) {
                clientRecord.dispatchRequestPermissionResult(requestCode, false)
            }
            return
        }

        // Avoid launching prompts for a background secondary user.
        if (promptUserId != 0 && !UsersCompat.isUserForeground(promptUserId)) {
            Service.LOGGER.w("Cannot display permission confirmation for background secondary user %d", userId)
            if (!nightEndpoint.notifyRequestPermissionResult(callingUid, callingPid, requestCode, false, 0)) {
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

    override fun dispatchPermissionConfirmationResult(requestUid: Int, requestPid: Int, requestCode: Int, data: Bundle?) {
        enforceManagerPermission("dispatchPermissionConfirmationResult")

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
                if (!nightEndpoint.notifyRequestPermissionResult(requestUid, requestPid, requestCode, false, 0)) {
                    clientManager.findClient(requestUid, requestPid)?.dispatchRequestPermissionResult(requestCode, false)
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
            clientManager.clearOneTimeGrant(requestUid)
            configManager.update(
                requestUid, uidPackages, ConfigManager.MASK_PERMISSION,
                if (allowed) ConfigManager.FLAG_ALLOWED else ConfigManager.FLAG_DENIED
            )
            if (allowed) {
                configManager.recordConnection(requestUid)
            }
        } else if (allowed) {
            clientManager.markOneTimeGrant(requestUid)
        } else {
            clientManager.clearOneTimeGrant(requestUid)
        }

        val paused = configManager.isAccessPaused()
        val effectiveAllowed = allowed && !paused
        val entry = configManager.find(requestUid)
        val denied = !effectiveAllowed && (entry?.isDenied() == true)
        val caps = if (effectiveAllowed) {
            TransactGuard.effectiveCapabilities(entry, paused, onetime || isTemporaryGrantActive(requestUid))
        } else {
            0
        }

        val records = clientManager.findClients(requestUid)
        if (records.isEmpty()) {
            Service.LOGGER.w("dispatchPermissionConfirmationResult: no client for uid %d was found", requestUid)
        } else {
            for (record in records) {
                record.allowed = effectiveAllowed
                permissionCoordinator.pushPermissionState(record, denied, caps)
                if (record.pid == requestPid) {
                    val sentNight = nightEndpoint.notifyRequestPermissionResult(
                        requestUid, requestPid, requestCode, effectiveAllowed, caps
                    )
                    val legacyApp = clientManager.getLegacyApplication(requestUid, requestPid)
                    if (!sentNight || legacyApp != null) {
                        record.dispatchRequestPermissionResult(requestCode, effectiveAllowed)
                    }
                }
            }
        }

        if (!allowed) {
            onPermissionRevokedForUid(requestUid, uidPackages)
        }

        if (!onetime) {
            permissionCoordinator.syncRuntimePermissionsForUid(requestUid, allowed)
        }
    }

    internal fun notifyCapabilitiesUpdated(uid: Int) {
        permissionCoordinator.notifyCapabilitiesUpdated(uid)
    }

    private fun getFlagsForUidInternal(uid: Int, mask: Int, allowRuntimePermission: Boolean): Int {
        val entry = configManager.find(uid)
        if ((mask and ConfigManager.MASK_PERMISSION) != 0 && isTemporaryGrantActive(uid)) {
            val nonPermFlags = (entry?.flags ?: 0) and ConfigManager.MASK_PERMISSION.inv()
            return (nonPermFlags or ConfigManager.FLAG_ALLOWED) and mask
        }
        if (entry != null) {
            val effectiveFlags = if (entry.isExpired()) {
                entry.flags and ConfigManager.MASK_PERMISSION.inv()
            } else {
                entry.flags
            }
            return effectiveFlags and mask
        }

        if (allowRuntimePermission && (mask and ConfigManager.MASK_PERMISSION) != 0) {
            val userId = UserHandleCompat.getUserId(uid)
            for (packageName in PackageManagerApis.getPackagesForUidNoThrow(uid)) {
                val pi = Android17Compat.getPackageInfo(
                    packageName, PackageManager.GET_PERMISSIONS.toLong(), userId
                ) ?: continue
                val requestedPermissions = pi.requestedPermissions ?: continue
                if (!requestedPermissions.contains(ServerConstants.PERMISSION)) {
                    continue
                }

                try {
                    if (Android17Compat.checkPermission(
                            ServerConstants.PERMISSION, packageName, userId
                        ) == PackageManager.PERMISSION_GRANTED
                    ) {
                        return ConfigManager.FLAG_ALLOWED
                    }
                } catch (e: Throwable) {
                    Service.LOGGER.w("getFlagsForUid")
                }
            }
        }
        return 0
    }

    override fun getFlagsForUid(uid: Int, mask: Int): Int {
        enforceManagerPermission("getFlagsForUid")
        return getFlagsForUidInternal(uid, mask, true)
    }

    override fun updateFlagsForUid(uid: Int, mask: Int, value: Int) {
        enforceManagerPermission("updateFlagsForUid")

        val uidPackages = PackageManagerApis.getPackagesForUidNoThrow(uid).toMutableList()
        configManager.update(uid, uidPackages, mask, value)

        if ((mask and ConfigManager.MASK_PERMISSION) != 0) {
            val allowed = (value and ConfigManager.FLAG_ALLOWED) != 0
            val denied = (value and ConfigManager.FLAG_DENIED) != 0
            clientManager.clearOneTimeGrant(uid)
            permissionCoordinator.cancelAccessTimer(uid)
            val paused = configManager.isAccessPaused()
            val effectiveAllowed = allowed && !paused
            val caps = TransactGuard.effectiveCapabilities(configManager.find(uid), paused)

            val records = clientManager.findClients(uid)
            for (record in records) {
                record.allowed = effectiveAllowed
                permissionCoordinator.pushPermissionState(record, denied, caps)
                if (!allowed) {
                    ActivityManagerApis.forceStopPackageNoThrow(record.packageName, UserHandleCompat.getUserId(record.uid))
                }
            }

            if (!allowed) {
                onPermissionRevokedForUid(uid, uidPackages)
            }

            permissionCoordinator.syncRuntimePermissionsForUid(uid, allowed)
        } else if ((mask and NightProtocol.MASK_CAPABILITIES) != 0) {
            notifyCapabilitiesUpdated(uid)
        }
    }

    internal fun getAccessTimerRemainingMs(uid: Int): Long {
        return permissionCoordinator.getAccessTimerRemainingMs(uid)
    }

    internal fun setAccessTimerForUid(uid: Int, durationMs: Long) {
        permissionCoordinator.setAccessTimerForUid(uid, durationMs)
    }

    internal fun setOneTimeGrantForUid(uid: Int, enabled: Boolean) {
        permissionCoordinator.setOneTimeGrantForUid(uid, enabled)
    }

    internal fun onPermissionRevokedForUid(uid: Int, fallbackPackages: List<String> = emptyList()) {
        val removedByUid = userServiceManager.removeUserServicesForUid(uid)
        if (!removedByUid) {
            for (pkg in fallbackPackages) {
                userServiceManager.removeUserServicesForPackage(pkg)
            }
        }
    }

    internal fun getApplications(userId: Int): ParcelableListSlice<PackageInfo> {
        val list = ArrayList<PackageInfo>()
        val users = ArrayList<Int>()
        if (userId == -1) {
            users.addAll(configManager.getAllowedUserIds())
        } else if (configManager.isUserAllowed(userId)) {
            users.add(userId)
        }

        for (user in users) {
            for (pi in InstalledPackagesCompat.getInstalledPackagesNoThrow(
                (PackageManager.GET_META_DATA or PackageManager.GET_PERMISSIONS).toLong(), user
            )) {
                if (ManagerIdentity.packageName == pi.packageName) continue
                val applicationInfo = pi.applicationInfo ?: continue

                val uid = applicationInfo.uid
                var flags = 0
                val entry = configManager.find(uid)
                if (entry != null) {
                    val entryPackages = entry.packages
                    if (entryPackages != null && !entryPackages.contains(pi.packageName)) {
                        continue
                    }
                    flags = entry.flags and ConfigManager.MASK_PERMISSION
                }

                if (flags != 0 || isTemporaryGrantActive(uid)) {
                    list.add(pi)
                } else if (ClientRouting.route(pi) != null) {
                    val metaData = applicationInfo.metaData
                    val wire = ClientRouting.route(pi)
                    if (wire == ClientRouting.Wire.NIGHTZUKU ||
                        (metaData != null && metaData.getBoolean("moe.shizuku.client.V3_SUPPORT", false))
                    ) {
                        list.add(pi)
                    }
                }
            }
        }
        return ParcelableListSlice(list)
    }

    public override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == ShizukuApiConstants.BINDER_TRANSACTION_transact) {
            data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
            val callingUid = Binder.getCallingUid()
            val callingPid = Binder.getCallingPid()
            enforceCallingPermission("transactRemote")
            TransactGuard.enforceCapability(
                configManager,
                callingUid,
                checkCallerManagerPermission("transactRemote", callingUid, callingPid),
                NightProtocol.CAP_BINDER_PROXY,
                "transactRemote",
                isTemporaryGrantActive(callingUid)
            )
            val startPos = data.dataPosition()
            val targetBinder = data.readStrongBinder()
            TransactGuard.verifyTargetBinder(targetBinder, this, nightEndpoint)
            data.setDataPosition(startPos)
            transactRemote(data, reply, flags)
            return true
        }
        if (transactionDispatcher.dispatch(code, data, reply)) {
            return true
        }
        return super.onTransact(code, data, reply, flags)
    }

    internal fun isUserAllowedForBinder(userId: Int): Boolean {
        return configManager.isUserAllowed(userId)
    }

    internal fun isLegacyWireAllowed(): Boolean {
        return configManager.isLegacyWireAllowed()
    }

    internal fun shouldDeliverBinderForPackage(
        pi: PackageInfo,
        wire: ClientRouting.Wire,
        userId: Int
    ): Boolean {
        if (!configManager.isUserAllowed(userId)) {
            return false
        }
        val uid = pi.applicationInfo?.uid ?: return false
        val isAuthorized = configManager.find(uid)?.isAllowed() == true || isTemporaryGrantActive(uid)
        return configManager.shouldDeliverBinder(wire, isAuthorized)
    }

    internal fun enforceUserPolicyOnActiveClients() {
        permissionCoordinator.enforceUserPolicyOnActiveClients()
    }

    fun sendBinderToClient() {
        for (userId in configManager.getAllowedUserIds()) {
            sendBinderToClient(this, nightEndpoint, userId)
        }
    }

    private fun sendBinderToClient(legacyBinder: Binder, nightBinder: Binder, userId: Int) {
        try {
            for (pi in InstalledPackagesCompat.getInstalledPackagesNoThrow(
                PackageManager.GET_PERMISSIONS.toLong(), userId
            )) {
                val wire = ClientRouting.route(pi) ?: continue
                if (!shouldDeliverBinderForPackage(pi, wire, userId)) continue
                sendBinderToClientPackage(
                    pi,
                    wire,
                    legacyBinder,
                    nightBinder,
                    userId,
                    allowLegacyWire = configManager.isLegacyWireAllowed()
                )
            }
        } catch (tr: Throwable) {
            Service.LOGGER.e("exception when call getInstalledPackages", tr)
        }
    }

    internal fun applyNightDogState(enabled: Boolean) {
        integrityWatchdog.applyNightDogState(
            enabled = enabled,
            onActivityServiceRecovered = {
                BinderSender.register(this@ShizukuService, nightEndpoint)
            },
            onReconcileAndDispatch = {
                reconcileManagerAndClients()
                BinderSender.dispatchTask {
                    sendBinderToManager()
                    sendBinderToClient()
                }
            }
        )
    }

    fun sendBinderToManager() {
        if (!verifyManagerSignature()) return
        val owner = ManagerIdentity.userId
        val recipients = if (owner == 0) configManager.getAllowedUserIds() else listOf(owner)
        for (userId in recipients) {
            if (userId != owner && Android17Compat.getPackageInfo(ManagerIdentity.packageName, 0L, userId) == null) {
                continue
            }
            sendBinderToManager(this, nightEndpoint, userId)
        }
    }

    override fun dispatchPackageChanged(intent: Intent) {
    }

    override fun isHidden(uid: Int): Boolean {
        return false
    }

    companion object {

        @JvmStatic
        fun main(args: Array<String>) {
            DdmHandleAppName.setAppName("shizuku_server", 0)
            HiddenApiIntrospector.exemptHiddenApis()
            RishConfig.setLibraryPath(System.getProperty("shizuku.library.path"))

            waitSystemService(Context.USER_SERVICE)
            waitSystemService("package")
            val managerUserId = PlatformUsers.resolveManagerUserId() ?: run {
                Service.LOGGER.e("Unable to resolve Android's designated manager user")
                System.exit(ServerConstants.MANAGER_APP_NOT_FOUND)
                return
            }
            ManagerIdentity.resolve(managerUserId)
            ServerSmartLogCollector.init()
            Looper.prepareMainLooper()
            ShizukuService()
            Looper.loop()
        }

        private fun waitSystemService(name: String) {
            while (ServiceManager.getService(name) == null) {
                try {
                    Service.LOGGER.i("service " + name + " is not started, wait 1s.")
                    Thread.sleep(1000)
                } catch (e: InterruptedException) {
                    Service.LOGGER.w(e.message ?: "interrupted", e)
                }
            }
        }

        @JvmStatic
        fun getManagerPackageInfo(): PackageInfo? {
            return Android17Compat.getPackageInfo(
                ManagerIdentity.packageName,
                PackageSignatureVerifier.signatureLookupFlags(),
                ManagerIdentity.userId
            )
        }

        @JvmStatic
        fun getManagerApplicationInfo(): ApplicationInfo? {
            return Android17Compat.getApplicationInfo(ManagerIdentity.packageName, 0L, ManagerIdentity.userId)
        }

        @JvmStatic
        internal fun sendBinderToClientPackage(
            pi: PackageInfo,
            primaryWire: ClientRouting.Wire,
            legacyBinder: Binder,
            nightBinder: Binder,
            userId: Int,
            allowLegacyWire: Boolean = true
        ) {
            if (primaryWire == ClientRouting.Wire.NIGHTZUKU) {
                sendBinderToUserApp(ClientRouting.Wire.NIGHTZUKU, nightBinder, pi.packageName, userId, true)
                if (allowLegacyWire && ClientRouting.supportsLegacyWire(pi)) {
                    sendBinderToUserApp(ClientRouting.Wire.SHIZUKU, legacyBinder, pi.packageName, userId, false)
                }
            } else if (allowLegacyWire) {
                sendBinderToUserApp(ClientRouting.Wire.SHIZUKU, legacyBinder, pi.packageName, userId, true)
            }
        }

        @JvmStatic
        fun sendBinderToManager(legacyBinder: Binder, nightBinder: Binder, userId: Int) {
            sendBinderToUserApp(ClientRouting.Wire.NIGHTZUKU, nightBinder, ManagerIdentity.packageName, userId, true)
            sendBinderToUserApp(ClientRouting.Wire.SHIZUKU, legacyBinder, ManagerIdentity.packageName, userId, false)
        }

        @JvmStatic
        fun sendBinderToManager(binder: Binder, userId: Int) {
            sendBinderToUserApp(ClientRouting.Wire.SHIZUKU, binder, ManagerIdentity.packageName, userId, true)
        }

        @JvmStatic
        fun sendBinderToUserApp(binder: Binder, packageName: String, userId: Int) {
            sendBinderToUserApp(ClientRouting.Wire.SHIZUKU, binder, packageName, userId, true)
        }

        @JvmStatic
        fun sendBinderToUserApp(
            wire: ClientRouting.Wire,
            binder: Binder,
            packageName: String,
            userId: Int,
            retry: Boolean
        ) {
            try {
                DeviceIdleControllerApis.addPowerSaveTempWhitelistApp(packageName, 30 * 1000L, userId, 316, "shell")
                Service.LOGGER.v("Add %d:%s to power save temp whitelist for 30s", userId, packageName)
            } catch (tr: Throwable) {
                Service.LOGGER.e(tr, "Failed to add %d:%s to power save temp whitelist", userId, packageName)
            }

            // Manager provider authorities are fixed so native clients keep working with
            // stealth package ids; client providers stay in their own package.
            val name = if (packageName == ManagerIdentity.packageName) {
                ManagerIdentity.AUTHORITY_BASE + ClientRouting.providerSuffix(wire)
            } else {
                packageName + ClientRouting.providerSuffix(wire)
            }
            var provider: IContentProvider? = null
            val token: IBinder? = null

            try {
                val p = ActivityManagerApis.getContentProviderExternal(name, userId, token, name)
                provider = p
                if (p == null) {
                    Service.LOGGER.v("provider is null %s %d", name, userId)
                    return
                }
                if (!p.asBinder().pingBinder()) {
                    Service.LOGGER.e("provider is dead %s %d", name, userId)

                    if (retry) {
                        try {
                            ActivityManagerApis.removeContentProviderExternal(name, token)
                        } catch (tr: Throwable) {
                            Service.LOGGER.w(tr, "removeContentProviderExternal")
                        }
                        provider = null
                        ActivityManagerApis.forceStopPackageNoThrow(packageName, userId)
                        Service.LOGGER.e("kill %s in user %d and try again", packageName, userId)
                        Thread.sleep(1000)
                        sendBinderToUserApp(wire, binder, packageName, userId, false)
                    }
                    return
                }

                if (!retry) {
                    Service.LOGGER.e("retry works")
                }

                val extra: Bundle
                val method: String
                if (wire == ClientRouting.Wire.NIGHTZUKU) {
                    extra = Bundle().apply {
                        putBinder(NightProtocol.EXTRA_BINDER, binder)
                    }
                    method = NightProtocol.METHOD_SEND_BINDER
                } else {
                    extra = Bundle().apply {
                        putParcelable(LegacyParcelCodec.LEGACY_BINDER_EXTRA_KEY, BinderContainer(binder))
                    }
                    method = "sendBinder"
                }

                val reply = IContentProviderUtils.callCompat(p, null, name, method, null, extra)
                if (reply != null) {
                    Service.LOGGER.i("send binder (%s) to user app %s in user %d", wire.name, packageName, userId)
                } else {
                    Service.LOGGER.w("failed to send binder (%s) to user app %s in user %d", wire.name, packageName, userId)
                }
            } catch (tr: Throwable) {
                Service.LOGGER.e(tr, "failed send binder (%s) to user app %s in user %d", wire.name, packageName, userId)
                if (packageName == ManagerIdentity.packageName) {
                    ServerSmartLogCollector.recordServerError(
                        category = "SEND_BINDER_MANAGER_FAILED",
                        summary = "Failed to send ${wire.name} binder to manager app in user $userId",
                        throwable = tr
                    )
                }
            } finally {
                if (provider != null) {
                    try {
                        ActivityManagerApis.removeContentProviderExternal(name, token)
                    } catch (tr: Throwable) {
                        Service.LOGGER.w(tr, "removeContentProviderExternal")
                    }
                }
            }
        }
    }
}
