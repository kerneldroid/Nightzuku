package moe.shizuku.manager.receiver

import moe.shizuku.manager.session.OfflineRestart
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PersistableBundle
import android.provider.Settings
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import moe.shizuku.manager.AppConstants
import moe.shizuku.manager.MainActivity
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.adb.AdbClient
import moe.shizuku.manager.adb.AdbKey
import moe.shizuku.manager.adb.AdbMdns
import moe.shizuku.manager.adb.AdbPortHistory
import moe.shizuku.manager.adb.AdbPortScanner
import moe.shizuku.manager.adb.AdbSettings
import moe.shizuku.manager.adb.PreferenceAdbKeyStore
import moe.shizuku.manager.nightdog.NightDogClient
import moe.shizuku.manager.starter.Starter
import moe.shizuku.manager.utils.EnvironmentUtils
import rikka.shizuku.Shizuku

/**
 * Schedules wireless ADB boot startup via Android's `JobScheduler` instead of blocking inside
 * `BootCompleteReceiver.goAsync()`.
 *
 * Advantages over the legacy BroadcastReceiver flow:
 * - Waits for an unmetered network (Wi-Fi or Ethernet) via OS network constraints instead of
 *   racing DHCP / network readiness.
 * - Eliminates the 10-second BroadcastReceiver ANR ceiling with a configurable discovery window.
 * - Uses OS-managed exponential backoff retries without persisting stale boot-count extras across
 *   subsequent reboots.
 * - Supports direct `adb tcpip` startup when `service.adb.tcp.port` / `persist.adb.tcp.port` is set.
 * - Waits for `ACTION_USER_PRESENT` on Android 11–16 when the keyguard is locked so the system
 *   does not reset `adb_wifi_enabled` to `0` mid-discovery.
 * - Supports Android 17+ native ADB Wi-Fi 2.0 zero-touch startup without gating on redacted
 *   `Settings.Global.getInt("adb_wifi_enabled")` reads.
 */
object AdbBootStartScheduler {

    const val JOB_ID_ADB_BOOT_START = 4210
    internal const val EXTRA_REVIVE_ID = "nightdog_revive_id"
    internal const val EXTRA_BOOT_COUNT = "boot_count"
    internal const val EXTRA_MANUAL_CONTROL = "manual_control"
    private const val BACKOFF_INITIAL_MS = 15_000L

    @JvmStatic
    @JvmOverloads
    fun schedule(
        context: Context,
        bootCount: Int,
        manualControl: Boolean = false,
        minLatencyMs: Long = 0L,
        reviveId: Long? = null
    ): Boolean {
        val hasTcpPort = EnvironmentUtils.getAdbTcpPort() in 1..65535
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R && !hasTcpPort) {
            return false
        }
        val appCtx = context.applicationContext ?: context
        val scheduler = appCtx.getSystemService(JobScheduler::class.java) ?: return false

        val extras = PersistableBundle().apply {
            reviveId?.let { putLong(EXTRA_REVIVE_ID, it) }
            putInt(EXTRA_BOOT_COUNT, bootCount)
            putInt(EXTRA_MANUAL_CONTROL, if (manualControl) 1 else 0)
        }

        val builder = JobInfo.Builder(
            JOB_ID_ADB_BOOT_START,
            ComponentName(appCtx, AdbBootStartJobService::class.java)
        )
            .setExtras(extras)
            .setBackoffCriteria(BACKOFF_INITIAL_MS, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
            .setRequiredNetworkType(
                if (hasTcpPort) {
                    // Direct loopback adb tcpip startup (127.0.0.1:$tcpPort) does not require a network.
                    JobInfo.NETWORK_TYPE_NONE
                } else {
                    // Unmetered covers both Wi-Fi and Ethernet (Android TV) and ensures IP/DHCP readiness.
                    JobInfo.NETWORK_TYPE_UNMETERED
                }
            )
        if (minLatencyMs > 0L) {
            builder.setMinimumLatency(minLatencyMs)
        }

        val result = runCatching {
            scheduler.schedule(builder.build())
        }.onFailure { t ->
            Log.e(
                AppConstants.TAG,
                "Failed to schedule AdbBootStartJobService (bootCount=$bootCount, manual=$manualControl, minLatencyMs=$minLatencyMs)",
                t
            )
        }.getOrDefault(JobScheduler.RESULT_FAILURE)

        Log.d(
            AppConstants.TAG,
            "Scheduled AdbBootStartJobService (bootCount=$bootCount, manual=$manualControl, minLatencyMs=$minLatencyMs, result=$result)"
        )
        return result == JobScheduler.RESULT_SUCCESS
    }

