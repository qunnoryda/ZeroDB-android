package app.zerodb.player

import java.util.concurrent.TimeUnit

internal class SearchCache<K, V>(
    private val capacity: Int = 24,
    private val ttlNanos: Long = TimeUnit.MINUTES.toNanos(5),
    private val now: () -> Long = System::nanoTime,
) {
    private data class Entry<V>(val value: V, val savedAt: Long, val ttlNanos: Long)
    private val entries = LinkedHashMap<K, Entry<V>>(capacity, .75f, true)

    operator fun get(key: K): V? {
        val entry = entries[key] ?: return null
        if (now() - entry.savedAt < entry.ttlNanos) return entry.value
        entries.remove(key)
        return null
    }

    operator fun set(key: K, value: V) = put(key, value, ttlNanos)

    fun put(key: K, value: V, ttlNanos: Long) {
        entries[key] = Entry(value, now(), ttlNanos)
        if (entries.size > capacity) entries.remove(entries.keys.first())
    }

    fun remove(key: K) {
        entries.remove(key)
    }
}
