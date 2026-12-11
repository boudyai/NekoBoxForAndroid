package io.nekohasekai.sagernet.database.preference

import androidx.preference.PreferenceDataStore
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

@Suppress("MemberVisibilityCanBePrivate", "unused")
open class RoomPreferenceDataStore(private val kvPairDao: KeyValuePair.Dao) :
    PreferenceDataStore() {

    private companion object {
        val NULL_SENTINEL = Any()
    }

    // Lock-free read-through cache for hot reads; generation epoch prevents stale in-flight
    // SQLite reads from overwriting newer writes, resets, or cross-process invalidations.
    private val cache = ConcurrentHashMap<String, Any>()
    private val generation = AtomicLong(0L)
    private val writeLock = Any()

    fun invalidateCache() {
        synchronized(writeLock) {
            generation.incrementAndGet()
            cache.clear()
        }
    }

    private fun readPair(key: String): KeyValuePair? {
        val cached = cache[key]
        if (cached != null) {
            return if (cached === NULL_SENTINEL) null else cached as KeyValuePair
        }
        val readGen = generation.get()
        val fetched = kvPairDao[key]
        synchronized(writeLock) {
            if (generation.get() == readGen) {
                cache[key] = fetched ?: NULL_SENTINEL
            }
        }
        return fetched
    }

    private fun writePair(key: String, pair: KeyValuePair) {
        synchronized(writeLock) {
            kvPairDao.put(pair)
            generation.incrementAndGet()
            cache[key] = pair
        }
        fireChangeListener(key)
    }

    fun getBoolean(key: String) = readPair(key)?.boolean
    fun getFloat(key: String) = readPair(key)?.float
    fun getInt(key: String) = readPair(key)?.long?.toInt()
    fun getLong(key: String) = readPair(key)?.long
    fun getString(key: String) = readPair(key)?.string
    fun getStringSet(key: String) = readPair(key)?.stringSet
    fun reset(): Int = synchronized(writeLock) {
        val deleted = kvPairDao.reset()
        generation.incrementAndGet()
        cache.clear()
        deleted
    }

    override fun getBoolean(key: String, defValue: Boolean) = getBoolean(key) ?: defValue
    override fun getFloat(key: String, defValue: Float) = getFloat(key) ?: defValue
    override fun getInt(key: String, defValue: Int) = getInt(key) ?: defValue
    override fun getLong(key: String, defValue: Long) = getLong(key) ?: defValue
    override fun getString(key: String, defValue: String?) = getString(key) ?: defValue
    override fun getStringSet(key: String, defValue: MutableSet<String>?) =
        getStringSet(key) ?: defValue

    fun putBoolean(key: String, value: Boolean?) =
        if (value == null) remove(key) else putBoolean(key, value)

    fun putFloat(key: String, value: Float?) =
        if (value == null) remove(key) else putFloat(key, value)

    fun putInt(key: String, value: Int?) =
        if (value == null) remove(key) else putLong(key, value.toLong())

    fun putLong(key: String, value: Long?) = if (value == null) remove(key) else putLong(key, value)
    override fun putBoolean(key: String, value: Boolean) =
        writePair(key, KeyValuePair(key).put(value))

    override fun putFloat(key: String, value: Float) =
        writePair(key, KeyValuePair(key).put(value))

    override fun putInt(key: String, value: Int) =
        writePair(key, KeyValuePair(key).put(value.toLong()))

    override fun putLong(key: String, value: Long) =
        writePair(key, KeyValuePair(key).put(value))

    override fun putString(key: String, value: String?) = if (value == null) remove(key) else {
        writePair(key, KeyValuePair(key).put(value))
    }

    override fun putStringSet(key: String, values: MutableSet<String>?) =
        if (values == null) remove(key) else {
            writePair(key, KeyValuePair(key).put(values))
        }

    fun remove(key: String) {
        synchronized(writeLock) {
            kvPairDao.delete(key)
            generation.incrementAndGet()
            cache[key] = NULL_SENTINEL
        }
        fireChangeListener(key)
    }

    private val listeners = HashSet<OnPreferenceDataStoreChangeListener>()
    private fun fireChangeListener(key: String) {
        val listeners = synchronized(listeners) {
            listeners.toList()
        }
        listeners.forEach { it.onPreferenceDataStoreChanged(this, key) }
    }

    fun registerChangeListener(listener: OnPreferenceDataStoreChangeListener) {
        synchronized(listeners) {
            listeners.add(listener)
        }
    }

    fun unregisterChangeListener(listener: OnPreferenceDataStoreChangeListener) {
        synchronized(listeners) {
            listeners.remove(listener)
        }
    }
}
