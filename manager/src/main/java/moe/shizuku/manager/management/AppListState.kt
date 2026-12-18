package moe.shizuku.manager.management

import androidx.compose.runtime.Immutable
import kerneldroid.nightzuku.util.LabelSanitizer

internal enum class AppListMode {
    COUNT, PHONE, TV, WATCH;

    val needsIcons: Boolean get() = this == PHONE || this == TV
}

@Immutable
data class AppRow(
    val packageName: String,
    val uid: Int,
    val title: String,
    val iconRevision: AppIconRevision?,
    val requiresRoot: Boolean,
    val granted: Boolean,
    val isNativeWire: Boolean = false,
    val isOneTime: Boolean = false,
    val timerRemainingMs: Long = 0L
) {
    val key: String = keyOf(uid, packageName)

    companion object {
        // A package can appear in several profiles, and a UID can own several packages.
        fun keyOf(uid: Int, packageName: String) = "$uid:$packageName"
    }
}

internal fun appTitle(
    label: CharSequence?,
    packageName: String,
    userId: Int,
    currentUserId: Int,
    profileName: (Int) -> String?
): String {
    val title = LabelSanitizer.sanitize(label, packageName)
    if (userId == currentUserId) return title
    val name = LabelSanitizer.sanitize(profileName(userId))
    return if (name.isBlank()) "$title ($userId)" else "$title - $name ($userId)"
}

internal data class UidStatus(
    val granted: Boolean,
    val isOneTime: Boolean = false,
    val timerRemainingMs: Long = 0L
)

internal inline fun AppListMode.readStatus(
    uid: Int,
    allowed: (Int) -> Boolean,
    oneTime: (Int) -> Boolean?,
    remaining: (Int) -> Long?
): UidStatus? {
    val granted = allowed(uid)
    if (this != AppListMode.PHONE) return UidStatus(granted || (oneTime(uid) ?: return null))
    val session = oneTime(uid) ?: return null
    return UidStatus(granted || session, session, remaining(uid) ?: return null)
}

// A failed read belongs to the whole UID, not just the first package we saw.
internal inline fun <T> Iterable<T>.statusesByUid(
    uidOf: (T) -> Int,
    read: (Int) -> UidStatus?
): Map<Int, UidStatus?> {
    val states = HashMap<Int, UidStatus?>()
    for (item in this) {
        val uid = uidOf(item)
        if (uid !in states) states[uid] = read(uid)
    }
    return states
}

internal fun List<AppRow>.withStatuses(states: Map<Int, UidStatus?>): List<AppRow> {
    var result: MutableList<AppRow>? = null
    forEachIndexed { index, row ->
        val status = states[row.uid] ?: return@forEachIndexed
        if (status.granted != row.granted || status.isOneTime != row.isOneTime ||
            status.timerRemainingMs != row.timerRemainingMs
        ) {
            val updated = result ?: toMutableList().also { result = it }
            updated[index] = row.copy(
                granted = status.granted,
                isOneTime = status.isOneTime,
                timerRemainingMs = status.timerRemainingMs
            )
        }
    }
    return result ?: this
}

internal fun List<AppRow>.withIconRevisions(revisions: Map<String, AppIconRevision>): List<AppRow> {
    var result: MutableList<AppRow>? = null
    forEachIndexed { index, row ->
        val revision = revisions[row.key]
        if (revision != row.iconRevision) {
            val updated = result ?: toMutableList().also { result = it }
            updated[index] = row.copy(iconRevision = revision)
        }
    }
    return result ?: this
}

// Main thread only. An edit or a newer poll invalidates earlier reads.
internal class RefreshGate {
    private class Pending(var confirmed: UidStatus, var count: Int = 0)

    private val pending = mutableMapOf<Int, Pending>()
    private var epoch = 0L

    fun startRead(): Long? = if (pending.isEmpty()) ++epoch else null

    fun canPublish(token: Long): Boolean = token == epoch && pending.isEmpty()

    fun beginMutation(targets: List<AppRow>, granted: Boolean): Map<Int, UidStatus> {
        epoch++
        val requested = UidStatus(granted)
        return targets.associate { row ->
            pending.getOrPut(row.uid) {
                Pending(UidStatus(row.granted, row.isOneTime, row.timerRemainingMs))
            }.count++
            row.uid to requested
        }
    }

    // Writes finish in order. Never roll back over a more recent tap.
    fun endMutation(targets: List<AppRow>, granted: Boolean, succeeded: Set<Int>): Map<Int, UidStatus> {
        val result = mutableMapOf<Int, UidStatus>()
        for (target in targets) {
            val uid = target.uid
            val edit = pending.getValue(uid)
            if (uid in succeeded) edit.confirmed = UidStatus(granted)
            if (--edit.count == 0) {
                pending.remove(uid)
                result[uid] = edit.confirmed
            }
        }
        return result
    }
}
