package moe.shizuku.manager.management

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AppListStateTest {

    private fun app(uid: Int, name: String = "example.app", granted: Boolean = false) =
        AppRow(name, uid, "Title", iconRevision = null, requiresRoot = false, granted = granted)

    @Test
    fun `shared UIDs and separate profiles have distinct stable list keys`() {
        val personal = app(10123)
        val work = app(1010123)
        val sibling = app(10123, "example.sibling")
        assertEquals(3, listOf(personal, work, sibling).distinctBy { it.key }.size)
        assertEquals(work.key, work.copy(title = "New title", granted = true).key)
        assertNotEquals(personal.key, work.key)
    }

    @Test
    fun `title keeps profile identity when names are blank or multiline`() {
        val title = appTitle("Maps\nsecond line", "example.maps", 0, 0) {
            error("No profile lookup for the current user")
        }
        assertEquals("Maps", title)
        assertEquals("Maps - Work (10)", appTitle("Maps", "example.maps", 10, 0) { "Work\nsecond line" })
        for (profile in listOf(null, " ", "\n", "\u202e")) {
            assertEquals("example.maps (10)", appTitle(null, "example.maps", 10, 0) { profile })
        }
    }

    @Test
    fun `read each UID once including failures and apply changes to the latest rows`() {
        val original = listOf(app(10001), app(10001, "other"), app(1010001, granted = true), app(1010001, "other"))
        val reads = mutableListOf<Int>()
        val statuses = original.statusesByUid(AppRow::uid) { uid ->
            reads += uid
            if (uid == 10001) UidStatus(true, isOneTime = true, timerRemainingMs = 970L) else null
        }
        val latest = original.toMutableList()
        latest[0] = latest[0].copy(title = "Changed during refresh", isNativeWire = true)
        val updated = latest.withStatuses(statuses)
        assertEquals(listOf(10001, 1010001), reads)
        assertEquals("Changed during refresh", updated[0].title)
        assertTrue(updated[0].isNativeWire)
        assertTrue(updated.take(2).all { it.granted && it.isOneTime && it.timerRemainingMs == 970L })
        assertSame(original[2], updated[2])
        assertSame(original[3], updated[3])
        assertFalse(latest[0].granted)
    }

    @Test
    fun `an unchanged poll reuses the list but a timer expiration clears the old badge`() {
        val rows = listOf(app(1, granted = true).copy(timerRemainingMs = 73L), app(2))
        assertSame(rows, rows.withStatuses(mapOf(1 to UidStatus(true, timerRemainingMs = 73L))))
        val refreshed = rows.withStatuses(mapOf(1 to UidStatus(false)))
        assertEquals(app(1), refreshed[0])
        assertSame(rows[1], refreshed[1])
    }

    @Test
    fun `each screen requests only the data it displays`() {
        for (mode in AppListMode.entries) {
            val details = mode == AppListMode.PHONE
            assertEquals(details || mode == AppListMode.TV, mode.needsIcons)
            for (flag in listOf(false, true)) {
                for (session in listOf(false, true)) {
                    val reads = mutableListOf<String>()
                    val actual = checkNotNull(mode.readStatus(
                        42,
                        allowed = { reads += "flag:$it"; flag },
                        oneTime = { reads += "session:$it"; session },
                        remaining = { reads += "timer:$it"; 750L }
                    ))
                    val expected = buildList {
                        add("flag:42")
                        if (details || !flag) add("session:42")
                        if (details) add("timer:42")
                    }
                    assertEquals("$mode, flag=$flag, session=$session", expected, reads)
                    assertEquals(flag || session, actual.granted)
                    assertEquals(details && session, actual.isOneTime)
                    assertEquals(if (details) 750L else 0L, actual.timerRemainingMs)
                }
            }
        }
    }

    @Test
    fun `a late lifecycle poll never replaces a newer manual refresh`() {
        val gate = RefreshGate()
        val poll = checkNotNull(gate.startRead())
        val manual = checkNotNull(gate.startRead())
        assertTrue(gate.canPublish(manual))
        assertFalse(gate.canPublish(poll))
    }

    @Test
    fun `pending edits suppress reads and invalidate polls even after the last edit`() {
        val gate = RefreshGate()
        val stale = checkNotNull(gate.startRead())
        val targets = listOf(app(42))
        repeat(3) { gate.beginMutation(targets, true) }
        repeat(3) {
            assertNull(gate.startRead())
            assertFalse(gate.canPublish(stale))
            gate.endMutation(targets, true, emptySet())
        }
        assertFalse(gate.canPublish(stale))
        assertTrue(gate.canPublish(checkNotNull(gate.startRead())))
    }

    @Test
    fun `a failed session or timer probe never becomes a denial on refresh`() {
        assertNull(AppListMode.TV.readStatus(1, { false }, { null }, { error("Unexpected timer") }))
        assertNull(AppListMode.PHONE.readStatus(1, { true }, { null }, { error("Unexpected timer") }))
        assertNull(AppListMode.PHONE.readStatus(1, { true }, { false }, { null }))
        assertEquals(UidStatus(false), AppListMode.PHONE.readStatus(1, { false }, { false }, { 0L }))
    }

    @Test
    fun `a failed bulk update restores only failed UIDs including their badges`() {
        val gate = RefreshGate()
        val timed = app(2, granted = true).copy(timerRemainingMs = 123L)
        val targets = listOf(app(1, granted = true), timed)
        val pending = targets.withStatuses(gate.beginMutation(targets, false))
        assertTrue(pending.none { it.granted })
        val result = pending.withStatuses(gate.endMutation(targets, false, setOf(1)))
        assertEquals(app(1), result.first())
        assertEquals(timed, result.last())
    }

    @Test
    fun `rapid opposite taps roll back to the last confirmed state only`() {
        for (firstSucceeds in listOf(false, true)) {
            for (secondSucceeds in listOf(false, true)) {
                val gate = RefreshGate()
                val initial = listOf(app(1, granted = true).copy(isOneTime = true))
                val first = initial.withStatuses(gate.beginMutation(initial, false))
                val second = first.withStatuses(gate.beginMutation(first, true))
                assertTrue(second.single().granted)
                val completed = gate.endMutation(initial, false, if (firstSucceeds) setOf(1) else emptySet())
                assertTrue(completed.isEmpty())
                val confirmed = gate.endMutation(first, true, if (secondSucceeds) setOf(1) else emptySet())
                val expected = when {
                    secondSucceeds -> app(1, granted = true)
                    firstSucceeds -> app(1)
                    else -> initial.single()
                }
                assertEquals(expected, second.withStatuses(confirmed).single())
            }
        }
    }
}
