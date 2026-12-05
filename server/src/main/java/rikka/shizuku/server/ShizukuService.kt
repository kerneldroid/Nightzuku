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
import android.os.Parcelable
import android.os.RemoteException
import android.os.ServiceManager
import android.os.SystemClock
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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
import rikka.shizuku.nightdog.NightDog
import rikka.shizuku.server.util.Android17Compat
import rikka.shizuku.server.util.ServerSmartLogCollector
import rikka.shizuku.server.util.HandlerUtil
import rikka.shizuku.server.util.IContentProviderUtils
import rikka.shizuku.server.util.OsUtils
import rikka.shizuku.server.util.UserHandleCompat
import rikka.shizuku.server.util.UsersCompat

class ShizukuService : Service<ShizukuUserServiceManager, ShizukuClientManager, ShizukuConfigManager>() {

    private val mainHandler: Handler = Handler(Looper.myLooper()!!)
    private val managerUid: Int
    private val managerBaseline: PackageSignatureVerifier.Baseline
    private val initialManagerSourceDir: String?
    private val initialManagerLastUpdateTime: Long
    val nightEndpoint: NightServiceEndpoint
    private var heartbeatRunnable: Runnable? = null
    private val packageReconcilerExecutor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "shizuku-pkg-reconciler").apply { isDaemon = true }
        }

    @Volatile
    private var packageReconcileTask: ScheduledFuture<*>? = null
    private val managerAbsentRecheckPending = AtomicBoolean(false)

    /** Tracks active permission prompts by (uid, pid, requestCode) -> elapsedRealtimeMs to block forged/expired replies. */
    private val openPrompts = ConcurrentHashMap<Triple<Int, Int, Int>, Long>()

    /** Tracks timed access grants by uid -> expiration elapsedRealtimeMs and scheduled revocation callbacks. */
    private val accessTimerExpiry = ConcurrentHashMap<Int, Long>()
    private val accessTimerRunnables = ConcurrentHashMap<Int, Runnable>()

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
        initialManagerSourceDir = ai.sourceDir
        initialManagerLastUpdateTime = managerPi.lastUpdateTime

        managerUid = ai.uid

        clientManager.onClientDiedCallback = { uid, _, packageName ->
            handleClientProcessDied(uid, packageName)
        }
        userServiceManager.setManagerBaseline(managerBaseline)
        userServiceManager.setAccessPaused(configManager.isAccessPaused())

        nightEndpoint = NightServiceEndpoint(this)

        restorePersistedAccessTimers()

        // Package changes are handled by startPackageReconciler() every 3s. inotify
        // (FileObserver) on /data/app is blocked by SELinux for uid 2000 (shell), so
        // watching the APK directory only produced an AVC denial and no events.

        BinderSender.register(this, nightEndpoint)

        if (configManager.getNightDogEnabled()) {
            applyNightDogState(true)
        }

        startPackageReconciler()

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
        return clientManager.isOneTimeGranted(uid) || getAccessTimerRemainingMs(uid) > 0L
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

    private fun probeManagerPackage(): PackageSignatureVerifier.ProbeResult {
        return try {
            val pi = Android17Compat.getPackageInfoOrThrow(
                ManagerIdentity.packageName,
                PackageSignatureVerifier.signatureLookupFlags(),
                ManagerIdentity.userId
            )
            PackageSignatureVerifier.evaluatePackageInfo(pi, ManagerIdentity.userId)
        } catch (t: Throwable) {
            PackageSignatureVerifier.ProbeResult.LookupError(t)
        }
    }

    /**
     * Detects an in-place manager APK update after cryptographic signer verification has succeeded.
     * Exits with [ServerConstants.MANAGER_APK_UPDATED] so the native starter supervisor can
     * seamlessly hand off to the newly installed APK and native libraries.
     */
    private fun checkForManagerApkUpdate() {
        val prevDir = initialManagerSourceDir ?: return
        val pi = getManagerPackageInfo() ?: return
        val newDir = pi.applicationInfo?.sourceDir ?: return
        val updated = newDir != prevDir || pi.lastUpdateTime != initialManagerLastUpdateTime
        if (updated && File(newDir).canRead()) {
            Service.LOGGER.i(
                "Manager APK updated (verified signer): %s -> %s; initiating seamless server handoff",
                prevDir,
                newDir
            )
            System.exit(ServerConstants.MANAGER_APK_UPDATED)
        }
    }

    private fun scheduleManagerAbsentRecheck() {
        if (packageReconcilerExecutor.isShutdown) return
        if (!managerAbsentRecheckPending.compareAndSet(false, true)) return
        try {
            packageReconcilerExecutor.schedule({
                try {
                    when (val retryProbe = probeManagerPackage()) {
                        is PackageSignatureVerifier.ProbeResult.Present -> {
                            if (!managerBaseline.matches(retryProbe.snapshot)) {
                                Service.LOGGER.e("Manager package identity changed (appId/signer mismatch), terminating server")
                                System.exit(ServerConstants.MANAGER_APP_NOT_FOUND)
                            } else {
                                checkForManagerApkUpdate()
                            }
                        }
                        is PackageSignatureVerifier.ProbeResult.Absent -> {
                            Service.LOGGER.w(
                                "Manager app is still uninstalled in user %d after %dms grace period (%s), exiting...",
                                ManagerIdentity.userId,
                                MANAGER_ABSENT_GRACE_MS,
                                retryProbe.reason
                            )
                            System.exit(ServerConstants.MANAGER_APP_NOT_FOUND)
                        }
                        is PackageSignatureVerifier.ProbeResult.LookupError -> {
                            Service.LOGGER.w(retryProbe.cause, "Transient error re-probing manager package after grace period")
                        }
                    }
                } catch (t: Throwable) {
                    Service.LOGGER.w(t, "Manager absent grace-period re-check failed")
                } finally {
                    managerAbsentRecheckPending.set(false)
                }
            }, MANAGER_ABSENT_GRACE_MS, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            managerAbsentRecheckPending.set(false)
        }
    }

    /**
     * Verifies that the installed manager package in its designated user still matches the cryptographic
     * signing baseline captured when `shizuku_server` started.
     *
     * Returns `true` if verified; exits immediately if the manager package was replaced with a
     * different signing key. When the package is reported absent, re-verifies after a grace period
     * ([MANAGER_ABSENT_GRACE_MS]) before terminating so normal in-place manager updates do not
     * kill the server.
     */
    internal fun verifyManagerSignature(allowGraceRetry: Boolean = false): Boolean {
        return when (val probe = probeManagerPackage()) {
            is PackageSignatureVerifier.ProbeResult.Present -> {
                if (managerBaseline.matches(probe.snapshot)) {
                    checkForManagerApkUpdate()
                    true
                } else {
                    Service.LOGGER.e("Manager package identity changed (appId/signer mismatch), terminating server")
                    System.exit(ServerConstants.MANAGER_APP_NOT_FOUND)
                    false
                }
            }
            is PackageSignatureVerifier.ProbeResult.Absent -> {
                if (allowGraceRetry) {
                    Service.LOGGER.w(
                        "Manager app appears absent in user %d (%s), re-verifying in %dms...",
                        ManagerIdentity.userId,
                        probe.reason,
                        MANAGER_ABSENT_GRACE_MS
                    )
                    try {
                        Thread.sleep(MANAGER_ABSENT_GRACE_MS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return false
                    }
                    when (val retryProbe = probeManagerPackage()) {
                        is PackageSignatureVerifier.ProbeResult.Present -> {
                            if (managerBaseline.matches(retryProbe.snapshot)) {
                                checkForManagerApkUpdate()
                                true
                            } else {
                                Service.LOGGER.e("Manager package identity changed (appId/signer mismatch), terminating server")
                                System.exit(ServerConstants.MANAGER_APP_NOT_FOUND)
                                false
                            }
                        }
                        is PackageSignatureVerifier.ProbeResult.Absent -> {
                            Service.LOGGER.w(
                                "Manager app is still uninstalled in user %d after %dms grace period (%s), exiting...",
                                ManagerIdentity.userId,
                                MANAGER_ABSENT_GRACE_MS,
                                retryProbe.reason
                            )
                            System.exit(ServerConstants.MANAGER_APP_NOT_FOUND)
                            false
                        }
                        is PackageSignatureVerifier.ProbeResult.LookupError -> {
                            Service.LOGGER.w(retryProbe.cause, "Transient error re-probing manager package after grace period")
                            false
                        }
                    }
                } else {
                    Service.LOGGER.w(
                        "Manager app appears absent in user %d (%s), scheduling %dms grace-period re-check",
                        ManagerIdentity.userId,
                        probe.reason,
                        MANAGER_ABSENT_GRACE_MS
                    )
                    scheduleManagerAbsentRecheck()
                    false
                }
            }
            is PackageSignatureVerifier.ProbeResult.LookupError -> {
                Service.LOGGER.w(probe.cause, "Transient error probing manager package")
                false
            }
        }
    }

    /**
     * Periodically reconciles manager identity, active UserService host packages, and runtime
     * permission revocations on a dedicated background daemon thread so synchronous PMS Binder
     * calls never stall `mainHandler` or `NightDog.beat()`. Crucial under ADB (`u:r:shell:s0`),
     * where SELinux blocks `inotify` on `/data/app`.
     */
    private fun startPackageReconciler() {
        packageReconcileTask?.cancel(false)
        packageReconcileTask = packageReconcilerExecutor.scheduleWithFixedDelay(
            {
                try {
                    reconcileManagerAndClients()
                } catch (t: Throwable) {
                    Service.LOGGER.w(t, "Package reconciliation cycle failed")
                }
            },
            RECONCILE_INTERVAL_MS,
            RECONCILE_INTERVAL_MS,
            TimeUnit.MILLISECONDS
        )
    }

    internal fun reconcileManagerAndClients() {
        verifyManagerSignature(allowGraceRetry = true)
        userServiceManager.reconcileUserServicePackages()
        reconcileRuntimePermissionRevocations()
        reconcileExpiredAccessTimers()
    }

    private fun reconcileExpiredAccessTimers() {
        val now = SystemClock.elapsedRealtime()
        for ((uid, expiry) in accessTimerExpiry) {
            if (expiry <= now) {
                mainHandler.post { revokeTimedGrantNow(uid, expiry) }
            }
        }
    }

    /**
     * Checks all UIDs currently marked allowed in `ShizukuConfigManager`: if the user revoked
     * `kerneldroid.nightzuku.permission.API` via Android system Settings, revokes the in-memory
     * grant, pushes the updated state to live clients, and tears down running UserServices for that UID.
     */
    private fun reconcileRuntimePermissionRevocations() {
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

    internal fun onClientProcessDied(uid: Int, pid: Int) {
        clientManager.notifyProcessDied(uid, pid)
    }

    private fun handleClientProcessDied(uid: Int, packageName: String?) {
        val remaining = clientManager.findClients(uid).filter { record ->
            record.client?.asBinder()?.pingBinder() == true || nightEndpoint.hasNightCallback(record.pid)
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
                PackageManagerApis.getPackagesForUidNoThrow(uid)
            }
            onPermissionRevokedForUid(uid, packages)
            syncRuntimePermissionsForUid(uid, false)
        }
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
        Service.LOGGER.i("setAccessPaused: %s", paused)
        configManager.setAccessPaused(paused)
        userServiceManager.setAccessPaused(paused)

        for (record in clientManager.getActiveClients()) {
            val entry = configManager.find(record.uid)
            val tempGrant = isTemporaryGrantActive(record.uid)
            val allowed = !paused && (entry?.isAllowed() == true || tempGrant)
            val denied = !tempGrant && (entry?.isDenied() == true)
            val caps = TransactGuard.effectiveCapabilities(entry, paused, tempGrant)
            record.allowed = allowed
            pushPermissionState(record, denied, caps)
        }
    }

    override fun exit() {
        enforceManagerPermission("exit")
        Service.LOGGER.i("exit")
        heartbeatRunnable?.let { mainHandler.removeCallbacks(it) }
        heartbeatRunnable = null
        packageReconcileTask?.cancel(true)
        packageReconcileTask = null
        packageReconcilerExecutor.shutdownNow()
        nightEndpoint.shutdown()
        NightDog.stop()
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

        val now = SystemClock.elapsedRealtime()
        openPrompts.entries.removeIf { now - it.value > PROMPT_ANSWER_WINDOW_MS }
        openPrompts[Triple(callingUid, callingPid, requestCode)] = now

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

        val openedAt = openPrompts.remove(Triple(requestUid, requestPid, requestCode))
        if (openedAt == null) {
            Service.LOGGER.w(
                "Rejected unsolicited permission confirmation for uid=%d pid=%d code=%d (no active prompt)",
                requestUid, requestPid, requestCode
            )
            return
        }
        if (SystemClock.elapsedRealtime() - openedAt > PROMPT_ANSWER_WINDOW_MS) {
            Service.LOGGER.w("Prompt expired for uid=%d pid=%d code=%d", requestUid, requestPid, requestCode)
            if (!nightEndpoint.notifyRequestPermissionResult(requestUid, requestPid, requestCode, false, 0)) {
                clientManager.findClient(requestUid, requestPid)?.dispatchRequestPermissionResult(requestCode, false)
            }
            return
        }

        val allowed = data.getBoolean(ShizukuApiConstants.REQUEST_PERMISSION_REPLY_ALLOWED)
        val onetime = data.getBoolean(ShizukuApiConstants.REQUEST_PERMISSION_REPLY_IS_ONETIME)

        Service.LOGGER.i(
            "dispatchPermissionConfirmationResult: uid=%d, pid=%d, requestCode=%d, allowed=%s, onetime=%s",
            requestUid, requestPid, requestCode, allowed.toString(), onetime.toString()
        )

        cancelAccessTimer(requestUid)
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
                pushPermissionState(record, denied, caps)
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
            syncRuntimePermissionsForUid(requestUid, allowed)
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

    private fun pushPermissionState(record: ClientRecord, shouldShowRationale: Boolean, capabilities: Int) {
        val notifiedNight = nightEndpoint.notifyPermissionChanged(
            record.uid,
            record.pid,
            record.allowed,
            shouldShowRationale,
            capabilities
        )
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

    private fun syncRuntimePermissionsForUid(uid: Int, allowed: Boolean) {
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
            cancelAccessTimer(uid)
            val paused = configManager.isAccessPaused()
            val effectiveAllowed = allowed && !paused
            val caps = TransactGuard.effectiveCapabilities(configManager.find(uid), paused)

            val records = clientManager.findClients(uid)
            for (record in records) {
                record.allowed = effectiveAllowed
                pushPermissionState(record, denied, caps)
                if (!allowed) {
                    ActivityManagerApis.forceStopPackageNoThrow(record.packageName, UserHandleCompat.getUserId(record.uid))
                }
            }

            if (!allowed) {
                onPermissionRevokedForUid(uid, uidPackages)
            }

            syncRuntimePermissionsForUid(uid, allowed)
        } else if ((mask and NightProtocol.MASK_CAPABILITIES) != 0) {
            notifyCapabilitiesUpdated(uid)
        }
    }

    private fun cancelAccessTimer(uid: Int) {
        accessTimerExpiry.remove(uid)
        accessTimerRunnables.remove(uid)?.let { mainHandler.removeCallbacks(it) }
        configManager.setAccessExpiry(uid, null, 0L)
    }

    internal fun getAccessTimerRemainingMs(uid: Int): Long {
        val expiry = accessTimerExpiry[uid] ?: return 0L
        val remaining = expiry - SystemClock.elapsedRealtime()
        if (remaining <= 0L) {
            accessTimerExpiry.remove(uid)
            return 0L
        }
        return remaining
    }

    private fun restorePersistedAccessTimers() {
        val nowEpochMs = System.currentTimeMillis()
        for ((uid, expiresAtEpochMs) in configManager.entriesWithActiveExpiry()) {
            val remainingMs = expiresAtEpochMs - nowEpochMs
            if (remainingMs <= 0L) {
                revokeTimedGrantNow(uid)
            } else {
                scheduleAccessTimerCountdown(uid, remainingMs)
            }
        }
    }

    private fun revokeTimedGrantNow(uid: Int, expectedExpiry: Long? = null) {
        if (expectedExpiry != null) {
            if (!accessTimerExpiry.remove(uid, expectedExpiry)) return
        } else {
            accessTimerExpiry.remove(uid)
        }
        accessTimerRunnables.remove(uid)?.let { mainHandler.removeCallbacks(it) }
        Service.LOGGER.i("Access timer expired for uid=%d, revoking grant", uid)
        clientManager.clearOneTimeGrant(uid)
        val pkgs = PackageManagerApis.getPackagesForUidNoThrow(uid).toMutableList()
        configManager.update(uid, pkgs, ConfigManager.MASK_PERMISSION, 0)
        configManager.setAccessExpiry(uid, pkgs, 0L)
        for (record in clientManager.findClients(uid)) {
            record.allowed = false
            pushPermissionState(record, false, 0)
            ActivityManagerApis.forceStopPackageNoThrow(record.packageName, UserHandleCompat.getUserId(record.uid))
        }
        onPermissionRevokedForUid(uid, pkgs)
        syncRuntimePermissionsForUid(uid, false)
    }

    private fun scheduleAccessTimerCountdown(uid: Int, durationMs: Long) {
        val expiry = SystemClock.elapsedRealtime() + durationMs
        accessTimerExpiry[uid] = expiry
        val runnable = Runnable {
            revokeTimedGrantNow(uid, expiry)
        }
        accessTimerRunnables[uid] = runnable
        mainHandler.postDelayed(runnable, durationMs)
    }

    internal fun setAccessTimerForUid(uid: Int, durationMs: Long) {
        cancelAccessTimer(uid)
        if (durationMs <= 0L) {
            notifyCapabilitiesUpdated(uid)
            val stillAllowed = configManager.find(uid)?.isAllowed() == true || clientManager.isOneTimeGranted(uid)
            syncRuntimePermissionsForUid(uid, configManager.find(uid)?.isAllowed() == true)
            if (!stillAllowed) {
                val uidPackages = PackageManagerApis.getPackagesForUidNoThrow(uid)
                onPermissionRevokedForUid(uid, uidPackages)
            }
            return
        }

        val uidPackages = PackageManagerApis.getPackagesForUidNoThrow(uid).toMutableList()
        val expiresAtEpochMs = System.currentTimeMillis() + durationMs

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
        syncRuntimePermissionsForUid(uid, true)
    }

    internal fun setOneTimeGrantForUid(uid: Int, enabled: Boolean) {
        cancelAccessTimer(uid)
        val uidPackages = PackageManagerApis.getPackagesForUidNoThrow(uid).toMutableList()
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
            syncRuntimePermissionsForUid(uid, true)
        } else {
            clientManager.clearOneTimeGrant(uid)
            configManager.update(uid, uidPackages, ConfigManager.MASK_PERMISSION, ConfigManager.FLAG_ALLOWED)
            val caps = TransactGuard.effectiveCapabilities(configManager.find(uid), paused)
            for (record in clientManager.findClients(uid)) {
                record.allowed = !paused
                pushPermissionState(record, false, caps)
            }
            syncRuntimePermissionsForUid(uid, true)
        }
    }

    private fun onPermissionRevokedForUid(uid: Int, fallbackPackages: List<String> = emptyList()) {
        val removedByUid = userServiceManager.removeUserServicesForUid(uid)
        if (!removedByUid) {
            for (pkg in fallbackPackages) {
                userServiceManager.removeUserServicesForPackage(pkg)
            }
        }
    }

    private fun getApplications(userId: Int): ParcelableListSlice<PackageInfo> {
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
        } else if (code == ServerConstants.BINDER_TRANSACTION_getApplications) {
            val replyParcel = reply ?: return true
            val callingUid = Binder.getCallingUid()
            val callingPid = Binder.getCallingPid()
            if (!checkCallerPermission(
                    "getApplications",
                    callingUid,
                    callingPid,
                    clientManager.findClient(callingUid, callingPid)
                )
            ) {
                replyParcel.writeException(SecurityException("Permission denied"))
                return true
            }
            data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
            val userId = data.readInt()
            val result = getApplications(userId)
            replyParcel.writeNoException()
            result.writeToParcel(replyParcel, Parcelable.PARCELABLE_WRITE_RETURN_VALUE)
            return true
        } else if (code == ServerConstants.BINDER_TRANSACTION_setNightDogEnabled) {
            val replyParcel = reply ?: return true
            if (!checkCallerManagerPermission("setNightDogEnabled", Binder.getCallingUid(), Binder.getCallingPid())) {
                replyParcel.writeException(SecurityException("Permission denied"))
                return true
            }
            data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
            val enabled = data.readInt() != 0
            Service.LOGGER.i("setNightDogEnabled: %s", enabled)
            configManager.setNightDogEnabled(enabled)
            applyNightDogState(enabled)
            replyParcel.writeNoException()
            return true
        } else if (code == ServerConstants.BINDER_TRANSACTION_getNightDogEnabled) {
            val replyParcel = reply ?: return true
            if (!checkCallerManagerPermission("getNightDogEnabled", Binder.getCallingUid(), Binder.getCallingPid())) {
                replyParcel.writeException(SecurityException("Permission denied"))
                return true
            }
            data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
            replyParcel.writeNoException()
            replyParcel.writeInt(if (configManager.getNightDogEnabled()) 1 else 0)
            return true
        } else if (code == ServerConstants.BINDER_TRANSACTION_getNightDogStatus) {
            val replyParcel = reply ?: return true
            if (!checkCallerManagerPermission("getNightDogStatus", Binder.getCallingUid(), Binder.getCallingPid())) {
                replyParcel.writeException(SecurityException("Permission denied"))
                return true
            }
            data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
            val statusBundle = Bundle().apply {
                putBoolean("enabled", configManager.getNightDogEnabled())
                putBoolean("started", NightDog.isStarted())
                putInt("boundServicesCount", NightDog.getBoundServiceCount())
                putInt("totalRebinds", NightDog.getTotalRebinds())
                putLong("beatCount", NightDog.getBeatCount())
                putLong("uptimeMs", NightDog.getUptimeMs())
                putStringArrayList("boundServices", ArrayList(NightDog.getBoundServiceNames()))
            }
            replyParcel.writeNoException()
            replyParcel.writeBundle(statusBundle)
            return true
        } else if (code == ServerConstants.BINDER_TRANSACTION_claimUserServiceLaunch) {
            val replyParcel = reply ?: return true
            if (Binder.getCallingUid() != OsUtils.getUid()) {
                replyParcel.writeException(SecurityException("Permission denied"))
                return true
            }
            data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
            val token = data.readString()
            val claimed = token != null && userServiceManager.claimUserServiceLaunch(token, Binder.getCallingPid())
            replyParcel.writeNoException()
            replyParcel.writeInt(if (claimed) 1 else 0)
            return true
        } else if (code == ServerConstants.BINDER_TRANSACTION_setAccessPaused) {
            val replyParcel = reply ?: return true
            if (!checkCallerManagerPermission("setAccessPaused", Binder.getCallingUid(), Binder.getCallingPid())) {
                replyParcel.writeException(SecurityException("Permission denied"))
                return true
            }
            data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
            val paused = data.readInt() != 0
            setAccessPaused(paused)
            replyParcel.writeNoException()
            return true
        } else if (code == ServerConstants.BINDER_TRANSACTION_getAccessPaused) {
            val replyParcel = reply ?: return true
            if (!checkCallerManagerPermission("getAccessPaused", Binder.getCallingUid(), Binder.getCallingPid())) {
                replyParcel.writeException(SecurityException("Permission denied"))
                return true
            }
            data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
            replyParcel.writeNoException()
            replyParcel.writeInt(if (configManager.isAccessPaused()) 1 else 0)
            return true
        } else if (code == ServerConstants.BINDER_TRANSACTION_setOneTimeGrant) {
            val replyParcel = reply ?: return true
            if (!checkCallerManagerPermission("setOneTimeGrant", Binder.getCallingUid(), Binder.getCallingPid())) {
                replyParcel.writeException(SecurityException("Permission denied"))
                return true
            }
            data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
            val targetUid = data.readInt()
            val enabled = data.readInt() != 0
            setOneTimeGrantForUid(targetUid, enabled)
            replyParcel.writeNoException()
            return true
        } else if (code == ServerConstants.BINDER_TRANSACTION_isOneTimeGrant) {
            val replyParcel = reply ?: return true
            if (!checkCallerManagerPermission("isOneTimeGrant", Binder.getCallingUid(), Binder.getCallingPid())) {
                replyParcel.writeException(SecurityException("Permission denied"))
                return true
            }
            data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
            val targetUid = data.readInt()
            replyParcel.writeNoException()
            replyParcel.writeInt(if (clientManager.isOneTimeGranted(targetUid)) 1 else 0)
            return true
        } else if (code == ServerConstants.BINDER_TRANSACTION_setAccessTimer) {
            val replyParcel = reply ?: return true
            if (!checkCallerManagerPermission("setAccessTimer", Binder.getCallingUid(), Binder.getCallingPid())) {
                replyParcel.writeException(SecurityException("Permission denied"))
                return true
            }
            data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
            val targetUid = data.readInt()
            val durationMs = data.readLong()
            setAccessTimerForUid(targetUid, durationMs)
            replyParcel.writeNoException()
            return true
        } else if (code == ServerConstants.BINDER_TRANSACTION_getAccessTimerRemaining) {
            val replyParcel = reply ?: return true
            if (!checkCallerManagerPermission("getAccessTimerRemaining", Binder.getCallingUid(), Binder.getCallingPid())) {
                replyParcel.writeException(SecurityException("Permission denied"))
                return true
            }
            data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
            val targetUid = data.readInt()
            replyParcel.writeNoException()
            replyParcel.writeLong(getAccessTimerRemainingMs(targetUid))
            return true
        } else if (code == ServerConstants.BINDER_TRANSACTION_forceStopApp) {
            val replyParcel = reply ?: return true
            if (!checkCallerManagerPermission("forceStopApp", Binder.getCallingUid(), Binder.getCallingPid())) {
                replyParcel.writeException(SecurityException("Permission denied"))
                return true
            }
            data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
            val packageName = data.readString()
            val targetUid = data.readInt()
            val userId = UserHandleCompat.getUserId(targetUid)
            val pkgs = if (!packageName.isNullOrBlank()) listOf(packageName) else PackageManagerApis.getPackagesForUidNoThrow(targetUid)
            for (pkg in pkgs) {
                ActivityManagerApis.forceStopPackageNoThrow(pkg, userId)
            }
            onPermissionRevokedForUid(targetUid, pkgs)
            replyParcel.writeNoException()
            return true
        } else if (code == ServerConstants.BINDER_TRANSACTION_getAppControlInfo) {
            val replyParcel = reply ?: return true
            if (!checkCallerManagerPermission("getAppControlInfo", Binder.getCallingUid(), Binder.getCallingPid())) {
                replyParcel.writeException(SecurityException("Permission denied"))
                return true
            }
            data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
            val targetUid = data.readInt()
            val entry = configManager.find(targetUid)
            val rawCaps = (entry?.flags ?: 0) and NightProtocol.MASK_CAPABILITIES
            val caps = if (rawCaps == 0) NightProtocol.DEFAULT_CAPABILITIES else rawCaps
            val activePids = clientManager.findClients(targetUid)
                .filter { it.client?.asBinder()?.pingBinder() == true || nightEndpoint.hasNightCallback(it.pid) }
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
            val timerRemainingMs = getAccessTimerRemainingMs(targetUid)
            val oneTime = clientManager.isOneTimeGranted(targetUid)
            val bundle = Bundle().apply {
                putBoolean("allowed", entry?.isAllowed() == true || oneTime || timerRemainingMs > 0L)
                putBoolean("oneTime", oneTime)
                putLong("timerRemainingMs", timerRemainingMs)
                putInt("capabilities", caps)
                putLong("lastConnectedAt", entry?.lastConnectedAt ?: 0L)
                putIntArray("activePids", activePids)
                putString("signerSha256", signer)
            }
            replyParcel.writeNoException()
            replyParcel.writeBundle(bundle)
            return true
        } else if (code == ServerConstants.BINDER_TRANSACTION_requestBinderForClient) {
            val replyParcel = reply ?: return true
            val callingUid = Binder.getCallingUid()
            val callingPid = Binder.getCallingPid()
            data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
            val targetUid = data.readInt()
            val targetPid = data.readInt()
            if (!checkCallerManagerPermission("requestBinderForClient", callingUid, callingPid) && callingUid != targetUid) {
                replyParcel.writeException(SecurityException("Permission denied"))
                return true
            }
            BinderSender.dispatchToUid(targetUid, targetPid)
            replyParcel.writeNoException()
            return true
        } else if (code == ServerConstants.BINDER_TRANSACTION_getSmartLogs) {
            val replyParcel = reply ?: return true
            if (!checkCallerManagerPermission("getSmartLogs", Binder.getCallingUid(), Binder.getCallingPid())) {
                replyParcel.writeException(SecurityException("Permission denied"))
                return true
            }
            data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
            val bundle = ServerSmartLogCollector.buildSmartLogsBundle()
            replyParcel.writeNoException()
            replyParcel.writeBundle(bundle)
            return true
        } else if (code == ServerConstants.BINDER_TRANSACTION_clearSmartLogs) {
            val replyParcel = reply ?: return true
            if (!checkCallerManagerPermission("clearSmartLogs", Binder.getCallingUid(), Binder.getCallingPid())) {
                replyParcel.writeException(SecurityException("Permission denied"))
                return true
            }
            data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
            ServerSmartLogCollector.clearSmartLogs()
            replyParcel.writeNoException()
            return true
        } else if (code == ServerConstants.BINDER_TRANSACTION_getSecurityPolicy) {
            val replyParcel = reply ?: return true
            if (!checkCallerManagerPermission("getSecurityPolicy", Binder.getCallingUid(), Binder.getCallingPid())) {
                replyParcel.writeException(SecurityException("Permission denied"))
                return true
            }
            data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
            val bundle = configManager.getSecurityPolicyBundle()
            replyParcel.writeNoException()
            replyParcel.writeBundle(bundle)
            return true
        } else if (code == ServerConstants.BINDER_TRANSACTION_setSecurityPolicy) {
            val replyParcel = reply ?: return true
            if (!checkCallerManagerPermission("setSecurityPolicy", Binder.getCallingUid(), Binder.getCallingPid())) {
                replyParcel.writeException(SecurityException("Permission denied"))
                return true
            }
            data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
            val bundle = data.readBundle(ShizukuService::class.java.classLoader)
            if (bundle != null) {
                if (bundle.containsKey("accessPaused")) {
                    setAccessPaused(bundle.getBoolean("accessPaused"))
                }
                val policyChanged = configManager.updateSecurityPolicy(bundle)
                if (policyChanged) {
                    enforceUserPolicyOnActiveClients()
                    BinderSender.dispatchTask {
                        sendBinderToClient()
                    }
                }
            }
            replyParcel.writeNoException()
            return true
        } else if (code == ServerConstants.BINDER_TRANSACTION_getDeviceUsers) {
            val replyParcel = reply ?: return true
            if (!checkCallerManagerPermission("getDeviceUsers", Binder.getCallingUid(), Binder.getCallingPid())) {
                replyParcel.writeException(SecurityException("Permission denied"))
                return true
            }
            data.enforceInterface(ShizukuApiConstants.BINDER_DESCRIPTOR)
            val snapshots = configManager.getDeviceUsersSnapshot()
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

    private fun enforceUserPolicyOnActiveClients() {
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

    private fun applyNightDogState(enabled: Boolean) {
        heartbeatRunnable?.let { mainHandler.removeCallbacks(it) }
        heartbeatRunnable = null

        if (enabled) {
            if (!NightDog.isStarted()) {
                Service.LOGGER.i("Starting NightDog watchdog...")
                NightDog.start(
                    timeoutMs = NightDog.DEFAULT_TIMEOUT_MS,
                    pollIntervalMs = NightDog.DEFAULT_POLL_INTERVAL_MS,
                    listener = object : NightDog.Listener {
                        override fun onServiceRecovered(name: String) {
                            Service.LOGGER.i("NightDog: system service '%s' recovered, refreshing bindings", name)
                            Android17Compat.invalidate(name)
                            mainHandler.post {
                                if (name == Context.ACTIVITY_SERVICE) {
                                    BinderSender.register(this@ShizukuService, nightEndpoint)
                                }
                                if (name == Context.ACTIVITY_SERVICE || name == "package" || name == Context.USER_SERVICE) {
                                    if (!packageReconcilerExecutor.isShutdown) {
                                        runCatching {
                                            packageReconcilerExecutor.execute {
                                                try {
                                                    reconcileManagerAndClients()
                                                } catch (t: Throwable) {
                                                    Service.LOGGER.w(t, "Post-recovery reconciliation failed")
                                                }
                                            }
                                        }
                                    }
                                    BinderSender.dispatchTask {
                                        sendBinderToManager()
                                        sendBinderToClient()
                                    }
                                }
                            }
                        }

                        override fun onFatalFault(reason: String) {
                            Service.LOGGER.e("NightDog detected fatal fault (%s), terminating server for recovery", reason)
                            ServerSmartLogCollector.recordServerError(
                                category = "NIGHTDOG_FATAL_FAULT",
                                summary = "NightDog watchdog triggered server recovery due to fatal fault: $reason",
                                extraDetails = "reason=$reason\n" +
                                    "boundServices=${NightDog.getBoundServiceNames().joinToString()}\n" +
                                    "totalRebinds=${NightDog.getTotalRebinds()}"
                            )
                        }
                    }
                )
                Service.LOGGER.i("NightDog watchdog started")
            }

            val heartbeat = object : Runnable {
                override fun run() {
                    if (!NightDog.isStarted()) return
                    NightDog.beat()
                    mainHandler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
                }
            }
            heartbeatRunnable = heartbeat
            NightDog.beat()
            mainHandler.postDelayed(heartbeat, HEARTBEAT_INTERVAL_MS)
        } else {
            if (NightDog.isStarted()) {
                NightDog.stop()
                Service.LOGGER.i("NightDog watchdog stopped")
            }
        }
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

        private const val HEARTBEAT_INTERVAL_MS = 5_000L
        private const val RECONCILE_INTERVAL_MS = 3_000L
        private const val MANAGER_ABSENT_GRACE_MS = 2_000L
        private const val PROMPT_ANSWER_WINDOW_MS = 5 * 60 * 1000L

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
