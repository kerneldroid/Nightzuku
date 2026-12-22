package rikka.shizuku.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ProfilePackageInventoryTest {
    @Test fun noEligibleProfilesIsAnEmptyInventoryAndDoesNotQuery() {
        forEachQueriedProfile<String>(emptyList(), { error("No lookup expected") }) {
            error("No result expected")
        }
    }

    @Test fun allLookupFailuresAreNotReportedAsEmpty() {
        val attempted = mutableListOf<Int>()
        val error = assertThrows(IllegalStateException::class.java) {
            forEachQueriedProfile<String>(listOf(0, 10), {
                attempted.add(it)
                Result.failure(SecurityException("not exposed to the manager"))
            }) { error("No result expected") }
        }
        assertEquals(listOf(0, 10), attempted)
        assertEquals("Unable to read installed applications", error.message)
        assertNull(error.cause)
    }

    @Test fun aSuccessfulEmptyQueryStillCountsAsSuccess() {
        val results = mutableListOf<List<String>>()
        forEachQueriedProfile(listOf(0, 10), { user ->
            if (user == 0) Result.success(emptyList<String>())
            else Result.failure(IllegalStateException("optional profile unavailable"))
        }, results::add)
        assertEquals(listOf(emptyList<String>()), results)
    }

    @Test fun aFailedProfileDoesNotHideOtherProfilesOrAddNewQueries() {
        val results = mutableListOf<String>()
        val attempted = mutableListOf<Int>()
        forEachQueriedProfile(listOf(0, 10, 12), { user ->
            attempted.add(user)
            if (user == 10) Result.failure(IllegalStateException("unavailable"))
            else Result.success(listOf("app-$user"))
        }) { results.addAll(it) }
        assertEquals(listOf(0, 10, 12), attempted)
        assertEquals(listOf("app-0", "app-12"), results)
    }
}
