package moe.shizuku.manager.control

import android.content.Context
import android.os.Bundle
import android.util.Log
import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import moe.shizuku.manager.AppConstants
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.ShizukuSettings.LaunchMethod
import moe.shizuku.manager.nightdog.NightDogClient
import moe.shizuku.manager.service.DirectBootStartService
import moe.shizuku.manager.starter.Starter
import moe.shizuku.manager.utils.EnvironmentUtils
import rikka.shizuku.Shizuku

interface ControlRuntime {
    fun isServerRunning(): Boolean
    fun getServerUid(): Int
    fun getServerVersion(): Int
    fun isRooted(): Boolean
    fun isNightDogEnabled(): Boolean
    fun setNightDogEnabled(enabled: Boolean): Boolean
    fun startServer(context: Context, mode: String): Boolean
    fun stopServer(pauseNightDog: Boolean): Boolean
    fun restartServer(context: Context, mode: String, pauseNightDog: Boolean): Boolean
}

object NightzukuControlRuntime : ControlRuntime {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun isServerRunning(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    override fun getServerUid(): Int = if (isServerRunning()) {
        runCatching { Shizuku.getUid() }.getOrDefault(-1)
    } else {
        -1
    }

    override fun getServerVersion(): Int = if (isServerRunning()) {
        runCatching { Shizuku.getVersion() }.getOrDefault(-1)
    } else {
        -1
    }

    override fun isRooted(): Boolean = runCatching { EnvironmentUtils.isRooted() }.getOrDefault(false)

    override fun isNightDogEnabled(): Boolean = runCatching { NightDogClient.isEnabled() }.getOrDefault(false)

    override fun setNightDogEnabled(enabled: Boolean): Boolean = runCatching {
        NightDogClient.setEnabled(enabled)
        true
    }.getOrDefault(false)

    override fun startServer(context: Context, mode: String): Boolean {
        val resolvedMode = when (ControlProtocol.normalizeMode(mode)) {
            ControlProtocol.MODE_ROOT -> LaunchMethod.ROOT
            ControlProtocol.MODE_ADB -> LaunchMethod.ADB
            else -> ShizukuSettings.resolveBootLaunchMethod(isRooted())
        }

        return if (resolvedMode == LaunchMethod.ROOT) {
            if (!isRooted()) return false
            scope.launch {
                runCatching {
                    if (!Shell.getShell().isRoot) {
                        Shell.getCachedShell()?.close()
                        return@launch
                    }
                    Shell.cmd(Starter.internalCommand).exec()
                }.onFailure {
                    Log.w(AppConstants.TAG, "Control start via root failed", it)
                }
            }
            true
        } else {
            DirectBootStartService.startManual(context, forceLaunchMode = LaunchMethod.ADB)
        }
    }

    override fun stopServer(pauseNightDog: Boolean): Boolean {
        if (!isServerRunning()) return false
        NightDogClient.markIntentionalStop()
        if (pauseNightDog && isNightDogEnabled()) {
            runCatching { NightDogClient.setEnabled(false) }
        }
        val appCtx = runCatching { moe.shizuku.manager.application.applicationContext }.getOrNull()
        moe.shizuku.manager.adb.AdbSettings.applyOnStopPolicy(appCtx)
        return runCatching {
            Shizuku.exit()
            true
        }.getOrDefault(false)
    }

    override fun restartServer(context: Context, mode: String, pauseNightDog: Boolean): Boolean {
        val appCtx = context.applicationContext ?: context
        val wasRunning = isServerRunning()
        if (wasRunning) {
            NightDogClient.markIntentionalStop()
            if (pauseNightDog && isNightDogEnabled()) {
                runCatching { NightDogClient.setEnabled(false) }
            }
            runCatching { Shizuku.exit() }
            scope.launch {
                delay(750L)
                startServer(appCtx, mode)
            }
            return true
        }
        return startServer(appCtx, mode)
    }
}

object ControlCommandExecutor {

    @Volatile
    private var runtimeOverride: ControlRuntime? = null

    fun setRuntimeForTesting(runtime: ControlRuntime?) {
        runtimeOverride = runtime
    }

    private fun runtime(): ControlRuntime = runtimeOverride ?: NightzukuControlRuntime

