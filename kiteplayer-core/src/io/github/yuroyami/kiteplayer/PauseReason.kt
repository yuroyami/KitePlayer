package io.github.yuroyami.kiteplayer

/** Why playback is paused (#1758). See [PlayerSnapshot.pauseReason]. */
public enum class PauseReason {
    /** The app called [KitePlayer.pause] with no reason. */
    App,

    /** The viewer pressed pause in the controls, in the view or in a picture in picture window. */
    Viewer,

    /** A press from outside the app: the lock screen, the notification, a headset, a car or a media key. */
    Remote,

    /** A call or another app took the sound. */
    Interruption,

    /** The headphones were pulled out, or a Bluetooth device went away. */
    HeadphonesUnplugged,

    /** The app left the screen, with `BackgroundPolicy.PauseAll`. */
    Background,

    /** The sleep timer ended. See [KitePlayer.setSleepTimer]. */
    SleepTimer,

    /** Playback reached a marker that stops it. See [PlayerSnapshot.stoppedAtMarker]. */
    Marker,

    /** The last round of a loop is over, or the silence between two rounds runs. See [LoopRounds]. */
    LoopRounds,

    /** The item is over, and the queue waits for a `play`. See [KitePlayer.setPauseAtItemEnd]. */
    ItemEnd,

    /** Nobody answered whether somebody still watches. See [PlayerConfig.viewerCheck]. */
    NoViewer,
}
