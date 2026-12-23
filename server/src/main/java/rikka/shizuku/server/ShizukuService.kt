package rikka.shizuku.server

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.ddm.DdmHandleAppName
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.ServiceManager
import kerneldroid.nightzuku.api.NightProtocol
import kerneldroid.nightzuku.util.HiddenApiIntrospector
import kerneldroid.nightzuku.util.PackageSignatureVerifier
import moe.shizuku.server.IRemoteProcess
import moe.shizuku.server.IShizukuApplication
import moe.shizuku.server.IShizukuServiceConnection
import rikka.hidden.compat.ActivityManagerApis
import rikka.hidden.compat.PackageManagerApis
import rikka.parcelablelist.ParcelableListSlice
import rikka.rish.RishConfig
import rikka.shizuku.ShizukuApiConstants
import rikka.shizuku.common.util.PlatformUsers
import rikka.shizuku.server.util.Android17Compat
import rikka.shizuku.server.util.HandlerUtil
import rikka.shizuku.server.util.OsUtils
import rikka.shizuku.server.util.ServerSmartLogCollector
import rikka.shizuku.server.util.UserHandleCompat

class ShizukuService : Service<ShizukuUserServiceManager, ShizukuClientManager, ShizukuConfigManager>() {

    private val mainHandler: Handler = Handler(Looper.myLooper()!!)
    private val managerUid: Int
    private val managerBaseline: PackageSignatureVerifier.Baseline
    private val integrityWatchdog: ManagerIntegrityWatchdog
    private val permissionCoordinator: PermissionGrantCoordinator
    private val sessionCoordinator: ClientSessionCoordinator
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
        // Provider discovery must identify the exact APK this starter loaded for all users,
        // including user 0. A rogue package declaring the discovery authority cannot become
        // the manager baseline.
        if (!ManagerIdentity.matchesStarterApk(System.getenv("CLASSPATH"), foundAi!!.sourceDir)) {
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
        sessionCoordinator = ClientSessionCoordinator(this, permissionCoordinator)
        transactionDispatcher = ManagerTransactionDispatcher(this)

        clientManager.onClientDiedCallback = { uid, _, packageName ->
            permissionCoordinator.handleClientProcessDied(uid, packageName)
        }
        userServiceManager.setManagerBaseline(managerBaseline)
        userServiceManager.setAccessPaused(configManager.isAccessPaused())

        nightEndpoint = NightServiceEndpoint(this)

        permissionCoordinator.restorePersistedAccessTimers()

        // Package changes are reconciled on background daemon threads instead of FileObserver
        // because SELinux blocks inotify on /data/app for uid 2000 (shell).

        BinderSender.register(this, nightEndpoint)

        if (configManager.getNightDogEnabled()) {
            applyNightDogState(true)
        }

        integrityWatchdog.startPackageReconciler { reconcileManagerAndClients() }
        integrityWatchdog.startUserServiceReconciler { userServiceManager.reconcileUserServicePackages() }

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
        return super.addUserService(conn, options).also {
            integrityWatchdog.resetUserServiceBackoff()
        }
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

    internal fun verifyManagerSignature(
        allowGraceRetry: Boolean = false,
        forceFresh: Boolean = false
    ): Boolean {
        return integrityWatchdog.verifyManagerSignature(allowGraceRetry, forceFresh)
    }

    internal fun reconcileManagerAndClients() {
        verifyManagerSignature(allowGraceRetry = true, forceFresh = true)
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

    internal fun exitForOfflineSession(reason: Int) {
        integrityWatchdog.shutdown()
        userServiceManager.setAccessPaused(true)
        nightEndpoint.shutdown()
        System.exit(reason)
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
        return sessionCoordinator.attachNightClient(callingUid, callingPid, bridgeApp, packageName, protocolVersion)
    }

    override fun attachApplication(application: IShizukuApplication?, args: Bundle?) {
        sessionCoordinator.attachApplication(application, args)
    }

    internal fun requestPermissionFromNightWire(callingUid: Int, callingPid: Int, requestCode: Int) {
        sessionCoordinator.requestPermissionFromNightWire(callingUid, callingPid, requestCode)
    }

    override fun showPermissionConfirmation(
        requestCode: Int,
        clientRecord: ClientRecord,
        callingUid: Int,
        callingPid: Int,
        userId: Int
    ) {
        sessionCoordinator.showPermissionConfirmation(requestCode, clientRecord, callingUid, callingPid, userId)
    }

    override fun dispatchPermissionConfirmationResult(requestUid: Int, requestPid: Int, requestCode: Int, data: Bundle?) {
        enforceManagerPermission("dispatchPermissionConfirmationResult")
        sessionCoordinator.dispatchPermissionConfirmationResult(requestUid, requestPid, requestCode, data)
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

        if (allowRuntimePermission &&
            (mask and ConfigManager.MASK_PERMISSION) != 0 &&
            Android17Compat.isPermissionOwnedAsDangerous(ServerConstants.PERMISSION, ManagerIdentity.packageName)
        ) {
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
            if (effectiveAllowed) {
                BinderSender.dispatchToUid(uid)
            }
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
        return BinderDelivery.getApplications(this, userId)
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
            BinderDelivery.sendBinderToClientForUser(this, this, nightEndpoint, userId)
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
            OfflineSession.initialize()
            DdmHandleAppName.setAppName("shizuku_server", 0)
            HiddenApiIntrospector.exemptHiddenApis()
            RishConfig.setLibraryPath(
                System.getProperty("shizuku.library.path") ?: System.getenv("SHIZUKU_LIBRARY_PATH")
            )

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
            BinderDelivery.sendBinderToClientPackage(
                pi, primaryWire, legacyBinder, nightBinder, userId, allowLegacyWire
            )
        }

        @JvmStatic
        fun sendBinderToManager(legacyBinder: Binder, nightBinder: Binder, userId: Int) {
            BinderDelivery.sendBinderToManager(legacyBinder, nightBinder, userId)
        }

        @JvmStatic
        fun sendBinderToManager(binder: Binder, userId: Int) {
            BinderDelivery.sendBinderToManager(binder, userId)
        }

        @JvmStatic
        fun sendBinderToUserApp(binder: Binder, packageName: String, userId: Int) {
            BinderDelivery.sendBinderToUserApp(ClientRouting.Wire.SHIZUKU, binder, packageName, userId, true)
        }

        @JvmStatic
        fun sendBinderToUserApp(
            wire: ClientRouting.Wire,
            binder: Binder,
            packageName: String,
            userId: Int,
            retry: Boolean
        ) {
            BinderDelivery.sendBinderToUserApp(wire, binder, packageName, userId, retry)
        }
    }
}
