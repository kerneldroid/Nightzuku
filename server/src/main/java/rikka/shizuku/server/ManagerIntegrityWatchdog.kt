package rikka.shizuku.server

import android.content.Context
import android.content.pm.PackageInfo
import android.os.Handler
import android.os.SystemClock
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kerneldroid.nightzuku.util.PackageSignatureVerifier
import kerneldroid.nightzuku.util.SmartLogEngine
import rikka.shizuku.nightdog.NightDog
import rikka.shizuku.server.util.Android17Compat
import rikka.shizuku.server.util.UsersCompat

/**
 * Coordinates manager cryptographic signature verification, in-place APK update handoff detection,
 * periodic package reconciliation, and NightDog watchdog lifecycle management.
 */
internal class ManagerIntegrityWatchdog(
    private val managerBaseline: PackageSignatureVerifier.Baseline,
    private val initialManagerSourceDir: String?,
    private val initialManagerLastUpdateTime: Long,
    private val mainHandler: Handler?,
    private val probeManager: () -> PackageSignatureVerifier.ProbeResult = ::defaultProbeManagerPackage,
    private val getManagerPackageInfo: () -> PackageInfo? = { ShizukuService.getManagerPackageInfo() },
    private val isFileReadable: (String) -> Boolean = { path -> File(path).canRead() },
    private val onExit: (Int) -> Unit = { code -> System.exit(code) },
    private val sleepFn: (Long) -> Unit = { ms -> Thread.sleep(ms) },
    private val gracePeriodMs: Long = MANAGER_ABSENT_GRACE_MS,
    private val reconcileIntervalMs: Long = RECONCILE_INTERVAL_MS,
    private val clockElapsedRealtimeMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val verificationCacheTtlMs: Long = SIGNATURE_CACHE_TTL_MS
) {

    private data class VerifiedCacheEntry(
        val sourceDir: String,
        val lastUpdateTime: Long,
        val verifiedAtElapsedMs: Long
    )

    private val packageReconcilerExecutor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "shizuku-pkg-reconciler").apply { isDaemon = true }
        }

    @Volatile
    private var packageReconcileTask: ScheduledFuture<*>? = null
    @Volatile
    private var userServiceReconcileTask: ScheduledFuture<*>? = null
    @Volatile
    private var userServiceReconcileDelayMs: Long = USER_SERVICE_RECONCILE_MIN_MS
    @Volatile
    private var userServiceReconcileCallback: (() -> Unit)? = null
    private val managerAbsentRecheckPending = AtomicBoolean(false)
    private val verifiedCache = AtomicReference<VerifiedCacheEntry?>(null)
    @Volatile
    private var heartbeatRunnable: Runnable? = null

    private fun updateVerifiedCache(pi: PackageInfo?) {
        val sourceDir = pi?.applicationInfo?.sourceDir ?: return
        verifiedCache.set(
            VerifiedCacheEntry(
                sourceDir = sourceDir,
                lastUpdateTime = pi.lastUpdateTime,
                verifiedAtElapsedMs = clockElapsedRealtimeMs()
            )
        )
    }

    /**
     * Detects an in-place manager APK update after cryptographic signer verification has succeeded.
     * Exits with [ServerConstants.MANAGER_APK_UPDATED] so the native starter supervisor can
     * seamlessly hand off to the newly installed APK and native libraries.
     */
    internal fun checkForManagerApkUpdate(packageInfo: PackageInfo? = getManagerPackageInfo()): Boolean {
        val prevDir = initialManagerSourceDir ?: return false
        val pi = packageInfo ?: return false
        val newDir = pi.applicationInfo?.sourceDir ?: return false
        if (isManagerApkUpdated(prevDir, initialManagerLastUpdateTime, newDir, pi.lastUpdateTime, isFileReadable(newDir))) {
            Service.LOGGER.i(
                "Manager APK updated (verified signer): %s -> %s; initiating seamless server handoff",
                prevDir,
                newDir
            )
            onExit(ServerConstants.MANAGER_APK_UPDATED)
            return true
        }
        return false
    }

    private fun scheduleManagerAbsentRecheck() {
        if (packageReconcilerExecutor.isShutdown) return
        if (!managerAbsentRecheckPending.compareAndSet(false, true)) return
        try {
            packageReconcilerExecutor.schedule({
                try {
                    when (val retryProbe = probeManager()) {
                        is PackageSignatureVerifier.ProbeResult.Present -> {
                            if (!managerBaseline.matches(retryProbe.snapshot)) {
                                verifiedCache.set(null)
                                Service.LOGGER.e("Manager package identity changed (appId/signer mismatch), terminating server")
                                onExit(ServerConstants.MANAGER_APP_NOT_FOUND)
                            } else {
                                val pi = getManagerPackageInfo()
                                if (!checkForManagerApkUpdate(pi)) {
                                    updateVerifiedCache(pi)
                                }
                            }
                        }
                        is PackageSignatureVerifier.ProbeResult.Absent -> {
                            verifiedCache.set(null)
                            Service.LOGGER.w(
                                "Manager app is still uninstalled in user %d after %dms grace period (%s), exiting...",
                                ManagerIdentity.userId,
                                gracePeriodMs,
                                retryProbe.reason
                            )
                            onExit(ServerConstants.MANAGER_APP_NOT_FOUND)
                        }
                        is PackageSignatureVerifier.ProbeResult.LookupError -> {
                            verifiedCache.set(null)
                            Service.LOGGER.w(retryProbe.cause, "Transient error re-probing manager package after grace period")
                        }
                    }
                } catch (t: Throwable) {
                    Service.LOGGER.w(t, "Manager absent grace-period re-check failed")
                } finally {
                    managerAbsentRecheckPending.set(false)
                }
            }, gracePeriodMs, TimeUnit.MILLISECONDS)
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
     * ([gracePeriodMs]) before terminating so normal in-place manager updates do not kill the server.
     */
    internal fun verifyManagerSignature(
        allowGraceRetry: Boolean = false,
        forceFresh: Boolean = false
    ): Boolean {
        if (!forceFresh) {
            val cached = verifiedCache.get()
            if (cached != null) {
                val elapsed = clockElapsedRealtimeMs() - cached.verifiedAtElapsedMs
                if (elapsed in 0L until verificationCacheTtlMs) {
                    val pi = getManagerPackageInfo()
                    val currentSourceDir = pi?.applicationInfo?.sourceDir
                    if (pi != null &&
                        currentSourceDir != null &&
                        currentSourceDir == cached.sourceDir &&
                        pi.lastUpdateTime == cached.lastUpdateTime
                    ) {
                        return true
                    }
                }
                verifiedCache.compareAndSet(cached, null)
            }
        } else {
            verifiedCache.set(null)
        }

        return when (val probe = probeManager()) {
            is PackageSignatureVerifier.ProbeResult.Present -> {
                if (managerBaseline.matches(probe.snapshot)) {
                    val pi = getManagerPackageInfo()
                    if (!checkForManagerApkUpdate(pi)) {
                        updateVerifiedCache(pi)
                    }
                    true
                } else {
                    verifiedCache.set(null)
                    Service.LOGGER.e("Manager package identity changed (appId/signer mismatch), terminating server")
                    onExit(ServerConstants.MANAGER_APP_NOT_FOUND)
                    false
                }
            }
            is PackageSignatureVerifier.ProbeResult.Absent -> {
                verifiedCache.set(null)
                if (allowGraceRetry) {
                    Service.LOGGER.w(
                        "Manager app appears absent in user %d (%s), re-verifying in %dms...",
                        ManagerIdentity.userId,
                        probe.reason,
                        gracePeriodMs
                    )
                    try {
                        sleepFn(gracePeriodMs)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return false
                    }
                    when (val retryProbe = probeManager()) {
                        is PackageSignatureVerifier.ProbeResult.Present -> {
                            if (managerBaseline.matches(retryProbe.snapshot)) {
                                val pi = getManagerPackageInfo()
                                if (!checkForManagerApkUpdate(pi)) {
                                    updateVerifiedCache(pi)
                                }
                                true
                            } else {
                                verifiedCache.set(null)
                                Service.LOGGER.e("Manager package identity changed (appId/signer mismatch), terminating server")
                                onExit(ServerConstants.MANAGER_APP_NOT_FOUND)
                                false
                            }
                        }
                        is PackageSignatureVerifier.ProbeResult.Absent -> {
                            verifiedCache.set(null)
                            Service.LOGGER.w(
                                "Manager app is still uninstalled in user %d after %dms grace period (%s), exiting...",
                                ManagerIdentity.userId,
                                gracePeriodMs,
                                retryProbe.reason
                            )
                            onExit(ServerConstants.MANAGER_APP_NOT_FOUND)
                            false
                        }
                        is PackageSignatureVerifier.ProbeResult.LookupError -> {
                            verifiedCache.set(null)
                            Service.LOGGER.w(retryProbe.cause, "Transient error re-probing manager package after grace period")
                            false
                        }
                    }
                } else {
                    Service.LOGGER.w(
                        "Manager app appears absent in user %d (%s), scheduling %dms grace-period re-check",
                        ManagerIdentity.userId,
                        probe.reason,
                        gracePeriodMs
                    )
                    scheduleManagerAbsentRecheck()
                    false
                }
            }
            is PackageSignatureVerifier.ProbeResult.LookupError -> {
                verifiedCache.set(null)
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
    internal fun startPackageReconciler(onReconcile: () -> Unit) {
        packageReconcileTask?.cancel(false)
        packageReconcileTask = packageReconcilerExecutor.scheduleWithFixedDelay(
            {
                try {
                    onReconcile()
                } catch (t: Throwable) {
                    Service.LOGGER.w(t, "Package reconciliation cycle failed")
                }
            },
            reconcileIntervalMs,
            reconcileIntervalMs,
            TimeUnit.MILLISECONDS
        )
    }

    @Synchronized
    internal fun startUserServiceReconciler(onReconcileUserServices: () -> Unit) {
        userServiceReconcileCallback = onReconcileUserServices
        userServiceReconcileDelayMs = USER_SERVICE_RECONCILE_MIN_MS
        scheduleNextUserServiceReconcileLocked(USER_SERVICE_RECONCILE_MIN_MS)
    }

    @Synchronized
    internal fun resetUserServiceBackoff() {
        val callback = userServiceReconcileCallback ?: return
        userServiceReconcileDelayMs = USER_SERVICE_RECONCILE_MIN_MS
        scheduleNextUserServiceReconcileLocked(USER_SERVICE_RECONCILE_MIN_MS, callback)
    }

    @Synchronized
    private fun scheduleNextUserServiceReconcileLocked(
        delayMs: Long,
        callback: (() -> Unit)? = userServiceReconcileCallback
    ) {
        if (callback == null || packageReconcilerExecutor.isShutdown) return
        userServiceReconcileTask?.cancel(false)
        userServiceReconcileTask = packageReconcilerExecutor.schedule(
            {
                try {
                    callback()
                } catch (t: Throwable) {
                    Service.LOGGER.w(t, "UserService reconciliation cycle failed")
                } finally {
                    synchronized(this@ManagerIntegrityWatchdog) {
                        val next = (userServiceReconcileDelayMs * 2L).coerceAtMost(USER_SERVICE_RECONCILE_MAX_MS)
                        userServiceReconcileDelayMs = next
                        if (userServiceReconcileCallback != null && !packageReconcilerExecutor.isShutdown) {
                            scheduleNextUserServiceReconcileLocked(next)
                        }
                    }
                }
            },
            delayMs,
            TimeUnit.MILLISECONDS
        )
    }

    @Synchronized
    internal fun applyNightDogState(
        enabled: Boolean,
        onActivityServiceRecovered: () -> Unit,
        onReconcileAndDispatch: () -> Unit
    ) {
        val handler = mainHandler ?: return
        if (enabled && heartbeatRunnable != null && NightDog.isStarted()) return
        heartbeatRunnable?.let { handler.removeCallbacks(it) }
        heartbeatRunnable = null

        if (enabled) {
            val heartbeat = object : Runnable {
                override fun run() {
                    if (heartbeatRunnable !== this || !NightDog.isStarted()) return
                    NightDog.beat()
                    handler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
                }
            }
            heartbeatRunnable = heartbeat
            if (!NightDog.isStarted()) {
                Service.LOGGER.i("Starting NightDog watchdog...")
                NightDog.start(
                    timeoutMs = NightDog.DEFAULT_TIMEOUT_MS,
                    pollIntervalMs = NightDog.DEFAULT_POLL_INTERVAL_MS,
                    listener = object : NightDog.Listener {
                        override fun onServiceRecovered(name: String) {
                            if (heartbeatRunnable !== heartbeat) return
                            Service.LOGGER.i("NightDog: system service '%s' recovered, refreshing bindings", name)
                            Android17Compat.invalidate(name)
                            if (name == Context.ACTIVITY_SERVICE) {
                                UsersCompat.invalidateActivityManager()
                            }
                            handler.post {
                                if (heartbeatRunnable !== heartbeat) return@post
                                if (name == Context.ACTIVITY_SERVICE) {
                                    onActivityServiceRecovered()
                                }
                                if (name == Context.ACTIVITY_SERVICE || name == "package" || name == Context.USER_SERVICE) {
                                    if (!packageReconcilerExecutor.isShutdown) {
                                        runCatching {
                                            packageReconcilerExecutor.execute {
                                                try {
                                                    if (heartbeatRunnable === heartbeat) onReconcileAndDispatch()
                                                } catch (t: Throwable) {
                                                    Service.LOGGER.w(t, "Post-recovery reconciliation failed")
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        override fun onFatalFault(reason: String) {
                            Service.LOGGER.e("NightDog detected fatal fault (%s), terminating server for recovery", reason)
                            // The normal error collector calls ActivityManager synchronously.
                            // On a stall, leave the snapshot for the next server to ingest.
                            SmartLogEngine.appendServerSnapshot(
                                SmartLogEngine.SmartLogSnapshot(
                                    source = "SERVER",
                                    category = "NIGHTDOG_FATAL_FAULT",
                                    severity = "ERROR",
                                    summary = "NightDog triggered server recovery ($reason)",
                                    details = "reason=$reason\n" +
                                        "boundServices=${NightDog.getBoundServiceNames().joinToString()}\n" +
                                        "totalRebinds=${NightDog.getTotalRebinds()}"
                                )
                            )
                        }
                    }
                )
                Service.LOGGER.i("NightDog watchdog started")
            }

            NightDog.beat()
            handler.postDelayed(heartbeat, HEARTBEAT_INTERVAL_MS)
        } else {
            if (NightDog.isStarted()) {
                NightDog.stop()
                Service.LOGGER.i("NightDog watchdog stopped")
            }
        }
    }

    @Synchronized
    internal fun shutdown() {
        verifiedCache.set(null)
        heartbeatRunnable?.let { mainHandler?.removeCallbacks(it) }
        heartbeatRunnable = null
        packageReconcileTask?.cancel(true)
        packageReconcileTask = null
        userServiceReconcileCallback = null
        userServiceReconcileTask?.cancel(true)
        userServiceReconcileTask = null
        packageReconcilerExecutor.shutdownNow()
        NightDog.stop()
    }

    companion object {
        internal const val HEARTBEAT_INTERVAL_MS = 5_000L
        internal const val RECONCILE_INTERVAL_MS = 15_000L
        internal const val USER_SERVICE_RECONCILE_MIN_MS = 15_000L
        internal const val USER_SERVICE_RECONCILE_MAX_MS = 300_000L
        internal const val MANAGER_ABSENT_GRACE_MS = 2_000L
        internal const val SIGNATURE_CACHE_TTL_MS = 10_000L

        internal fun isManagerApkUpdated(
            prevSourceDir: String?,
            prevLastUpdateTime: Long,
            newSourceDir: String?,
            newLastUpdateTime: Long,
            newApkReadable: Boolean
        ): Boolean {
            if (prevSourceDir == null || newSourceDir == null) return false
            val updated = newSourceDir != prevSourceDir || newLastUpdateTime != prevLastUpdateTime
            return updated && newApkReadable
        }

        private fun defaultProbeManagerPackage(): PackageSignatureVerifier.ProbeResult {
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
    }
}
