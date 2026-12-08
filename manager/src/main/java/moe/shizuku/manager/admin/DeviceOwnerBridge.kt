package moe.shizuku.manager.admin

import android.Manifest
import android.app.admin.DeviceAdminInfo
import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.os.UserManager
import android.provider.Settings
import android.util.Log
import androidx.annotation.RequiresApi
import java.util.concurrent.Executor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import moe.shizuku.manager.AppConstants
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.ktx.isComponentEnabled
import moe.shizuku.manager.ktx.setComponentEnabled

/**
 * Hybrid offline privilege bridge backed by Android's `DevicePolicyManager`.
 *
 * When Nightzuku is provisioned as Device Owner, this layer survives cold reboots without Wi-Fi
 * or an active `adbd` session and covers package management, runtime permissions, scope
 * delegation, and USB ADB persistence (`Settings.Global.ADB_ENABLED`). Full UID 2000 shell
 * operations still rely on the Nightzuku server once wireless or USB ADB becomes available.
 *
 * To avoid accidental provisioning on normal devices while preserving in-place upgrade safety for
 * already-provisioned installs, `NightzukuDeviceAdminReceiver` remains enabled in the manifest
 * (preventing `DevicePolicyManagerService.handlePackagesChanged()` from stripping `ActiveAdmin`
 * while leaving `device_owner_2.xml` orphaned), hides itself from inactive system pickers via
 * `android:visible="false"`, and is disabled at runtime once unlocked whenever no admin/owner role
 * is active and the user has not explicitly opted in.
 */
object DeviceOwnerBridge {

    enum class AdminRole {
        NONE,
        DEVICE_ADMIN,
        PROFILE_OWNER,
        DEVICE_OWNER
    }

    data class AdminStatus(
        val role: AdminRole = AdminRole.NONE,
        val isDeviceOwner: Boolean = false,
        val isProfileOwner: Boolean = false,
        val isAdminActive: Boolean = false,
        val receiverEnabled: Boolean = false,
        val receiverOptIn: Boolean = false
    ) {
        val isActive: Boolean
            get() = role != AdminRole.NONE

        val isOwner: Boolean
            get() = role == AdminRole.DEVICE_OWNER || role == AdminRole.PROFILE_OWNER
    }

    data class TransferTarget(
        val componentName: ComponentName,
        val packageName: String,
        val appLabel: String
    )

    sealed interface RevokeResult {
        data class Success(
            val previousRole: AdminRole,
            val pendingAdminCleanup: Boolean
        ) : RevokeResult

        data object NotActive : RevokeResult

        data class ManagedProfileUnsupported(val cause: Throwable?) : RevokeResult

        data class Failed(val reason: String, val cause: Throwable? = null) : RevokeResult
    }

    sealed interface TransferResult {
        data class Success(val target: ComponentName) : TransferResult
        data object UnsupportedApi : TransferResult
        data object NotOwner : TransferResult
        data class Failed(val reason: String, val cause: Throwable? = null) : TransferResult
    }

    private data class StrictActiveSnapshot(
        val isDeviceOwner: Boolean,
        val isProfileOwner: Boolean,
        val isAdminActive: Boolean,
        val activeComponents: List<ComponentName>
    ) {
        val hasAnyRole: Boolean
            get() = isDeviceOwner || isProfileOwner || isAdminActive
    }

    private const val ADMIN_CLEANUP_POLL_INTERVAL_MS = 100L
    private const val ADMIN_CLEANUP_FALLBACK_REMOVE_MS = 600L
    private const val ADMIN_CLEANUP_TIMEOUT_MS = 2000L
    private const val ON_DISABLED_RECONCILE_DELAY_MS = 500L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val _status = MutableStateFlow(AdminStatus())
    val status: StateFlow<AdminStatus> = _status.asStateFlow()

    @JvmStatic
    fun isDeviceOwner(context: Context): Boolean {
        val appCtx = context.applicationContext ?: context
        val dpm = appCtx.getSystemService(DevicePolicyManager::class.java) ?: return false
        return runCatching { dpm.isDeviceOwnerApp(appCtx.packageName) }.getOrDefault(false)
    }

    @JvmStatic
    fun isProfileOwner(context: Context): Boolean {
        val appCtx = context.applicationContext ?: context
        val dpm = appCtx.getSystemService(DevicePolicyManager::class.java) ?: return false
        return runCatching { dpm.isProfileOwnerApp(appCtx.packageName) }.getOrDefault(false)
    }

