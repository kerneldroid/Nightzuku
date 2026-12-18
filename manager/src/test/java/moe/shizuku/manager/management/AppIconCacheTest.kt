package moe.shizuku.manager.management

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class AppIconCacheTest {
    private fun revision(
        uid: Int = 10001,
        updatedAt: Long = 1,
        versionCode: Long = 1,
        path: String = "/data/app/base.apk",
        icon: Int = 42
    ) = AppIconRevision(uid, "example.app", updatedAt, versionCode, path, icon)

    @Test
    fun accessOrderUsesBytesRatherThanItemCount() {
        val cache = AppIconCache<String, Int>(10) { it }
        val generation = cache.generation()
        cache.putIfCurrent("large", 6, generation)
        cache.putIfCurrent("small", 4, generation)
        assertEquals(6, cache.get("large"))
        cache.putIfCurrent("new", 4, generation)
        assertNull(cache.get("small"))
        assertEquals(6, cache.get("large"))
        assertEquals(4, cache.get("new"))
    }

    @Test
    fun invalidSizesDoNotDisplaceOtherEntriesAndReplacementRefundsBytes() {
        val cache = AppIconCache<String, Int>(10) { it }
        val generation = cache.generation()
        cache.putIfCurrent("a", 7, generation)
        cache.putIfCurrent("a", 2, generation)
        cache.putIfCurrent("b", 8, generation)
        cache.putIfCurrent("oversized", 11, generation)
        cache.putIfCurrent("empty", 0, generation)
        assertNull(cache.get("oversized"))
        assertNull(cache.get("empty"))
        assertEquals(2, cache.get("a"))
        assertEquals(8, cache.get("b"))
    }

    @Test
    fun trimRejectsADecodeThatStartedBeforeTheTrim() {
        val cache = AppIconCache<String, Int>(10) { it }
        val oldGeneration = cache.generation()
        cache.putIfCurrent("cached", 5, oldGeneration)
        cache.clear()
        cache.putIfCurrent("in flight", 5, oldGeneration)
        assertNull(cache.get("cached"))
        assertNull(cache.get("in flight"))
        cache.putIfCurrent("visible again", 5, cache.generation())
        assertEquals(5, cache.get("visible again"))
    }

    @Test
    fun packageInvalidationEvictsAllProfilesButNotOtherPackages() {
        val cache = AppIconCache<AppIconRevision, Int>(12) { it }
        val oldGeneration = cache.generation()
        val personal = revision()
        val work = revision(uid = 1010001)
        val other = personal.copy(packageName = "another.app")
        for (key in listOf(personal, work, other)) cache.putIfCurrent(key, 3, oldGeneration)

        cache.invalidate { it.packageName == personal.packageName }
        cache.putIfCurrent(work, 3, oldGeneration)
        assertNull(cache.get(personal))
        assertNull(cache.get(work))
        assertEquals(3, cache.get(other))
    }

    @Test
    fun installRevisionAndProfileArePartOfTheLookupKey() {
        val cache = AppIconCache<AppIconRevision, Int>(12) { it }
        cache.putIfCurrent(revision(), 5, cache.generation())
        for (key in listOf(
            revision(uid = 1010001), revision(updatedAt = 2), revision(versionCode = 2),
            revision(path = "/data/app/reinstalled/base.apk"), revision(icon = 43)
        )) assertNull(cache.get(key))
        assertEquals(5, cache.get(revision()))
    }

    @Test
    fun refreshChangesOnlyTheMatchingIconAndPreservesPermissionAndTimer() {
        val base = revision()
        val work = revision(uid = 1010001)
        val personalRow = AppRow(base.packageName, base.uid, "Personal", base, false, true, timerRemainingMs = 900)
        val workRow = AppRow(work.packageName, work.uid, "Work", work, false, false)
        val rows = listOf(personalRow, workRow)

        assertSame(rows, rows.withIconRevisions(mapOf(personalRow.key to base, workRow.key to work)))
        val replacement = base.copy(updatedAt = 2)
        val updated = rows.withIconRevisions(mapOf(personalRow.key to replacement, workRow.key to work))
        assertEquals(personalRow.copy(iconRevision = replacement), updated.first())
        assertSame(workRow, updated.last())

        val removed = rows.withIconRevisions(mapOf(workRow.key to work))
        assertEquals(personalRow.copy(iconRevision = null), removed.first())
    }
}
