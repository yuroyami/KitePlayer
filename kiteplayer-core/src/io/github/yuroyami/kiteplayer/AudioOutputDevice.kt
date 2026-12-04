package io.github.yuroyami.kiteplayer

/**
 * An audio output device that a player can play through.
 *
 * The desktop JVM and Apple output backends list these and can bind a player to one. On Android
 * the operating system owns the route, so there is no list to choose from there.
 *
 * @property id names the device to the backend that listed it. It stays the same across runs where
 *     the platform allows: the desktop JVM uses the mixer name and a Mac uses CoreAudio's device UID.
 * @property name the name to show a person.
 * @property isDefault true for the device the system plays through when nothing is chosen.
 */
public class AudioOutputDevice(
    public val id: String,
    public val name: String,
    public val isDefault: Boolean,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AudioOutputDevice) return false
        return id == other.id &&
            name == other.name &&
            isDefault == other.isDefault
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + isDefault.hashCode()
        return result
    }

    override fun toString(): String =
        "AudioOutputDevice(id=$id, name=$name, isDefault=$isDefault)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        id: String = this.id,
        name: String = this.name,
        isDefault: Boolean = this.isDefault,
    ): AudioOutputDevice = AudioOutputDevice(
        id = id,
        name = name,
        isDefault = isDefault,
    )
}
