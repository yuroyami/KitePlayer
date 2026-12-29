package io.github.yuroyami.kiteplayer

/** The range of brightness that a video track is made for, as [TrackInfo.dynamicRange] says (#1777). */
public enum class TrackDynamicRange {
    /** Standard range, which every screen shows. */
    Standard,

    /** HDR with the PQ curve, and one set of values for the whole film or none. */
    Hdr10,

    /** HDR10 with values for each scene on top. */
    Hdr10Plus,

    /** HDR with the HLG curve, as television stations send it. */
    Hlg,

    /** Dolby Vision. [TrackInfo.dolbyVision] says which profile. */
    DolbyVision,
}

/** Sound that places objects in the room instead of in fixed channels, as [TrackInfo.objectAudio] says (#1777). */
public enum class ObjectAudio {
    /** Dolby Atmos, inside Dolby Digital Plus or Dolby TrueHD. */
    DolbyAtmos,

    /** DTS:X, inside DTS-HD Master Audio. */
    DtsX,
}
