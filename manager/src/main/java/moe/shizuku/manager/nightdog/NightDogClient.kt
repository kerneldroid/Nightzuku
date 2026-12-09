package moe.shizuku.manager.nightdog

import android.content.Context
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.adb.AdbSettings
import moe.shizuku.manager.application
import moe.shizuku.manager.utils.Logger.LOGGER
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuApiConstants
import rikka.shizuku.server.ServerConstants
import java.util.concurrent.atomic.AtomicBoolean

import android.os.SystemClock
import com.topjohnwu.superuser.Shell
import kerneldroid.nightzuku.api.NightClient
import kotlinx.coroutines.delay
import moe.shizuku.manager.ShizukuSettings.LaunchMethod
import moe.shizuku.manager.receiver.AdbBootStartScheduler
import moe.shizuku.manager.service.DirectBootStartService
import moe.shizuku.manager.starter.Starter
import moe.shizuku.manager.utils.EnvironmentUtils
import java.util.concurrent.atomic.AtomicInteger

object NightDogClient {

    private const val KEY_NIGHTDOG_ENABLED = "nightdog_enabled"
    private const val KEY_NIGHTDOG_PENDING_SYNC = "nightdog_pending_sync"
    private const val NATIVE_BINDER_WAIT_MS = 3_000L
    private const val REVIVE_COOLDOWN_MS = 15_000L
    private const val MAX_CONSECUTIVE_REVIVES = 3

    data class ServerWatchdogStatus(
        val enabled: Boolean,
        val started: Boolean,
        val boundServicesCount: Int,
        val totalRebinds: Int,
        val beatCount: Long,
        val uptimeMs: Long,
        val boundServices: List<String>
    )

    private val initialized = AtomicBoolean(false)
    private val intentionalStop = AtomicBoolean(false)
    private val consecutiveRevives = AtomicInteger(0)
    @Volatile
    private var lastReviveAttemptMs = 0L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var appContext: Context? = null

    internal var startDirectBootForRevive: (Context, Int) -> Boolean = { context, launchMode ->
        DirectBootStartService.startManual(context, forceLaunchMode = launchMode)
    }

    internal var scheduleAdbJobForRevive: (Context, Int, Boolean) -> Boolean = { context, bootCount, manual ->
        AdbBootStartScheduler.schedule(context, bootCount = bootCount, manualControl = manual)
    }

    internal fun resetReviveHooksForTesting() {
        startDirectBootForRevive = { context, launchMode ->
            DirectBootStartService.startManual(context, forceLaunchMode = launchMode)
        }
        scheduleAdbJobForRevive = { context, bootCount, manual ->
            AdbBootStartScheduler.schedule(context, bootCount = bootCount, manualControl = manual)
        }
    }

    internal fun startAdbRevive(context: Context): Boolean {
        if (startDirectBootForRevive(context, LaunchMethod.ADB)) {
            return true
        }
        LOGGER.w("NightDogClient: DirectBootStartService.startManual refused; falling back to AdbBootStartScheduler")
        return scheduleAdbJobForRevive(context, -1, true)
    }

    private val _watchdogStatus = MutableStateFlow<ServerWatchdogStatus?>(null)
    val watchdogStatus: StateFlow<ServerWatchdogStatus?> = _watchdogStatus.asStateFlow()

    @JvmStatic
    fun markIntentionalStop() {
        intentionalStop.set(true)
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        intentionalStop.set(false)
        consecutiveRevives.set(0)
        syncWithServer()
        refreshWatchdogStatus()
        val ctx = resolveContext() ?: return@OnBinderReceivedListener
        scope.launch {
            // Wait for native NightClient wire to arrive so preProvisionForAutostart() and
            // disableWirelessAdb() do not race against legacy Shizuku wire delivery.
            waitForNativeBinder(NATIVE_BINDER_WAIT_MS)
            runCatching { AdbSettings.preProvisionForAutostart(ctx) }
            if (ShizukuSettings.isDisableWifiAdbAfterStartEnabled()) {
                // Wait for any active Wireless ADB tcpip:<port> switch to complete first.
                AdbSettings.awaitAdbStartSessionIdle(6_000L)
                runCatching { AdbSettings.disableWirelessAdb(ctx) }
            }
        }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        _watchdogStatus.value = null
        if (intentionalStop.getAndSet(false)) {
            return@OnBinderDeadListener
        }
        val ctx = resolveContext() ?: return@OnBinderDeadListener
        if (!isEnabled()) {
            return@OnBinderDeadListener
        }
        val now = SystemClock.elapsedRealtime()
        if (lastReviveAttemptMs > 0L && now - lastReviveAttemptMs < REVIVE_COOLDOWN_MS) {
            return@OnBinderDeadListener
        }
        if (consecutiveRevives.incrementAndGet() > MAX_CONSECUTIVE_REVIVES) {
            LOGGER.w("NightDogClient: max consecutive auto-revive attempts reached")
            return@OnBinderDeadListener
        }
        lastReviveAttemptMs = now
        scope.launch {
            delay(1_500L)
            if (Shizuku.pingBinder() || intentionalStop.get() || !isEnabled()) return@launch
            val mode = ShizukuSettings.resolveBootLaunchMethod(EnvironmentUtils.isRooted())
            LOGGER.i("NightDogClient: server died unexpectedly; attempting auto-revive (mode=%d)", mode)
            if (mode == LaunchMethod.ROOT && EnvironmentUtils.isRooted()) {
                runCatching {
                    if (Shell.getShell().isRoot) {
                        Shell.cmd(Starter.internalCommand).exec()
                    }
                }
            } else {
                startAdbRevive(ctx)
            }
        }
    }

