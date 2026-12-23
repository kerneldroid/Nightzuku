package moe.shizuku.manager.nightdog

import moe.shizuku.manager.session.OfflineRestart
import android.content.Context
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.SystemClock
import com.topjohnwu.superuser.Shell
import java.util.concurrent.atomic.AtomicBoolean
import kerneldroid.nightzuku.api.NightClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.ShizukuSettings.LaunchMethod
import moe.shizuku.manager.adb.AdbSettings
import moe.shizuku.manager.application
import moe.shizuku.manager.receiver.AdbBootStartScheduler
import moe.shizuku.manager.service.DirectBootStartService
import moe.shizuku.manager.starter.Starter
import moe.shizuku.manager.utils.EnvironmentUtils
import moe.shizuku.manager.utils.Logger.LOGGER
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuApiConstants
import rikka.shizuku.server.ServerConstants

object NightDogClient {

    private const val KEY_NIGHTDOG_ENABLED = "nightdog_enabled"
    private const val KEY_NIGHTDOG_PENDING_SYNC = "nightdog_pending_sync"
    private const val NATIVE_BINDER_WAIT_MS = 3_000L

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
    private val revive = RevivePolicy()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile
    private var appContext: Context? = null

    internal var startDirectBootForRevive: (Context, Long) -> Boolean = ::startService
    internal var scheduleAdbJobForRevive: (Context, Long) -> Boolean = ::scheduleJob

    private fun startService(context: Context, ticket: Long) =
        DirectBootStartService.start(context, manualControl = true, forceLaunchMode = LaunchMethod.ADB, reviveId = ticket)

    private fun scheduleJob(context: Context, ticket: Long) =
        AdbBootStartScheduler.schedule(context, bootCount = -1, manualControl = true, reviveId = ticket)

    internal fun resetReviveHooksForTesting() {
        startDirectBootForRevive = ::startService
        scheduleAdbJobForRevive = ::scheduleJob
    }

    internal fun startAdbRevive(context: Context, ticket: Long): Boolean =
        startDirectBootForRevive(context, ticket) || scheduleAdbJobForRevive(context, ticket)

    // The native and legacy endpoints can arrive in either order after a restart.
    private fun serverAlive() = Shizuku.pingBinder() || NightClient.pingBinder()

    internal fun canRevive(id: Long): Boolean =
        !OfflineRestart.state.value.active && revive.isCurrent(id) && cachedEnabled() && !serverAlive() && revive.isCurrent(id)

    private fun cachedEnabled() = runCatching {
        ShizukuSettings.getPreferences().getBoolean(KEY_NIGHTDOG_ENABLED, false)
    }.getOrDefault(false)

    private val _watchdogStatus = MutableStateFlow<ServerWatchdogStatus?>(null)
    val watchdogStatus: StateFlow<ServerWatchdogStatus?> = _watchdogStatus.asStateFlow()

    private val _enabledState = MutableStateFlow(cachedEnabled())
    val enabledState: StateFlow<Boolean> = _enabledState.asStateFlow()

    @JvmStatic
    fun isEnabledCached(): Boolean = cachedEnabled().also { _enabledState.value = it }

    @JvmStatic
    fun markIntentionalStop() {
        revive.cancel()
    }

    internal fun restoreAfterFailedStop(server: IBinder) {
        if (server === Shizuku.getBinder() && server.pingBinder()) {
            revive.connected(SystemClock.elapsedRealtime())
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        OfflineRestart.connected()
        revive.connected(SystemClock.elapsedRealtime())
        val ctx = resolveContext() ?: return@OnBinderReceivedListener
        scope.launch {
            syncWithServer()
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
        if (OfflineRestart.state.value.active) return@OnBinderDeadListener
        val ticket = revive.died(SystemClock.elapsedRealtime()) ?: return@OnBinderDeadListener
        val ctx = resolveContext() ?: return@OnBinderDeadListener
        if (!cachedEnabled()) return@OnBinderDeadListener
        scope.launch {
            delay(ticket.delayMs)
            if (serverAlive() || !cachedEnabled()) return@launch
            if (!revive.claim(ticket, SystemClock.elapsedRealtime())) return@launch
            try {
                val mode = ShizukuSettings.resolveBootLaunchMethod(EnvironmentUtils.isRooted())
                if (!canRevive(ticket.id)) return@launch
                LOGGER.i("NightDogClient: no Binder after native grace period, attempting recovery (mode=%d)", mode)
                if (mode == LaunchMethod.ROOT) {
                    if (Shell.getShell().isRoot && canRevive(ticket.id)) {
                        Shell.cmd(Starter.internalCommand).exec()
                    }
                } else if (!startAdbRevive(ctx, ticket.id)) {
                    LOGGER.w("NightDogClient: ADB recovery was not scheduled")
                }
            } catch (e: Exception) {
                LOGGER.w(e, "NightDogClient: recovery failed")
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

    @Synchronized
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
            _enabledState.value = cached
            return cached
        }

        if (pendingSync) {
            if (!sendSetEnabledTransaction(binder, cached) || Shizuku.getBinder() !== binder) {
                _enabledState.value = cached
                return cached
            }
            prefs?.edit()?.putBoolean(KEY_NIGHTDOG_PENDING_SYNC, false)?.apply()
            _enabledState.value = cached
            return cached
        }

        val remoteEnabled = sendGetEnabledTransaction(binder) ?: run {
            _enabledState.value = cached
            return cached
        }
        if (Shizuku.getBinder() !== binder) return cached
        prefs?.edit()
            ?.putBoolean(KEY_NIGHTDOG_ENABLED, remoteEnabled)
            ?.putBoolean(KEY_NIGHTDOG_PENDING_SYNC, false)
            ?.apply()
        _enabledState.value = remoteEnabled
        return remoteEnabled
    }

    @Synchronized
    fun setEnabled(enabled: Boolean): Boolean {
        _enabledState.value = enabled
        if (!enabled) {
            revive.cancel()
        } else if (Shizuku.pingBinder()) {
            revive.connected(SystemClock.elapsedRealtime())
        }
        val prefs = try {
            ShizukuSettings.getPreferences()
        } catch (_: Throwable) {
            null
        }

        val binder = Shizuku.getBinder()
        val appliedToServer = if (binder != null && binder.pingBinder()) {
            sendSetEnabledTransaction(binder, enabled) && Shizuku.getBinder() === binder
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
        isEnabled() // Push a pending local toggle or update the cache from the new server.
        refreshWatchdogStatus()
    }

    fun refreshWatchdogStatus(): ServerWatchdogStatus? {
        val binder = Shizuku.getBinder()
        if (binder == null || !binder.pingBinder()) {
            _watchdogStatus.value = null
            return null
        }
        val status = sendGetStatusTransaction(binder)
        if (Shizuku.getBinder() !== binder) return null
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
