package com.exyvolt.app.core

/** Pending work in arrival order, keeping only the newest item of each key. Not thread-safe. */
internal class LatestByKey<T : Any> {
    private val items = LinkedHashMap<String, T>()

    fun put(key: String, item: T) {
        items[key] = item
    }

    fun next(): T? {
        val key = items.keys.firstOrNull() ?: return null
        return items.remove(key)
    }

    fun isEmpty(): Boolean = items.isEmpty()
}
