package io.github.yuroyami.kiteplayer

/** What [KitePlayer.setDialogueLevel] moves in the sound that plays (#1789). See [PlayerSnapshot.dialogueSource]. */
public enum class DialogueSource {
    /**
     * Nothing: no sound plays yet, it goes to a receiver undecoded, a centre speaker plays the voices by
     * itself, or the sound has more than two channels and no centre.
     */
    None,

    /** The centre channel of the film, where its voices are. */
    CenterChannel,

    /** The voices that the player finds in the middle of a stereo sound. A sound in mono moves by half of the level. */
    Calculated,
}