    @JvmStatic
    fun cancel(context: Context) {
        val appCtx = context.applicationContext ?: context
        appCtx.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID_ADB_BOOT_START)
    }
}

class AdbBootStartJobService : JobService() {

    private enum class Outcome {
        DONE,
        RETRY
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeJob: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R && EnvironmentUtils.getAdbTcpPort() <= 0) {
            return false
        }

        val bootCount = params.extras.getInt(AdbBootStartScheduler.EXTRA_BOOT_COUNT, -1)
        val manualControl = params.extras.getInt(AdbBootStartScheduler.EXTRA_MANUAL_CONTROL, 0) == 1
        val reviveId = params.extras.run {
            if (containsKey(AdbBootStartScheduler.EXTRA_REVIVE_ID)) getLong(AdbBootStartScheduler.EXTRA_REVIVE_ID) else null
        }
        activeJob?.cancel()
        activeJob = scope.launch {
            val outcome = try {
                if (reviveId != null && !NightDogClient.canRevive(reviveId)) Outcome.DONE
                else executeAdbStart(bootCount, manualControl, reviveId)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w(AppConstants.TAG, "AdbBootStartJobService failed unexpectedly", t)
                Outcome.RETRY
            }
            jobFinished(params, reviveId == null && outcome == Outcome.RETRY)
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        activeJob?.cancel()
        activeJob = null
        // Reschedule if the network dropped or the system preempted the job before completion.
        return !params.extras.containsKey(AdbBootStartScheduler.EXTRA_REVIVE_ID) && !Shizuku.pingBinder()
    }

    override fun onDestroy() {
        super.onDestroy()
        activeJob?.cancel()
        activeJob = null
        scope.cancel()
    }

    private suspend fun executeAdbStart(bootCount: Int, manualControl: Boolean, reviveId: Long?): Outcome {
        if (OfflineRestart.state.value.active) return Outcome.DONE
        if (Shizuku.pingBinder()) {
            if (!manualControl) markBootHandled(bootCount)
            clearFallbackNotification()
            return Outcome.DONE
        }
        if (!manualControl && bootCount != -1 && ShizukuSettings.getLastHandledBootCount() == bootCount) {
            return Outcome.DONE
        }
        if (!manualControl && !ShizukuSettings.isStartOnBootEnabled()) {
            return Outcome.DONE
        }

        // Prefer direct TCP connection when `adb tcpip` is active (no TLS or mDNS required).
        val tcpPort = EnvironmentUtils.getAdbTcpPort()
        if (tcpPort in 1..65535) {
            when (connectAndStartServer("127.0.0.1", tcpPort, requireTls = false, reviveId = reviveId)) {
                ConnectResult.STARTED -> {
                    markBootHandled(bootCount)
                    clearFallbackNotification()
                    Log.i(AppConstants.TAG, "Nightzuku server started via ADB TCP on boot (127.0.0.1:$tcpPort)")
                    return Outcome.DONE
                }
                ConnectResult.ABORTED -> {
                    Log.i(AppConstants.TAG, "Direct ADB TCP boot start aborted before running starter (127.0.0.1:$tcpPort)")
                    return Outcome.DONE
                }
                ConnectResult.FAILED -> {
                    Log.w(AppConstants.TAG, "Direct ADB TCP boot start on port $tcpPort failed")
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                        return handleAttemptFailure(bootCount, "ADB TCP boot start on port $tcpPort failed")
                    }
                }
            }
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return Outcome.DONE
        }