    @JvmStatic
    fun isAdminActive(context: Context): Boolean {
        val appCtx = context.applicationContext ?: context
        val dpm = appCtx.getSystemService(DevicePolicyManager::class.java) ?: return false
        val receiver = NightzukuDeviceAdminReceiver.getComponentName(appCtx)
        val directActive = runCatching { dpm.isAdminActive(receiver) }.getOrDefault(false)
        if (directActive) return true
        // Defensively check activeAdmins as well; some OEM implementations can disagree with isAdminActive().
        return runCatching {
            dpm.activeAdmins?.any { it.packageName == appCtx.packageName } == true
        }.getOrDefault(false)
    }

    @JvmStatic
    fun getAdminStatus(context: Context): AdminStatus {
        val appCtx = context.applicationContext ?: context
        val isDo = isDeviceOwner(appCtx)
        val isPo = isProfileOwner(appCtx)
        val isAdmin = isAdminActive(appCtx)
        val role = when {
            isDo -> AdminRole.DEVICE_OWNER
            isPo -> AdminRole.PROFILE_OWNER
            isAdmin -> AdminRole.DEVICE_ADMIN
            else -> AdminRole.NONE
        }
        val component = NightzukuDeviceAdminReceiver.getComponentName(appCtx)
        val receiverEnabled = runCatching {
            appCtx.packageManager.isComponentEnabled(component, defaultValue = true)
        }.getOrDefault(true)
        val receiverOptIn = readReceiverOptIn(appCtx)
        return AdminStatus(
            role = role,
            isDeviceOwner = isDo,
            isProfileOwner = isPo,
            isAdminActive = isAdmin,
            receiverEnabled = receiverEnabled,
            receiverOptIn = receiverOptIn
        )
    }

    @JvmStatic
    fun refreshStatus(context: Context): AdminStatus {
        val current = getAdminStatus(context)
        _status.value = current
        return current
    }

    /**
     * Reconciles the runtime enabled state of `NightzukuDeviceAdminReceiver`.
     *
     * Safety invariants:
     * 1. Never disables the receiver while Direct Boot is locked (`!UserManager.isUserUnlocked`).
     * 2. Never disables the receiver if `DevicePolicyManager` is unavailable or any query throws.
     * 3. Always keeps the receiver enabled while Device Owner, Profile Owner, or Device Admin is
     *    active so `DevicePolicyManagerService.handlePackagesChanged()` never strips `ActiveAdmin`.
     * 4. When positively confirmed inactive and unlocked, matches the explicit opt-in preference
     *    (default `false`) so Nightzuku does not appear in third-party Device Admin pickers.
     */
    @JvmStatic
    fun reconcileReceiverComponentState(context: Context): AdminStatus {
        val appCtx = context.applicationContext ?: context
        val unlocked = runCatching {
            val um = appCtx.getSystemService(UserManager::class.java)
            um == null || um.isUserUnlocked
        }.getOrDefault(false)

        if (!unlocked) {
            return refreshStatus(appCtx)
        }

        val strict = queryActiveStateStrict(appCtx) ?: return refreshStatus(appCtx)
        val desiredEnabled = strict.hasAnyRole || readReceiverOptIn(appCtx)
        setReceiverComponentEnabledIfNeeded(appCtx, desiredEnabled)
        return refreshStatus(appCtx)
    }

    @JvmStatic
    fun setDeviceAdminReceiverOptIn(context: Context, enabled: Boolean): AdminStatus {
        val appCtx = context.applicationContext ?: context
        writeReceiverOptIn(appCtx, enabled)
        val strict = queryActiveStateStrict(appCtx)
        if (enabled) {
            setReceiverComponentEnabledIfNeeded(appCtx, true)
        } else if (strict != null && !strict.hasAnyRole) {
            setReceiverComponentEnabledIfNeeded(appCtx, false)
        }
        return refreshStatus(appCtx)
    }

    /**
     * Invoked from `NightzukuDeviceAdminReceiver.onDisabled()`. Schedules reconciliation after a
     * brief delay so `DevicePolicyManagerService.removeAdminArtifacts()` finishes removing the
     * admin from `mAdminMap` / `mRemovingAdmins` before the receiver component is disabled.
     */
    @JvmStatic
    fun onAdminDisabled(context: Context) {
        val appCtx = context.applicationContext ?: context
        refreshStatus(appCtx)
        mainHandler.postDelayed({
            reconcileReceiverComponentState(appCtx)
        }, ON_DISABLED_RECONCILE_DELAY_MS)
    }

