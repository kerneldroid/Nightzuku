package moe.shizuku.manager.management

data class AppIconRevision(
    val uid: Int,
    val packageName: String,
    val updatedAt: Long,
    val versionCode: Long,
    val apkPath: String?,
    val iconResource: Int
)

internal class AppIconCache<K, V>(
    private val byteLimit: Long,
    private val allocatedBytes: (V) -> Int
) {
    private class Entry<V>(val value: V, val bytes: Long)

    private val entries = LinkedHashMap<K, Entry<V>>(16, 0.75f, true)
    private var byteCount = 0L
    private var generation = 0L

    init {
        require(byteLimit > 0)
    }

    @Synchronized
    fun get(key: K): V? = entries[key]?.value

    @Synchronized
    fun generation(): Long = generation

    @Synchronized
    fun putIfCurrent(key: K, value: V, expectedGeneration: Long) {
        if (generation != expectedGeneration) return
        val bytes = allocatedBytes(value).toLong()
        entries.remove(key)?.let { byteCount -= it.bytes }
        if (bytes !in 1..byteLimit) return
        entries[key] = Entry(value, bytes)
        byteCount += bytes

        val iterator = entries.values.iterator()
        while (byteCount > byteLimit && iterator.hasNext()) {
            byteCount -= iterator.next().bytes
            iterator.remove()
        }
    }

    @Synchronized
    fun invalidate(matches: (K) -> Boolean) {
        generation++
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (matches(entry.key)) {
                byteCount -= entry.value.bytes
                iterator.remove()
            }
        }
    }

    @Synchronized
    fun clear() {
        generation++
        entries.clear()
        byteCount = 0L
    }
}