        val hasLocalNetPerm = AdbMdns.hasLocalNetworkPermission(this)
        val discoveryTimeoutMs = ShizukuSettings.getBootDiscoveryTimeoutSeconds() * 1000L
        val prepare = AdbSettings.prepareWirelessAdbForBoot(this)
        if (prepare == AdbSettings.BootPrepareResult.UNAVAILABLE) {
            Log.w(
                AppConstants.TAG,
                "Wireless ADB settings could not be enabled automatically; running bounded discovery probe"
            )
            val probeTimeoutMs = minOf(discoveryTimeoutMs, UNAVAILABLE_MDNS_PROBE_TIMEOUT_MS)
            val probedEndpoint = discoverLocalAdbEndpoint(probeTimeoutMs, enableMdns = hasLocalNetPerm)
            if (probedEndpoint == null) {
                if (!hasLocalNetPerm) {
                    showLocalNetworkPermissionNotification()
                } else if (ShizukuSettings.isBootFallbackNotificationEnabled()) {
                    showManualWirelessToggleNotification()
                }
                return Outcome.DONE
            }
            val (host, port) = probedEndpoint
            AdbPortHistory.record(this, port)
            val result = connectAndStartServer(host, port, requireTls = true, reviveId = reviveId)
            return when (result) {
                ConnectResult.STARTED -> {
                    markBootHandled(bootCount)
                    clearFallbackNotification()
                    Log.i(AppConstants.TAG, "Nightzuku server started via wireless ADB on boot ($host:$port)")
                    Outcome.DONE
                }
                ConnectResult.ABORTED -> {
                    Log.i(AppConstants.TAG, "Wireless ADB boot start aborted before running starter ($host:$port)")
                    Outcome.DONE
                }
                ConnectResult.FAILED -> {
                    handleAttemptFailure(bootCount, "ADB starter command did not bring up binder")
                }
            }
        }

        val endpoint = discoverLocalAdbEndpoint(discoveryTimeoutMs, enableMdns = hasLocalNetPerm)
        if (endpoint == null) {
            if (!hasLocalNetPerm) {
                Log.w(AppConstants.TAG, "ACCESS_LOCAL_NETWORK not granted and loopback scan found no ADB port")
                showLocalNetworkPermissionNotification()
                return Outcome.DONE
            }
            if (prepare == AdbSettings.BootPrepareResult.ENABLED &&
                !AdbSettings.isWirelessAdbEnabled(contentResolver)
            ) {
                return handleAttemptFailure(
                    bootCount,
                    "AdbService reset adb_wifi_enabled during discovery"
                )
            }
            return handleAttemptFailure(bootCount, "Wireless ADB discovery timed out")
        }

        val (host, port) = endpoint
        AdbPortHistory.record(this, port)
        val result = connectAndStartServer(host, port, requireTls = true, reviveId = reviveId)

