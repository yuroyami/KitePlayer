package io.github.yuroyami.kiteplayer.spi

import io.github.yuroyami.kiteplayer.Chapter
import io.github.yuroyami.kiteplayer.ChapterSkipType
import io.github.yuroyami.kiteplayer.Pts

/**
 * One edition of a source's chapters, as the container states it (#501): a Matroska `EditionEntry`.
 * See [PlayerMediaSource.editions].
 *
 * A backend reports what the file says and nothing more. It does not search for the files that
 * [parts] link to, and it does not play an ordered edition; the engine does both, through the same
 * [MediaSourceFactory.open] that opens every item.
 */
public class SourceEdition(
    /** The `EditionUID`, or null when the file states none. */
    public val uid: Long?,
    /** The edition's first name in the file, or null. */
    public val title: String?,
    /** True for the edition the file marks to play unless told otherwise. */
    public val isDefault: Boolean,
    /** True when the file asks a player not to offer this edition. */
    public val isHidden: Boolean,
    /** True when the edition is a timeline of its chapters rather than marks on the file. */
    public val isOrdered: Boolean,
    /**
     * The edition's chapters as marks on this source, in the engine's time, for when the edition
     * plays as a plain file: the chapters a viewer is shown, in stored order.
     */
    public val chapters: List<Chapter>,
    /**
     * The ranges an ordered edition plays, in the order it plays them, or null when the edition is
     * not ordered or cannot be played as one, as when a chapter it plays states no end.
     */
    public val parts: List<SourceEditionPart>?,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SourceEdition) return false
        return uid == other.uid &&
            title == other.title &&
            isDefault == other.isDefault &&
            isHidden == other.isHidden &&
            isOrdered == other.isOrdered &&
            chapters == other.chapters &&
            parts == other.parts
    }

    override fun hashCode(): Int {
        var result = uid.hashCode()
        result = 31 * result + title.hashCode()
        result = 31 * result + isDefault.hashCode()
        result = 31 * result + isHidden.hashCode()
        result = 31 * result + isOrdered.hashCode()
        result = 31 * result + chapters.hashCode()
        result = 31 * result + parts.hashCode()
        return result
    }

    override fun toString(): String =
        "SourceEdition(uid=$uid, title=$title, isDefault=$isDefault, isHidden=$isHidden, " +
            "isOrdered=$isOrdered, chapters=$chapters, parts=$parts)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        uid: Long? = this.uid,
        title: String? = this.title,
        isDefault: Boolean = this.isDefault,
        isHidden: Boolean = this.isHidden,
        isOrdered: Boolean = this.isOrdered,
        chapters: List<Chapter> = this.chapters,
        parts: List<SourceEditionPart>? = this.parts,
    ): SourceEdition = SourceEdition(
        uid = uid,
        title = title,
        isDefault = isDefault,
        isHidden = isHidden,
        isOrdered = isOrdered,
        chapters = chapters,
        parts = parts,
    )
}

/**
 * One range an ordered edition plays: one played chapter (#501).
 *
 * [start] and [end] are times of the segment that holds the range as the file states them, counted
 * from that segment's start. The engine turns them into its own time through
 * [PlayerMediaSource.fromSegmentTime] of the source that plays the range, which for a linked segment
 * is a source it has not opened yet when this is read.
 */
public class SourceEditionPart(
    /** Where the range starts. */
    public val start: Pts,
    /** Where the range ends; the range does not include it. */
    public val end: Pts,
    /** The chapter's first name, or null. */
    public val title: String?,
    /** True when the chapter plays and is not shown to a viewer. */
    public val isHidden: Boolean,
    /**
     * The segment UID of the file the range is in, 32 lowercase hexadecimal digits, or null for this
     * source's own file.
     */
    public val segmentUid: String?,
    /**
     * The `EditionUID` of the edition of [segmentUid] that this part plays whole, or null to play
     * the range from [start] to [end].
     */
    public val segmentEditionUid: Long?,
    /** What the file says the chapter is, or null when it says nothing (#1294). */
    public val skipType: ChapterSkipType? = null,
) {
    /** The constructor from before [skipType], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public constructor(
        start: Pts,
        end: Pts,
        title: String?,
        isHidden: Boolean,
        segmentUid: String?,
        segmentEditionUid: Long?,
    ) : this(
        start, end, title, isHidden, segmentUid, segmentEditionUid, skipType = null,
    )

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SourceEditionPart) return false
        return start == other.start &&
            end == other.end &&
            title == other.title &&
            isHidden == other.isHidden &&
            segmentUid == other.segmentUid &&
            segmentEditionUid == other.segmentEditionUid &&
            skipType == other.skipType
    }

    override fun hashCode(): Int {
        var result = start.hashCode()
        result = 31 * result + end.hashCode()
        result = 31 * result + title.hashCode()
        result = 31 * result + isHidden.hashCode()
        result = 31 * result + segmentUid.hashCode()
        result = 31 * result + segmentEditionUid.hashCode()
        result = 31 * result + skipType.hashCode()
        return result
    }

    override fun toString(): String =
        "SourceEditionPart(start=$start, end=$end, title=$title, isHidden=$isHidden, " +
            "segmentUid=$segmentUid, segmentEditionUid=$segmentEditionUid, skipType=$skipType)"

    /** Returns a copy of this value with the given properties replaced. */
    public fun copy(
        start: Pts = this.start,
        end: Pts = this.end,
        title: String? = this.title,
        isHidden: Boolean = this.isHidden,
        segmentUid: String? = this.segmentUid,
        segmentEditionUid: Long? = this.segmentEditionUid,
        skipType: ChapterSkipType? = this.skipType,
    ): SourceEditionPart = SourceEditionPart(
        start = start,
        end = end,
        title = title,
        isHidden = isHidden,
        segmentUid = segmentUid,
        segmentEditionUid = segmentEditionUid,
        skipType = skipType,
    )

    /** The copy from before [skipType], kept for compiled callers. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    public fun copy(
        start: Pts = this.start,
        end: Pts = this.end,
        title: String? = this.title,
        isHidden: Boolean = this.isHidden,
        segmentUid: String? = this.segmentUid,
        segmentEditionUid: Long? = this.segmentEditionUid,
    ): SourceEditionPart = SourceEditionPart(
        start, end, title, isHidden, segmentUid, segmentEditionUid, skipType = this.skipType,
    )
}
