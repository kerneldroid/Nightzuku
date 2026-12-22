package moe.shizuku.manager.session

import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.content.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.nightdog.NightDogClient
import moe.shizuku.manager.utils.SmartLogManager
import rikka.shizuku.Shizuku

/** Process-scoped by design. Losing the manager closes the last command writer. */
internal object OfflineRestart {
    private const val KEY = "offline_restart_mode"
    private const val TAG = "OfflineRestart"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val current = MutableStateFlow(SessionState())
    val state = current.asStateFlow()
    private var channel: SupervisorChannel? = null

    fun initialize() {
        val value = ShizukuSettings.getPreferences().getString(KEY, null)
        current.value = SessionState(OfflineMode.restore(value))
    }

    @Synchronized
    fun configure(mode: OfflineMode) {
        if (mode == current.value.mode) return
        ShizukuSettings.getPreferences().edit { putString(KEY, mode.name) }
        end()
        current.value = SessionState(mode)
    }

    @Synchronized
    fun request(standby: Boolean): Boolean {
        val snapshot = current.value
        if (!snapshot.canRequest(standby)) return false
        val server = Shizuku.getBinder() ?: run {
            finish(SessionPhase.FAILED)
            return false
        }
        val mode = if (standby) snapshot.mode else OfflineMode.RESTART
        val operation = snapshot.copy(phase = SessionPhase.STOPPING)
        current.value = operation
        scope.launch { transition(server, mode, operation) }
        return true
    }

    // References, rather than equal state values, distinguish canceled and repeated requests.
    private suspend fun transition(server: IBinder, mode: OfflineMode, operation: SessionState) {
        var owned: SupervisorChannel? = null
        try {
            check(Shizuku.getUid() == 2000)
            val pipe = SupervisorChannel.prepare(server)
            owned = pipe
            synchronized(this) {
                if (current.value !== operation) return
                check(server === Shizuku.getBinder()) { "Server changed before commit" }
                channel = pipe
                NightDogClient.markIntentionalStop()
                pipe.commit(mode)
            }
            check(pipe.next(15_000) == 'P'.code)
            synchronized(this) {
                if (channel !== pipe) return
                if (mode.allowsStandby) {
                    val deadline = if (mode.minutes == 0) null else SystemClock.elapsedRealtime() + mode.minutes * 60_000L
                    current.value = current.value.copy(phase = SessionPhase.STANDBY, deadline = deadline)
                } else {
                    sendResume(pipe)
                }
            }
            // One blocking read, including during standby. End, expiry or parent death causes EOF.
            val event = pipe.next(-1)
            synchronized(this) {
                if (channel !== pipe) return
                if (event == -1 && current.value.phase == SessionPhase.STANDBY) {
                    finish(SessionPhase.EXPIRED)
                    return
                }
                check(event == 'R'.code && current.value.phase == SessionPhase.STARTING)
            }
            check(awaitReplacement(server)) { "Replacement server did not publish a new Binder" }
            synchronized(this) {
                if (channel === pipe) finish(SessionPhase.IDLE)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Offline session failed", e)
            SmartLogManager.recordManagerError("OFFLINE_RESTART", "Offline session failed", e)
            synchronized(this) {
                if (current.value === operation || (owned != null && channel === owned)) {
                    finish(SessionPhase.FAILED)
                    NightDogClient.restoreAfterFailedStop(server)
                }
            }
        } finally {
            runCatching { owned?.close() }
        }
    }

    private suspend fun awaitReplacement(old: IBinder): Boolean = withTimeoutOrNull(20_000L) {
        while (true) {
            val next = Shizuku.getBinder()
            if (next != null && next !== old && next.pingBinder() &&
                runCatching { Shizuku.getUid() }.getOrNull() == 2000
            ) break
            delay(150)
        }
        true
    } ?: false

    private fun sendResume(pipe: SupervisorChannel) {
        pipe.send('R')
        current.value = current.value.copy(phase = SessionPhase.STARTING, deadline = null)
    }

    @Synchronized
    fun resume(): Boolean {
        if (current.value.phase != SessionPhase.STANDBY) return false
        val pipe = channel ?: return false
        return runCatching { sendResume(pipe) }.onFailure { finish(SessionPhase.EXPIRED) }.isSuccess
    }

    @Synchronized
    fun end() {
        val previous = channel
        finish(SessionPhase.IDLE)
        if (previous != null) runCatching { previous.send('E') }
    }

    @Synchronized
    fun connected() {
        if (current.value.phase == SessionPhase.STANDBY ||
            current.value.phase == SessionPhase.FAILED || current.value.phase == SessionPhase.EXPIRED
        ) end()
    }

    private fun finish(phase: SessionPhase) {
        channel = null
        current.value = current.value.copy(phase = phase, deadline = null)
    }
}