        return when (result) {
            ConnectResult.STARTED -> {
                markBootHandled(bootCount)
                clearFallbackNotification()
                Log.i(AppConstants.TAG, "Nightzuku server started via wireless ADB on boot ($host:$port)")
                Outcome.DONE
            }
            ConnectResult.ABORTED -> {
                Log.i(AppConstants.TAG, "Wireless ADB boot start aborted before running starter ($host:$port)")
                Outcome.DONE
            }
            ConnectResult.FAILED -> {
                handleAttemptFailure(bootCount, "ADB starter command did not bring up binder")
            }
        }
    }

    private enum class ConnectResult {
        STARTED,
        ABORTED,
        FAILED
    }

    private suspend fun connectAndStartServer(
        host: String,
        port: Int,
        requireTls: Boolean,
        reviveId: Long?
    ): ConnectResult {
        return try {
            val keystore = PreferenceAdbKeyStore(ShizukuSettings.getPreferences())
            val key = AdbKey(keystore, "shizuku")
            AdbSettings.beginAdbStartSession()
            try {
                var tcpPortAfterSwitch: Int? = null
                var needsFreshTlsConnect = false

                AdbClient(host, port, key, requireTls = requireTls).use { client ->
                    val cancelHandle = coroutineContext.job.invokeOnCompletion { cause ->
                        if (cause != null) {
                            runCatching { client.close() }
                        }
                    }
                    try {
                        client.connect()
                        if (OfflineRestart.state.value.active) return ConnectResult.ABORTED
                        if (reviveId != null && !NightDogClient.canRevive(reviveId)) return ConnectResult.ABORTED
                        if (requireTls && ShizukuSettings.isAdbTcpModeEnabled()) {
                            val targetPort = ShizukuSettings.getAdbTcpPort()
                            val switchResult = moe.shizuku.manager.adb.AdbTcpSwitch.switchBeforeStart(
                                client = client,
                                currentPort = port,
                                targetPort = targetPort
                            )
                            tcpPortAfterSwitch = switchResult.readyTcpPort
                            needsFreshTlsConnect = switchResult.restartedAdbd && switchResult.readyTcpPort == null
                            if (!switchResult.restartedAdbd && switchResult.readyTcpPort == null) {
                                client.shellCommand(Starter.internalCommand, null)
                                return@use
                            }
                        } else {
                            client.shellCommand(Starter.internalCommand, null)
                            return@use
                        }
                    } finally {
                        cancelHandle.dispose()
                    }
                }

                val targetTcp = tcpPortAfterSwitch
                if (targetTcp != null) {
                    AdbClient(AdbPortScanner.LOOPBACK_IP, targetTcp, key, requireTls = false).use { tcpClient ->
                        val cancelHandle = coroutineContext.job.invokeOnCompletion { cause ->
                            if (cause != null) {
                                runCatching { tcpClient.close() }
                            }
                        }
                        try {
                            tcpClient.connect()
                            if (OfflineRestart.state.value.active) return ConnectResult.ABORTED
                            if (reviveId != null && !NightDogClient.canRevive(reviveId)) return ConnectResult.ABORTED
                            tcpClient.shellCommand(Starter.internalCommand, null)
                        } finally {
                            cancelHandle.dispose()
                        }
                    }
                } else if (needsFreshTlsConnect) {
                    AdbClient(host, port, key, requireTls = requireTls).use { fallbackClient ->
                        val cancelHandle = coroutineContext.job.invokeOnCompletion { cause ->
                            if (cause != null) {
                                runCatching { fallbackClient.close() }
                            }
                        }
                        try {
                            fallbackClient.connect()
                            if (OfflineRestart.state.value.active) return ConnectResult.ABORTED
                            if (reviveId != null && !NightDogClient.canRevive(reviveId)) return ConnectResult.ABORTED
                            fallbackClient.shellCommand(Starter.internalCommand, null)
                        } finally {
                            cancelHandle.dispose()
                        }
                    }
                }
            } finally {
                AdbSettings.endAdbStartSession()
            }
            if (waitForServerBinder(BINDER_WAIT_TIMEOUT_MS)) ConnectResult.STARTED else ConnectResult.FAILED
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.w(AppConstants.TAG, "ADB boot start connection to $host:$port failed", e)
            ConnectResult.FAILED
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun discoverLocalAdbEndpoint(
        timeoutMs: Long,
        enableMdns: Boolean = true,
    ): Pair<String, Int>? {
        val discovered = CompletableDeferred<Pair<String, Int>>()
        val scanner = AdbPortScanner(
            log = { Log.d(AppConstants.TAG, it) },
            order = AdbPortScanner.buildOrder(AdbPortHistory.load(this)),
            requireTlsOnly = true,
            initialDelayMs = if (enableMdns) 400L else 0L
        ) { port ->
            discovered.complete(AdbPortScanner.LOOPBACK_IP to port)
        }
        val adbMdns = if (enableMdns) {
            AdbMdns(this, AdbMdns.TLS_CONNECT) { (host, port) ->
                if (port in 1..65535 && host.isNotEmpty()) {
                    discovered.complete(host to port)
                }
            }
        } else {
            null
        }
        scanner.start()
        adbMdns?.start()
        return try {
            withTimeoutOrNull(timeoutMs) { discovered.await() }
        } finally {
            scanner.stop()
            adbMdns?.stop()
        }
    }

    private suspend fun waitForServerBinder(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (Shizuku.pingBinder()) {
                return true
            }
            delay(250L)
        }
        return Shizuku.pingBinder()
    }

    private fun handleAttemptFailure(bootCount: Int, reason: String): Outcome {
        val maxRetries = ShizukuSettings.getBootMaxRetries()
        val attempts = incrementAttemptCount(bootCount)
        if (attempts < maxRetries) {
            Log.w(AppConstants.TAG, "ADB boot start attempt $attempts/$maxRetries failed: $reason")
            return Outcome.RETRY
        }
        Log.w(AppConstants.TAG, "ADB boot start exhausted $maxRetries retries: $reason")
        if (ShizukuSettings.isBootFallbackNotificationEnabled()) {
            showManualWirelessToggleNotification()
        }
        return Outcome.DONE
    }

    private fun incrementAttemptCount(bootCount: Int): Int {
        val prefs = ShizukuSettings.getPreferences()
        val storedBoot = prefs.getInt(PREF_RETRY_BOOT_COUNT, Int.MIN_VALUE)
        val next = if (storedBoot == bootCount) {
            prefs.getInt(PREF_RETRY_ATTEMPTS, 0) + 1
        } else {
            1
        }
        prefs.edit()
            .putInt(PREF_RETRY_BOOT_COUNT, bootCount)
            .putInt(PREF_RETRY_ATTEMPTS, next)
            .apply()
        return next
    }

    private fun markBootHandled(bootCount: Int) {
        if (bootCount != -1) {
            ShizukuSettings.setLastHandledBootCount(bootCount)
        }
        ShizukuSettings.getPreferences().edit()
            .remove(PREF_RETRY_BOOT_COUNT)
            .remove(PREF_RETRY_ATTEMPTS)
            .apply()
    }

    private fun ensureNotificationChannel(nm: NotificationManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_service_status),
                NotificationManager.IMPORTANCE_DEFAULT
            )
            nm.createNotificationChannel(channel)
        }
    }

    private fun showLocalNetworkPermissionNotification() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        ensureNotificationChannel(nm)
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            NOTIFICATION_ID_BOOT_FALLBACK,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_system_icon)
            .setContentTitle(getString(R.string.boot_adb_local_network_title))
            .setContentText(getString(R.string.boot_adb_local_network_message))
            .setStyle(NotificationCompat.BigTextStyle().bigText(getString(R.string.boot_adb_local_network_message)))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify(NOTIFICATION_ID_BOOT_FALLBACK, notification) }
    }

    private fun showManualWirelessToggleNotification() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        ensureNotificationChannel(nm)
        val intent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            putExtra(":settings:fragment_args_key", "toggle_adb_wireless")
        }
        val pi = PendingIntent.getActivity(
            this,
            NOTIFICATION_ID_BOOT_FALLBACK,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_system_icon)
            .setContentTitle(getString(R.string.boot_adb_manual_toggle_title))
            .setContentText(getString(R.string.boot_adb_manual_toggle_message))
            .setStyle(NotificationCompat.BigTextStyle().bigText(getString(R.string.boot_adb_manual_toggle_message)))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify(NOTIFICATION_ID_BOOT_FALLBACK, notification) }
    }

    private fun clearFallbackNotification() {
        getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID_BOOT_FALLBACK)
    }

    companion object {
        private const val BINDER_WAIT_TIMEOUT_MS = 5_000L
        private const val UNAVAILABLE_MDNS_PROBE_TIMEOUT_MS = 8_000L
        private const val CHANNEL_ID = "adb_boot_start_status"
        private const val NOTIFICATION_ID_BOOT_FALLBACK = 4211
        private const val PREF_RETRY_BOOT_COUNT = "adb_boot_retry_boot_count"
        private const val PREF_RETRY_ATTEMPTS = "adb_boot_retry_attempts"
    }
}