    private suspend fun waitForNativeBinder(timeoutMs: Long): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (NightClient.pingBinder()) return true
            delay(150L)
        }
        return NightClient.pingBinder()
    }

    @JvmOverloads
    fun init(context: Context? = null) {
        if (context != null) {
            appContext = context.applicationContext
        }
        if (!initialized.compareAndSet(false, true)) return
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
    }

    private fun resolveContext(): Context? {
        return appContext ?: runCatching { application.applicationContext }.getOrNull()
    }

    fun isEnabled(): Boolean {
        val prefs = try {
            ShizukuSettings.getPreferences()
        } catch (_: Throwable) {
            null
        }
        val cached = prefs?.getBoolean(KEY_NIGHTDOG_ENABLED, false) ?: false
        val pendingSync = prefs?.getBoolean(KEY_NIGHTDOG_PENDING_SYNC, false) ?: false

        val binder = Shizuku.getBinder()
        if (binder == null || !binder.pingBinder()) {
            return cached
        }

        if (pendingSync && sendSetEnabledTransaction(binder, cached)) {
            prefs?.edit()?.putBoolean(KEY_NIGHTDOG_PENDING_SYNC, false)?.apply()
            refreshWatchdogStatus()
            return cached
        }

        val remoteEnabled = sendGetEnabledTransaction(binder) ?: return cached
        prefs?.edit()
            ?.putBoolean(KEY_NIGHTDOG_ENABLED, remoteEnabled)
            ?.putBoolean(KEY_NIGHTDOG_PENDING_SYNC, false)
            ?.apply()
        return remoteEnabled
    }

    fun setEnabled(enabled: Boolean): Boolean {
        val prefs = try {
            ShizukuSettings.getPreferences()
        } catch (_: Throwable) {
            null
        }

        val binder = Shizuku.getBinder()
        val appliedToServer = if (binder != null && binder.pingBinder()) {
            sendSetEnabledTransaction(binder, enabled)
        } else {
            false
        }

        prefs?.edit()
            ?.putBoolean(KEY_NIGHTDOG_ENABLED, enabled)
            ?.putBoolean(KEY_NIGHTDOG_PENDING_SYNC, !appliedToServer)
            ?.apply()

        refreshWatchdogStatus()
        return appliedToServer
    }

    fun syncWithServer() {
        val prefs = try {
            ShizukuSettings.getPreferences()
        } catch (_: Throwable) {
            return
        }
        val binder = Shizuku.getBinder()
        if (binder == null || !binder.pingBinder()) return

        val pendingSync = prefs.getBoolean(KEY_NIGHTDOG_PENDING_SYNC, false)
        if (pendingSync) {
            val desired = prefs.getBoolean(KEY_NIGHTDOG_ENABLED, false)
            if (sendSetEnabledTransaction(binder, desired)) {
                prefs.edit().putBoolean(KEY_NIGHTDOG_PENDING_SYNC, false).apply()
            }
        } else {
            val remoteEnabled = sendGetEnabledTransaction(binder) ?: return
            prefs.edit().putBoolean(KEY_NIGHTDOG_ENABLED, remoteEnabled).apply()
        }
    }

    fun refreshWatchdogStatus(): ServerWatchdogStatus? {
        val binder = Shizuku.getBinder()
        if (binder == null || !binder.pingBinder()) {
            _watchdogStatus.value = null
            return null
        }
        val status = sendGetStatusTransaction(binder)
        _watchdogStatus.value = status
        return status
    }

    private fun sendGetStatusTransaction(binder: IBinder): ServerWatchdogStatus? {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(ShizukuApiConstants.BINDER_DESCRIPTOR)
            val ok = binder.transact(ServerConstants.BINDER_TRANSACTION_getNightDogStatus, data, reply, 0)
            if (!ok) return null
            reply.readException()
            val bundle: Bundle = reply.readBundle(NightDogClient::class.java.classLoader) ?: return null
            ServerWatchdogStatus(
                enabled = bundle.getBoolean("enabled", false),
                started = bundle.getBoolean("started", false),
                boundServicesCount = bundle.getInt("boundServicesCount", 0),
                totalRebinds = bundle.getInt("totalRebinds", 0),
                beatCount = bundle.getLong("beatCount", 0L),
                uptimeMs = bundle.getLong("uptimeMs", 0L),
                boundServices = bundle.getStringArrayList("boundServices")?.toList().orEmpty()
            )
        } catch (t: Throwable) {
            LOGGER.w(t, "NightDogClient: getNightDogStatus failed")
            null
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun sendGetEnabledTransaction(binder: IBinder): Boolean? {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(ShizukuApiConstants.BINDER_DESCRIPTOR)
            val ok = binder.transact(ServerConstants.BINDER_TRANSACTION_getNightDogEnabled, data, reply, 0)
            if (!ok) return null
            reply.readException()
            reply.readInt() != 0
        } catch (t: Throwable) {
            LOGGER.w(t, "NightDogClient: getNightDogEnabled failed")
            null
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun sendSetEnabledTransaction(binder: IBinder, enabled: Boolean): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(ShizukuApiConstants.BINDER_DESCRIPTOR)
            data.writeInt(if (enabled) 1 else 0)
            val ok = binder.transact(ServerConstants.BINDER_TRANSACTION_setNightDogEnabled, data, reply, 0)
            if (!ok) return false
            reply.readException()
            true
        } catch (t: Throwable) {
            LOGGER.w(t, "NightDogClient: setNightDogEnabled(%s) failed", enabled.toString())
            false
        } finally {
            data.recycle()
            reply.recycle()
        }
    }
}
