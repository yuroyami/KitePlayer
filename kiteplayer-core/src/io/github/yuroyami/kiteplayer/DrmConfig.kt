package io.github.yuroyami.kiteplayer

/**
 * What the app knows about the protection of a [MediaItem], set as [MediaItem.drm].
 *
 * An MP4 file protected with Common Encryption (ISO/IEC 23001-7), or a stream of such files, holds
 * the id of each key that it needs, and never the key itself. An app that has the keys gives them here:
 *
 * ```kotlin
 * MediaItem(uri, drm = DrmConfig(keys = mapOf("9eb4050d-e44b-4802-932e-27d75083e266" to key)))
 * ```
 *
 * The keys are secrets. Nothing that the player prints or logs shows them, and [toString] says only
 * how many there are.
 *
 * @throws IllegalArgumentException when an id or a key is not 16 bytes, or when two entries of
 *         [keys] spell the same id. The message names the entry by its place, from 1, and prints
 *         neither the id nor the key.
 */
public class DrmConfig @Throws(IllegalArgumentException::class) constructor(
    /**
     * The keys the app has, by key id. A key id and a key are 16 bytes each, written as 32
     * hexadecimal digits. An id may have the dashes of a UUID. A file can need several keys, such
     * as one for its picture and one for its sound, and a key that no track needs does no harm.
     */
    public val keys: Map<String, String> = emptyMap(),
) {
    init {
        val seen = HashSet<String>()
        // No message prints what the app gave: an app that swaps an id with its key would log the key.
        for ((index, entry) in keys.entries.withIndex()) {
            val (id, key) = entry
            val place = index + 1
            require(KEY_ID.matches(id)) { "the key id of entry $place is not 16 bytes in hexadecimal, as 32 digits or as a UUID" }
            require(KEY.matches(key)) { "the key of entry $place is not 16 bytes in hexadecimal, as 32 digits" }
            require(seen.add(id.replace("-", "").lowercase())) {
                "entry $place gives a key id that an entry before it gives too, in another spelling"
            }
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DrmConfig) return false
        return keys == other.keys
    }

    override fun hashCode(): Int = keys.hashCode()

    /** How many keys there are. An id and its key stay out of a log. */
    override fun toString(): String =
        "DrmConfig(keys=${keys.size})"

    /** Returns a copy of this value with the given properties replaced. */
    @Throws(IllegalArgumentException::class)
    public fun copy(
        keys: Map<String, String> = this.keys,
    ): DrmConfig = DrmConfig(
        keys = keys,
    )

    private companion object {
        val KEY = Regex("[0-9a-fA-F]{32}")
        val KEY_ID = Regex("[0-9a-fA-F]{32}|[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
    }
}
