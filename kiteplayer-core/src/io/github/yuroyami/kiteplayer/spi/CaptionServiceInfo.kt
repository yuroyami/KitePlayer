package io.github.yuroyami.kiteplayer.spi

/**
 * What a stream says about one kind of closed captions inside its picture (#1643). See
 * [PlayerMediaSource.captionServices]. The captions themselves say no language.
 */
public class CaptionServiceInfo(
    /** True for a CEA-708 service, and false for a CEA-608 channel. */
    public val digital: Boolean,
    /** The number of the service, 1 to 63, or of the channel, 1 for CC1 to 4 for CC4. */
    public val number: Int,
    /** The language as the stream writes it, or null. */
    public val language: String? = null,
    /** A name for a menu, or null. */
    public val name: String? = null,
    /** True when the text is written for readers who want simple words. */
    public val easyReader: Boolean = false,
    /** True when the captions are laid out for a wide picture. */
    public val wide: Boolean = false,
    /** The number of the [io.github.yuroyami.kiteplayer.MediaProgram] whose picture this is about, or null for any picture. */
    public val program: Int? = null,
) {
    override fun equals(other: Any?): Boolean =
        this === other || other is CaptionServiceInfo && digital == other.digital && number == other.number &&
            language == other.language && name == other.name && easyReader == other.easyReader && wide == other.wide &&
            program == other.program

    override fun hashCode(): Int {
        var result = digital.hashCode()
        result = 31 * result + number
        result = 31 * result + language.hashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + easyReader.hashCode()
        result = 31 * result + wide.hashCode()
        return 31 * result + program.hashCode()
    }

    override fun toString(): String =
        "CaptionServiceInfo(digital=$digital, number=$number, language=$language, name=$name, easyReader=$easyReader, wide=$wide, program=$program)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        digital: Boolean = this.digital,
        number: Int = this.number,
        language: String? = this.language,
        name: String? = this.name,
        easyReader: Boolean = this.easyReader,
        wide: Boolean = this.wide,
        program: Int? = this.program,
    ): CaptionServiceInfo = CaptionServiceInfo(digital, number, language, name, easyReader, wide, program)
}