    fun execute(
        context: Context,
        config: ControlConfig,
        command: String,
        mode: String = ControlProtocol.MODE_AUTO,
        pauseNightDog: Boolean = true
    ): Bundle {
        val rt = runtime()
        val normalizedCmd = command.trim().lowercase()
        val normalizedMode = ControlProtocol.normalizeMode(mode)

        if (normalizedMode == ControlProtocol.MODE_ROOT && !config.allowRootModeOverride) {
            return buildStatusBundle(
                rt = rt,
                ok = false,
                code = ControlProtocol.CODE_ROOT_UNAVAILABLE,
                message = "Root mode override is disabled by policy",
                command = normalizedCmd
            )
        }

        return when (normalizedCmd) {
            ControlProtocol.CMD_STATUS -> buildStatusBundle(
                rt = rt,
                ok = true,
                code = ControlProtocol.CODE_OK,
                message = if (rt.isServerRunning()) "Server is running" else "Server is stopped",
                command = normalizedCmd
            )

            ControlProtocol.CMD_START -> {
                if (rt.isServerRunning()) {
                    buildStatusBundle(
                        rt = rt,
                        ok = true,
                        code = ControlProtocol.CODE_ALREADY_RUNNING,
                        message = "Server is already running",
                        command = normalizedCmd
                    )
                } else if (normalizedMode == ControlProtocol.MODE_ROOT && !rt.isRooted()) {
                    buildStatusBundle(
                        rt = rt,
                        ok = false,
                        code = ControlProtocol.CODE_ROOT_UNAVAILABLE,
                        message = "Root is not available on this device",
                        command = normalizedCmd
                    )
                } else {
                    val launched = rt.startServer(context, normalizedMode)
                    buildStatusBundle(
                        rt = rt,
                        ok = launched,
                        code = if (launched) ControlProtocol.CODE_STARTING else ControlProtocol.CODE_INTERNAL_ERROR,
                        message = if (launched) "Server start initiated ($normalizedMode)" else "Failed to initiate server start",
                        command = normalizedCmd
                    )
                }
            }

            ControlProtocol.CMD_STOP -> {
                if (!rt.isServerRunning()) {
                    buildStatusBundle(
                        rt = rt,
                        ok = true,
                        code = ControlProtocol.CODE_ALREADY_STOPPED,
                        message = "Server is already stopped",
                        command = normalizedCmd
                    )
                } else {
                    val stopped = rt.stopServer(pauseNightDog)
                    buildStatusBundle(
                        rt = rt,
                        ok = stopped,
                        code = if (stopped) ControlProtocol.CODE_OK else ControlProtocol.CODE_INTERNAL_ERROR,
                        message = if (stopped) "Stop signal sent to server" else "Failed to stop server",
                        command = normalizedCmd
                    )
                }
            }

            ControlProtocol.CMD_RESTART -> {
                if (normalizedMode == ControlProtocol.MODE_ROOT && !rt.isRooted()) {
                    buildStatusBundle(
                        rt = rt,
                        ok = false,
                        code = ControlProtocol.CODE_ROOT_UNAVAILABLE,
                        message = "Root is not available on this device",
                        command = normalizedCmd
                    )
                } else {
                    val launched = rt.restartServer(context, normalizedMode, pauseNightDog)
                    buildStatusBundle(
                        rt = rt,
                        ok = launched,
                        code = if (launched) ControlProtocol.CODE_STARTING else ControlProtocol.CODE_INTERNAL_ERROR,
                        message = if (launched) "Server restart initiated ($normalizedMode)" else "Failed to restart server",
                        command = normalizedCmd
                    )
                }
            }

            ControlProtocol.CMD_TOGGLE -> {
                if (rt.isServerRunning()) {
                    val stopped = rt.stopServer(pauseNightDog)
                    buildStatusBundle(
                        rt = rt,
                        ok = stopped,
                        code = if (stopped) ControlProtocol.CODE_OK else ControlProtocol.CODE_INTERNAL_ERROR,
                        message = if (stopped) "Server toggled off" else "Failed to stop server",
                        command = normalizedCmd
                    )
                } else {
                    if (normalizedMode == ControlProtocol.MODE_ROOT && !rt.isRooted()) {
                        buildStatusBundle(
                            rt = rt,
                            ok = false,
                            code = ControlProtocol.CODE_ROOT_UNAVAILABLE,
                            message = "Root is not available on this device",
                            command = normalizedCmd
                        )
                    } else {
                        val launched = rt.startServer(context, normalizedMode)
                        buildStatusBundle(
                            rt = rt,
                            ok = launched,
                            code = if (launched) ControlProtocol.CODE_STARTING else ControlProtocol.CODE_INTERNAL_ERROR,
                            message = if (launched) "Server toggled on ($normalizedMode)" else "Failed to start server",
                            command = normalizedCmd
                        )
                    }
                }
            }

            ControlProtocol.CMD_NIGHTDOG_ENABLE -> {
                val ok = rt.setNightDogEnabled(true)
                buildStatusBundle(
                    rt = rt,
                    ok = ok,
                    code = if (ok) ControlProtocol.CODE_OK else ControlProtocol.CODE_INTERNAL_ERROR,
                    message = if (ok) "NightDog watchdog enabled" else "Failed to enable NightDog",
                    command = normalizedCmd
                )
            }

            ControlProtocol.CMD_NIGHTDOG_DISABLE -> {
                val ok = rt.setNightDogEnabled(false)
                buildStatusBundle(
                    rt = rt,
                    ok = ok,
                    code = if (ok) ControlProtocol.CODE_OK else ControlProtocol.CODE_INTERNAL_ERROR,
                    message = if (ok) "NightDog watchdog disabled" else "Failed to disable NightDog",
                    command = normalizedCmd
                )
            }

            else -> ControlProtocol.errorBundle(
                code = ControlProtocol.CODE_INVALID_COMMAND,
                message = "Unknown command: $normalizedCmd",
                command = normalizedCmd
            )
        }
    }

    private fun buildStatusBundle(
        rt: ControlRuntime,
        ok: Boolean,
        code: String,
        message: String,
        command: String
    ): Bundle = Bundle().apply {
        putBoolean(ControlProtocol.RESP_OK, ok)
        putString(ControlProtocol.RESP_CODE, code)
        putString(ControlProtocol.RESP_MESSAGE, message)
        putString(ControlProtocol.RESP_COMMAND, command)
        putBoolean(ControlProtocol.RESP_RUNNING, rt.isServerRunning())
        putInt(ControlProtocol.RESP_UID, rt.getServerUid())
        putInt(ControlProtocol.RESP_VERSION, rt.getServerVersion())
        putBoolean(ControlProtocol.RESP_NIGHTDOG_ENABLED, rt.isNightDogEnabled())
        putLong(ControlProtocol.RESP_TIMESTAMP, System.currentTimeMillis() / 1000L)
    }
}
