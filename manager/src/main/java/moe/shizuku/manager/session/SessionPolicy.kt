package moe.shizuku.manager.session

import rikka.shizuku.server.ServerConstants

internal enum class OfflineMode(val exitCode: Int, val minutes: Int = 0) {
    DISABLED(0),
    RESTART(ServerConstants.OFFLINE_RESTART),
    QUARTER_HOUR(ServerConstants.OFFLINE_15_MIN, 15),
    HOUR(ServerConstants.OFFLINE_1_HOUR, 60),
    SIX_HOURS(ServerConstants.OFFLINE_6_HOURS, 360),
    SESSION(ServerConstants.OFFLINE_SESSION);

    val allowsStandby get() = this != DISABLED && this != RESTART

    companion object {
        fun restore(value: String?) = entries.firstOrNull { it.name == value } ?: DISABLED
    }
}

internal enum class SessionPhase { IDLE, STOPPING, STANDBY, STARTING, EXPIRED, FAILED }

internal data class SessionState(
    val mode: OfflineMode = OfflineMode.DISABLED,
    val phase: SessionPhase = SessionPhase.IDLE,
    val deadline: Long? = null
) {
    val active get() = phase == SessionPhase.STOPPING || phase == SessionPhase.STANDBY || phase == SessionPhase.STARTING

    fun canRequest(standby: Boolean) = !active && mode != OfflineMode.DISABLED && (!standby || mode.allowsStandby)
}
