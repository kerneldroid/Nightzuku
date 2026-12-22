package moe.shizuku.manager.home

internal enum class TvHomeFocusTarget {
    REFRESH, RESUME, MANAGE_APPS, ADB_LIMITED_HELP, ROOT_START, WIRELESS_START, ADB_COMMAND
}

internal data class TvHomeFocusPlan(val target: TvHomeFocusTarget, val itemIndex: Int? = null)

internal fun tvHomeFocusPlan(
    running: Boolean,
    adbPermission: Boolean,
    showStartSection: Boolean,
    rooted: Boolean,
    wirelessAvailable: Boolean,
    canResume: Boolean
): TvHomeFocusPlan {
    if (canResume) return TvHomeFocusPlan(TvHomeFocusTarget.RESUME)
    if (running) {
        // The status banner is followed by either the quick actions or the restricted ADB notice.
        val target = if (adbPermission) TvHomeFocusTarget.MANAGE_APPS else TvHomeFocusTarget.ADB_LIMITED_HELP
        return TvHomeFocusPlan(target, itemIndex = 1)
    }
    if (!showStartSection) return TvHomeFocusPlan(TvHomeFocusTarget.REFRESH)
    val target = when {
        rooted -> TvHomeFocusTarget.ROOT_START
        wirelessAvailable -> TvHomeFocusTarget.WIRELESS_START
        else -> TvHomeFocusTarget.ADB_COMMAND
    }
    // Status banner, optional (disabled) quick actions, then the start section header.
    return TvHomeFocusPlan(target, itemIndex = if (adbPermission) 3 else 2)
}
