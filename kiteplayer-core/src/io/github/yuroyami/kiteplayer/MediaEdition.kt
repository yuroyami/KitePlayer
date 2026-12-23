package io.github.yuroyami.kiteplayer

import kotlin.time.Duration

/**
 * One edition of the media's chapters, such as one cut of a film (#501). A Matroska file can carry
 * several, and an ordered one is a timeline: it plays its chapters in their order, each a range of
 * this file or of a linked one, and leaves out the rest. [PlayerSnapshot.editions] lists them,
 * [PlayerSnapshot.edition] names the one that plays, and [KitePlayer.selectEdition] plays another.
 */
public class MediaEdition(
    /**
     * Its position in [PlayerSnapshot.editions], which [KitePlayer.selectEdition] and
     * [DemuxPolicy.edition] take.
     */
    public val index: Int,
    /** The edition's first name in the file, or null when it names none. */
    public val title: String?,
    /** The `EditionUID` the file states, or null. The same edition keeps it from one open to the next. */
    public val uid: Long?,
    /** True for the edition the file marks to play unless told otherwise. */
    public val isDefault: Boolean,
    /** True when the file asks a player not to offer it. It can still be selected. */
    public val isHidden: Boolean,
    /** True when the edition is a timeline of its chapters, false when its chapters are only marks. */
    public val isOrdered: Boolean,
    /**
     * How long the edition plays: for an ordered one, the sum of the ranges its chapters state; for
     * one that is not, the length of the file. Null when that is not known. The edition that plays
     * reports its length as it is played in [PlayerSnapshot.duration], which leaves out a linked part
     * that was not found.
     */
    public val duration: Duration?,
) {
    /** [duration] in milliseconds, or null when there is none. For Java, which cannot read a [Duration] (#1241). */
    public val durationMillis: Long? get() = duration?.inWholeMilliseconds

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MediaEdition) return false
        return index == other.index &&
            title == other.title &&
            uid == other.uid &&
            isDefault == other.isDefault &&
            isHidden == other.isHidden &&
            isOrdered == other.isOrdered &&
            duration == other.duration
    }

    override fun hashCode(): Int {
        var result = index.hashCode()
        result = 31 * result + title.hashCode()
        result = 31 * result + uid.hashCode()
        result = 31 * result + isDefault.hashCode()
        result = 31 * result + isHidden.hashCode()
        result = 31 * result + isOrdered.hashCode()
        result = 31 * result + duration.hashCode()
        return result
    }

    override fun toString(): String =
        "MediaEdition(index=$index, title=$title, uid=$uid, isDefault=$isDefault, " +
            "isHidden=$isHidden, isOrdered=$isOrdered, duration=$duration)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        index: Int = this.index,
        title: String? = this.title,
        uid: Long? = this.uid,
        isDefault: Boolean = this.isDefault,
        isHidden: Boolean = this.isHidden,
        isOrdered: Boolean = this.isOrdered,
        duration: Duration? = this.duration,
    ): MediaEdition = MediaEdition(
        index = index,
        title = title,
        uid = uid,
        isDefault = isDefault,
        isHidden = isHidden,
        isOrdered = isOrdered,
        duration = duration,
    )
}
