package io.github.jesperandersson89.vesta

/** A single update to an [LwwMap]: set a key, or remove (tombstone) it. */
public sealed class LwwMapUpdate<out K, out V> {
    public abstract val key: K

    public data class Set<out K, out V>(override val key: K, val value: V) : LwwMapUpdate<K, V>()

    public data class Remove<out K>(override val key: K) : LwwMapUpdate<K, Nothing>()
}