    /**
     * Revokes active Device Owner, Profile Owner, or plain Device Admin privileges held by
     * Nightzuku.
     *
     * Note: `clearDeviceOwnerApp`, `clearProfileOwner`, and `removeActiveAdmin` queue an
     * asynchronous ordered `ACTION_DEVICE_ADMIN_DISABLED` broadcast in `DevicePolicyManagerService`
     * before `removeAdminArtifacts()` clears `mAdminMap`. Therefore the receiver component is
     * intentionally kept enabled until `isAdminActive()` transitions to `false` (handled by
     * [revokeOwnershipOrAdminAndSettle] and [onAdminDisabled]).
     */
    @Suppress("DEPRECATION")
    @JvmStatic
    fun revokeOwnershipOrAdmin(context: Context): RevokeResult {
        val appCtx = context.applicationContext ?: context
        val dpm = appCtx.getSystemService(DevicePolicyManager::class.java)
            ?: return RevokeResult.Failed("DevicePolicyManager unavailable")
        val receiver = NightzukuDeviceAdminReceiver.getComponentName(appCtx)

        val isDo = runCatching { dpm.isDeviceOwnerApp(appCtx.packageName) }.getOrDefault(false)
        val isPo = runCatching { dpm.isProfileOwnerApp(appCtx.packageName) }.getOrDefault(false)
        val activeComponents = collectOwnActiveAdmins(dpm, appCtx.packageName, receiver)

        val previousRole = when {
            isDo -> AdminRole.DEVICE_OWNER
            isPo -> AdminRole.PROFILE_OWNER
            activeComponents.isNotEmpty() -> AdminRole.DEVICE_ADMIN
            else -> AdminRole.NONE
        }

        if (previousRole == AdminRole.NONE) {
            writeReceiverOptIn(appCtx, false)
            reconcileReceiverComponentState(appCtx)
            return RevokeResult.NotActive
        }

        // Persist opt-out immediately, but keep the receiver enabled until DPMS finishes
        // delivering ACTION_DEVICE_ADMIN_DISABLED and executing removeAdminArtifacts().
        writeReceiverOptIn(appCtx, false)

        if (isDo) {
            try {
                dpm.clearDeviceOwnerApp(appCtx.packageName)
            } catch (t: Throwable) {
                Log.w(AppConstants.TAG, "clearDeviceOwnerApp failed", t)
                refreshStatus(appCtx)
                return RevokeResult.Failed(t.message ?: t.javaClass.simpleName, t)
            }
            if (isDeviceOwner(appCtx)) {
                refreshStatus(appCtx)
                return RevokeResult.Failed("Device Owner is still active after clearDeviceOwnerApp")
            }
            // Defensively clear affiliated Profile Owner on the same user if still present.
            if (isProfileOwner(appCtx)) {
                runCatching { dpm.clearProfileOwner(receiver) }
                    .onFailure { Log.w(AppConstants.TAG, "Secondary clearProfileOwner failed", it) }
            }
        } else if (isPo) {
            try {
                dpm.clearProfileOwner(receiver)
            } catch (se: SecurityException) {
                Log.w(AppConstants.TAG, "clearProfileOwner threw SecurityException", se)
                refreshStatus(appCtx)
                if (isManagedProfileUser(appCtx) ||
                    se.message?.contains("managed profile", ignoreCase = true) == true
                ) {
                    return RevokeResult.ManagedProfileUnsupported(se)
                }
                return RevokeResult.Failed(se.message ?: se.javaClass.simpleName, se)
            } catch (t: Throwable) {
                Log.w(AppConstants.TAG, "clearProfileOwner failed", t)
                refreshStatus(appCtx)
                return RevokeResult.Failed(t.message ?: t.javaClass.simpleName, t)
            }
            if (isProfileOwner(appCtx)) {
                refreshStatus(appCtx)
                return RevokeResult.Failed("Profile Owner is still active after clearProfileOwner")
            }
        } else {
            var lastFailure: Throwable? = null
            for (component in activeComponents) {
                try {
                    dpm.removeActiveAdmin(component)
                } catch (t: Throwable) {
                    Log.w(AppConstants.TAG, "removeActiveAdmin($component) failed", t)
                    lastFailure = t
                }
            }
            if (lastFailure != null && isAdminActive(appCtx)) {
                refreshStatus(appCtx)
                return RevokeResult.Failed(
                    lastFailure.message ?: lastFailure.javaClass.simpleName,
                    lastFailure
                )
            }
        }

        val stillActiveAdmin = isAdminActive(appCtx)
        if (!stillActiveAdmin) {
            reconcileReceiverComponentState(appCtx)
        } else {
            refreshStatus(appCtx)
        }
        return RevokeResult.Success(
            previousRole = previousRole,
            pendingAdminCleanup = stillActiveAdmin
        )
    }

