package rikka.shizuku.server

/**
 * Enumerate only the already-selected users. An unavailable optional profile does not hide
 * successful results. If every attempted query fails, do not present it as an empty inventory.
 * The underlying errors are logged by the lookup adapter, not returned to the Binder caller.
 */
internal inline fun <T> forEachQueriedProfile(
    users: List<Int>,
    query: (Int) -> Result<List<T>>,
    consume: (List<T>) -> Unit
) {
    var completed = false
    for (user in users) {
        val packages = query(user).getOrNull() ?: continue
        completed = true
        consume(packages)
    }
    if (users.isNotEmpty() && !completed) {
        throw IllegalStateException("Unable to read installed applications")
    }
}
