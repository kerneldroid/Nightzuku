package rikka.shizuku.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ApplicationListIndexTest {
    @Test fun untrackedAndSharedUidsKeepTheirOwnDiscoveryRules() {
        val index = ApplicationListIndex()
        index.recordFirst(42, 4, listOf("app", "sibling"))
        assertEquals(0, index.flagsForListing(1_000_042, "app"))
        assertEquals(4, index.flagsForListing(42, "app"))
        assertEquals(4, index.flagsForListing(42, "sibling"))
        assertNull(index.flagsForListing(42, "different"))
    }

    @Test fun nullAndEmptyPackageListsRemainDistinct() {
        val index = ApplicationListIndex()
        index.recordFirst(42, 2, null)
        index.recordFirst(43, 2, emptyList())
        index.recordFirst(44, 0, listOf("app"))
        assertEquals(2, index.flagsForListing(42, "app"))
        assertNull(index.flagsForListing(43, "app"))
        assertEquals(0, index.flagsForListing(44, "app"))
    }

    @Test fun snapshotCopiesMembershipAndPreservesTheFirstEntry() {
        val index = ApplicationListIndex()
        val names = mutableListOf("original")
        index.recordFirst(42, 4, names)
        names[0] = "changed"
        index.recordFirst(42, 2, names)
        assertEquals(4, index.flagsForListing(42, "original"))
        assertNull(index.flagsForListing(42, "changed"))
    }
}
