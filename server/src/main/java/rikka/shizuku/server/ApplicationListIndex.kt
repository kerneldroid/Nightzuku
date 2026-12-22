package rikka.shizuku.server

/**
 * Per-enumeration view of the package selector. It deliberately carries no signer, expiry,
 * or authorization state and must not be used to grant access.
 */
internal class ApplicationListIndex {
    private data class Row(val flags: Int, val packages: Set<String>?)
    private val byUid = HashMap<Int, Row>()

    fun recordFirst(uid: Int, flags: Int, packages: List<String>?) {
        // findLocked uses the first match if persisted data contains duplicate UIDs.
        byUid.getOrPut(uid) { Row(flags, packages?.toSet()) }
    }

    /** null: skip this package; zero: evaluate ordinary discovery and temporary-grant rules. */
    fun flagsForListing(uid: Int, packageName: String): Int? {
        val row = byUid[uid] ?: return 0
        if (row.packages != null && packageName !in row.packages) return null
        return row.flags
    }
}