    /**
     * Runs [revokeOwnershipOrAdmin] and waits briefly for `DevicePolicyManagerService`'s
     * asynchronous `removeAdminArtifacts()` cleanup to finish before disabling the receiver
     * component and refreshing live status.
     */
    suspend fun revokeOwnershipOrAdminAndSettle(context: Context): RevokeResult {
        val appCtx = context.applicationContext ?: context
        val result = withContext(Dispatchers.IO) {
            revokeOwnershipOrAdmin(appCtx)
        }
        if (result !is RevokeResult.Success || !result.pendingAdminCleanup) {
            return result
        }

        val receiver = NightzukuDeviceAdminReceiver.getComponentName(appCtx)
        val dpm = appCtx.getSystemService(DevicePolicyManager::class.java)
        var elapsed = 0L
        var fallbackRemoveIssued = false

        while (elapsed < ADMIN_CLEANUP_TIMEOUT_MS) {
            delay(ADMIN_CLEANUP_POLL_INTERVAL_MS)
            elapsed += ADMIN_CLEANUP_POLL_INTERVAL_MS

            val stillOwner = isDeviceOwner(appCtx) || isProfileOwner(appCtx)
            val stillAdmin = isAdminActive(appCtx)
            if (!stillOwner && !stillAdmin) {
                reconcileReceiverComponentState(appCtx)
                return RevokeResult.Success(
                    previousRole = result.previousRole,
                    pendingAdminCleanup = false
                )
            }
            if (!stillOwner && stillAdmin && !fallbackRemoveIssued && elapsed >= ADMIN_CLEANUP_FALLBACK_REMOVE_MS) {
                fallbackRemoveIssued = true
                runCatching { dpm?.removeActiveAdmin(receiver) }
                    .onFailure { Log.w(AppConstants.TAG, "Fallback removeActiveAdmin failed", it) }
            }
        }

        val finalStatus = reconcileReceiverComponentState(appCtx)
        return RevokeResult.Success(
            previousRole = result.previousRole,
            pendingAdminCleanup = finalStatus.isAdminActive
        )
    }

