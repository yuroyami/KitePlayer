package io.github.yuroyami.kiteplayer

/**
 * The output that the sound comes out of now (#1753), published as [PlayerSnapshot.audioRoute].
 *
 * Android, iOS, tvOS, macOS and the desktop JVM name it. A browser does not.
 *
 * @property id names the output and stays the same when it comes back, so an app can keep a value for it. It is
 *     the key of [PlayerSnapshot.audioDelays]. On a platform that lists outputs it is [AudioOutputDevice.id], except
 *     that the headphones in the jack of a Mac have an id of their own.
 * @property name the name to show a person.
 * @property kind how the output is connected. The desktop JVM does not say, and answers [AudioRouteKind.Other].
 */
public class AudioRoute(
    public val id: String,
    public val name: String,
    public val kind: AudioRouteKind = AudioRouteKind.Other,
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is AudioRoute && id == other.id && name == other.name && kind == other.kind

    override fun hashCode(): Int = 31 * (31 * id.hashCode() + name.hashCode()) + kind.hashCode()

    override fun toString(): String = "AudioRoute(id=$id, name=$name, kind=$kind)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(id: String = this.id, name: String = this.name, kind: AudioRouteKind = this.kind): AudioRoute =
        AudioRoute(id, name, kind)
}

/** How an [AudioRoute] is connected. */
public enum class AudioRouteKind {
    /** The speaker of the device itself. */
    Speaker,

    /** Headphones or a speaker on a cable. */
    Wired,

    /** Bluetooth headphones, a Bluetooth speaker or a hearing aid. */
    Bluetooth,

    /** A USB headset, adapter or sound card. */
    Usb,

    /** A television, a receiver or a monitor on HDMI or DisplayPort. */
    Hdmi,

    /** An AirPlay speaker or television. */
    AirPlay,

    /** Anything else, or an output whose platform does not say. */
    Other,
}
