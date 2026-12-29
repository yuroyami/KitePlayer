package io.github.yuroyami.kiteplayer

/**
 * One camera of media that was filmed by several, such as the view behind the goal (#1592).
 * [Tracks.angles] lists them, and [KitePlayer.selectAngle] shows one of them.
 */
public class CameraAngle(
    /** The number of the camera, counting from 0. [KitePlayer.selectAngle] and [StreamVariant.angle] name a camera by it. */
    public val index: Int,
    /** The name that the stream or the file gives the camera, or null when it gives none. */
    public val name: String? = null,
    /** The language of the picture, as the media writes it, or null when it states none. */
    public val language: String? = null,
    /**
     * What the media says the camera is for, in its own words, or empty. A DASH stream writes words such as `main`,
     * `alternate` or `sign`, and an HLS stream writes its `CHARACTERISTICS`.
     */
    public val roles: List<String> = emptyList(),
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CameraAngle) return false
        return index == other.index &&
            name == other.name &&
            language == other.language &&
            roles == other.roles
    }

    override fun hashCode(): Int {
        var result = index.hashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + language.hashCode()
        result = 31 * result + roles.hashCode()
        return result
    }

    override fun toString(): String = "CameraAngle(index=$index, name=$name, language=$language, roles=$roles)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        index: Int = this.index,
        name: String? = this.name,
        language: String? = this.language,
        roles: List<String> = this.roles,
    ): CameraAngle = CameraAngle(index = index, name = name, language = language, roles = roles)
}