    /**
     * Lists installed third-party `DeviceAdminReceiver` components that explicitly declare
     * `<support-transfer-ownership />` and are eligible targets for
     * `DevicePolicyManager.transferOwnership()` (Android 9+ / API 28+).
     */
    @JvmStatic
    fun getEligibleTransferTargets(context: Context): List<TransferTarget> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return emptyList()
        val appCtx = context.applicationContext ?: context
        val pm = appCtx.packageManager
        val intent = Intent(DeviceAdminReceiver.ACTION_DEVICE_ADMIN_ENABLED)
        val resolves = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryBroadcastReceivers(
                    intent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.GET_META_DATA.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.queryBroadcastReceivers(intent, PackageManager.GET_META_DATA)
            }
        }.getOrDefault(emptyList())

        val seen = LinkedHashSet<ComponentName>()
        val targets = ArrayList<TransferTarget>()
        for (ri in resolves) {
            val ai = ri.activityInfo ?: continue
            val pkg = ai.packageName ?: continue
            if (pkg == appCtx.packageName) continue
            if (!ai.exported || ai.permission != Manifest.permission.BIND_DEVICE_ADMIN) continue
            val appInfo = ai.applicationInfo ?: continue
            if ((appInfo.flags and ApplicationInfo.FLAG_EXTERNAL_STORAGE) != 0) continue
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                runCatching { pm.isInstantApp(pkg) }.getOrDefault(false)
            ) {
                continue
            }

            val adminInfo = runCatching { DeviceAdminInfo(appCtx, ri) }.getOrNull() ?: continue
            if (!adminInfo.supportsTransferOwnership()) continue

            val component = adminInfo.component
            if (!seen.add(component)) continue
            val label = runCatching {
                pm.getApplicationLabel(appInfo).toString().ifBlank { pkg }
            }.getOrDefault(pkg)

            targets.add(
                TransferTarget(
                    componentName = component,
                    packageName = pkg,
                    appLabel = label
                )
            )
        }
        return targets.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.appLabel })
    }

    /**
     * Atomically transfers Device Owner or Profile Owner authority to [target] on Android 9+
     * (API 28+). If the transfer fails, Android automatically rolls back ownership to Nightzuku.
     */
    @JvmStatic
    fun transferOwnership(context: Context, target: ComponentName): TransferResult {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            return TransferResult.UnsupportedApi
        }
        val appCtx = context.applicationContext ?: context
        val dpm = appCtx.getSystemService(DevicePolicyManager::class.java)
            ?: return TransferResult.Failed("DevicePolicyManager unavailable")
        if (!isDeviceOwner(appCtx) && !isProfileOwner(appCtx)) {
            refreshStatus(appCtx)
            return TransferResult.NotOwner
        }
        val admin = NightzukuDeviceAdminReceiver.getComponentName(appCtx)
        return try {
            dpm.transferOwnership(admin, target, PersistableBundle())
            writeReceiverOptIn(appCtx, false)
            reconcileReceiverComponentState(appCtx)
            TransferResult.Success(target)
        } catch (t: Throwable) {
            Log.w(AppConstants.TAG, "transferOwnership($target) failed", t)
            refreshStatus(appCtx)
            TransferResult.Failed(t.message ?: t.javaClass.simpleName, t)
        }
    }

    private fun queryActiveStateStrict(appCtx: Context): StrictActiveSnapshot? {
        val dpm = appCtx.getSystemService(DevicePolicyManager::class.java) ?: return null
        val receiver = NightzukuDeviceAdminReceiver.getComponentName(appCtx)
        return try {
            val isDo = dpm.isDeviceOwnerApp(appCtx.packageName)
            val isPo = dpm.isProfileOwnerApp(appCtx.packageName)
            val directActive = dpm.isAdminActive(receiver)
            val activeList = dpm.activeAdmins.orEmpty()
                .filter { it.packageName == appCtx.packageName }
            val components = LinkedHashSet<ComponentName>()
            if (directActive) components.add(receiver)
            components.addAll(activeList)
            StrictActiveSnapshot(
                isDeviceOwner = isDo,
                isProfileOwner = isPo,
                isAdminActive = directActive || activeList.isNotEmpty(),
                activeComponents = components.toList()
            )
        } catch (t: Throwable) {
            Log.w(AppConstants.TAG, "Strict DevicePolicyManager query failed; preserving receiver state", t)
            null
        }
    }

    private fun collectOwnActiveAdmins(
        dpm: DevicePolicyManager,
        packageName: String,
        receiver: ComponentName
    ): List<ComponentName> {
        val result = LinkedHashSet<ComponentName>()
        if (runCatching { dpm.isAdminActive(receiver) }.getOrDefault(false)) {
            result.add(receiver)
        }
        runCatching { dpm.activeAdmins }.getOrNull()
            ?.filter { it.packageName == packageName }
            ?.forEach { result.add(it) }
        return result.toList()
    }

    private fun isManagedProfileUser(appCtx: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        return runCatching {
            appCtx.getSystemService(UserManager::class.java)?.isManagedProfile == true
        }.getOrDefault(false)
    }

    private fun setReceiverComponentEnabledIfNeeded(appCtx: Context, desiredEnabled: Boolean) {
        val component = NightzukuDeviceAdminReceiver.getComponentName(appCtx)
        runCatching {
            val pm = appCtx.packageManager
            val currentlyEnabled = pm.isComponentEnabled(component, defaultValue = true)
            if (currentlyEnabled != desiredEnabled) {
                pm.setComponentEnabled(component, desiredEnabled)
            }
        }.onFailure { t ->
            Log.w(AppConstants.TAG, "Failed to update NightzukuDeviceAdminReceiver enabled=$desiredEnabled", t)
        }
    }

    private fun readReceiverOptIn(appCtx: Context): Boolean {
        return runCatching {
            ShizukuSettings.initialize(appCtx)
            ShizukuSettings.isDeviceAdminReceiverEnabled()
        }.getOrDefault(false)
    }

    private fun writeReceiverOptIn(appCtx: Context, enabled: Boolean) {
        runCatching {
            ShizukuSettings.initialize(appCtx)
            ShizukuSettings.setDeviceAdminReceiverEnabled(enabled)
        }.onFailure { t ->
            Log.w(AppConstants.TAG, "Failed to persist device_admin_receiver_enabled=$enabled", t)
        }
    }

    /**
     * Keeps USB debugging (`Settings.Global.ADB_ENABLED`) enabled via `DevicePolicyManagerService`
     * (UID 1000). Useful for offline USB-C ADB Host dongles (e.g., ESP32-S3) on Android 17+.
     * Note: AOSP does not whitelist `adb_wifi_enabled` in `setGlobalSetting()`.
     */
    @Suppress("DEPRECATION")
    @JvmStatic
    fun ensureUsbDebuggingEnabled(context: Context): Boolean {
        if (!isDeviceOwner(context)) return false
        val appCtx = context.applicationContext ?: context
        val dpm = appCtx.getSystemService(DevicePolicyManager::class.java) ?: return false
        val admin = NightzukuDeviceAdminReceiver.getComponentName(appCtx)
        return runCatching {
            dpm.setGlobalSetting(admin, Settings.Global.ADB_ENABLED, "1")
            true
        }.onFailure { t ->
            Log.w(AppConstants.TAG, "DeviceOwnerBridge.ensureUsbDebuggingEnabled failed", t)
        }.getOrDefault(false)
    }

    @JvmStatic
    fun setApplicationHidden(context: Context, packageName: String, hidden: Boolean): Boolean {
        if (!isDeviceOwner(context)) return false
        val appCtx = context.applicationContext ?: context
        val dpm = appCtx.getSystemService(DevicePolicyManager::class.java) ?: return false
        val admin = NightzukuDeviceAdminReceiver.getComponentName(appCtx)
        return runCatching {
            dpm.setApplicationHidden(admin, packageName, hidden)
        }.onFailure { t ->
            Log.w(AppConstants.TAG, "setApplicationHidden($packageName, $hidden) failed", t)
        }.getOrDefault(false)
    }

    @JvmStatic
    fun setPackagesSuspended(
        context: Context,
        packageNames: Array<String>,
        suspended: Boolean
    ): Array<String> {
        if (!isDeviceOwner(context)) return packageNames
        val appCtx = context.applicationContext ?: context
        val dpm = appCtx.getSystemService(DevicePolicyManager::class.java) ?: return packageNames
        val admin = NightzukuDeviceAdminReceiver.getComponentName(appCtx)
        return runCatching {
            dpm.setPackagesSuspended(admin, packageNames, suspended)
        }.onFailure { t ->
            Log.w(AppConstants.TAG, "setPackagesSuspended(suspended=$suspended) failed", t)
        }.getOrDefault(packageNames)
    }

    @JvmStatic
    fun setPermissionGrantState(
        context: Context,
        packageName: String,
        permission: String,
        grantState: Int
    ): Boolean {
        if (!isDeviceOwner(context)) return false
        val appCtx = context.applicationContext ?: context
        val dpm = appCtx.getSystemService(DevicePolicyManager::class.java) ?: return false
        val admin = NightzukuDeviceAdminReceiver.getComponentName(appCtx)
        return runCatching {
            dpm.setPermissionGrantState(admin, packageName, permission, grantState)
        }.onFailure { t ->
            Log.w(AppConstants.TAG, "setPermissionGrantState($packageName, $permission) failed", t)
        }.getOrDefault(false)
    }

    @JvmStatic
    fun setDelegatedScopes(
        context: Context,
        delegatePackage: String,
        scopes: List<String>
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || !isDeviceOwner(context)) {
            return false
        }
        val appCtx = context.applicationContext ?: context
        val dpm = appCtx.getSystemService(DevicePolicyManager::class.java) ?: return false
        val admin = NightzukuDeviceAdminReceiver.getComponentName(appCtx)
        return runCatching {
            dpm.setDelegatedScopes(admin, delegatePackage, scopes)
            true
        }.onFailure { t ->
            Log.w(AppConstants.TAG, "setDelegatedScopes($delegatePackage) failed", t)
        }.getOrDefault(false)
    }

    @RequiresApi(Build.VERSION_CODES.P)
    @JvmStatic
    fun clearApplicationUserData(
        context: Context,
        packageName: String,
        executor: Executor,
        listener: DevicePolicyManager.OnClearApplicationUserDataListener
    ): Boolean {
        if (!isDeviceOwner(context)) return false
        val appCtx = context.applicationContext ?: context
        val dpm = appCtx.getSystemService(DevicePolicyManager::class.java) ?: return false
        val admin = NightzukuDeviceAdminReceiver.getComponentName(appCtx)
        return runCatching {
            dpm.clearApplicationUserData(admin, packageName, executor, listener)
            true
        }.onFailure { t ->
            Log.w(AppConstants.TAG, "clearApplicationUserData($packageName) failed", t)
        }.getOrDefault(false)
    }
}
