package moe.shizuku.manager.session

import android.os.SystemClock
import android.text.format.DateFormat
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import java.util.Date
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import moe.shizuku.manager.R

@get:StringRes
internal val OfflineMode.label: Int
    get() = when (this) {
        OfflineMode.DISABLED -> R.string.settings_automation_client_disabled
        OfflineMode.RESTART -> R.string.offline_restart_only
        OfflineMode.QUARTER_HOUR -> R.string.offline_quarter_hour
        OfflineMode.HOUR -> R.string.offline_hour
        OfflineMode.SIX_HOURS -> R.string.offline_six_hours
        OfflineMode.SESSION -> R.string.offline_session
    }

@get:StringRes
internal val SessionState.message: Int?
    get() = when (phase) {
        SessionPhase.IDLE -> null
        SessionPhase.STOPPING -> R.string.offline_stopping
        SessionPhase.STANDBY -> R.string.offline_standby
        SessionPhase.STARTING -> R.string.offline_starting
        SessionPhase.EXPIRED -> R.string.offline_expired
        SessionPhase.FAILED -> R.string.offline_failed
    }

@Composable
internal fun SessionState.standbyLabel(): String {
    val end = deadline ?: return stringResource(mode.label)
    val time = System.currentTimeMillis() + (end - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
    val formatted = DateFormat.getTimeFormat(LocalContext.current).format(Date(time))
    return stringResource(R.string.offline_until, formatted)
}

internal enum class SessionAction(@StringRes val label: Int, @DrawableRes val icon: Int) {
    RESTART(R.string.offline_title, R.drawable.ic_server_restart),
    SUSPEND(R.string.offline_suspend, R.drawable.ic_standby_24),
    RESUME(R.string.offline_resume, R.drawable.ic_server_start_24dp),
    END(R.string.offline_end, R.drawable.ic_close_24);

    fun perform() {
        when (this) {
            RESTART -> OfflineRestart.request(standby = false)
            SUSPEND -> OfflineRestart.request(standby = true)
            RESUME -> OfflineRestart.resume()
            END -> OfflineRestart.end()
        }
    }
}

internal fun SessionState.actions(owner: Boolean, running: Boolean, uid: Int): List<SessionAction> = buildList {
    if (!owner || mode == OfflineMode.DISABLED) return@buildList
    if (phase == SessionPhase.STANDBY) {
        add(SessionAction.RESUME)
        add(SessionAction.END)
    } else if (running && uid == 2000 && !active) {
        add(SessionAction.RESTART)
        if (mode.allowsStandby) add(SessionAction.SUSPEND)
    }
}
