# Background playback

This page shows how to keep playing when the app is in the background, and what each platform does then.

## Set up Android

Android can stop an app that plays in the background, unless a foreground service keeps it
running. KitePlayer ships that service, `KitePlayerMediaService`. Declare it in your manifest
together with its permissions:

```xml
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK" />
<uses-permission android:name="android.permission.WAKE_LOCK" />

<application>
    <service
        android:name="io.github.yuroyami.kiteplayer.session.KitePlayerMediaService"
        android:exported="false"
        android:foregroundServiceType="mediaPlayback" />
</application>
```

Then attach a media session with notification options. The session shows the media notification
and keeps the app playing in the background. It also takes audio focus, and it closes with the
player:

```kotlin
import io.github.yuroyami.kiteplayer.session.MediaNotificationOptions
import io.github.yuroyami.kiteplayer.session.attachMediaSession

// smallIcon is your monochrome notification icon
val options = MediaNotificationOptions(smallIcon = R.drawable.ic_notification)
player.attachMediaSession(context, options)
```

## Set up iOS

Add `audio` to `UIBackgroundModes` in `Info.plist`, then call `player.attachMediaSession()` for the lock
screen.

## The Android notification

- The notification shows the title, the artist, and the previous, play or pause, and next
  buttons. Set `title`, `artist` and `album` on the `MediaItem` to choose the text. `MediaItem.id` goes
  along, so a car can mark the row that plays. Otherwise the
  text comes from the file's tags, then from its file name. `session.setCustomActions` adds your
  own buttons.
- The picture is the item's `MediaItem.cover`, or the file's own cover when the item gives none. See
  [the picture of an item](media-sources.md#the-picture-of-an-item). `session.setArtworkLoader` supplies
  another picture, which wins over both. `player.coverArt` gives the cover's bytes to your
  own screens too.
- Skip back and skip forward move 15 seconds. Pass `skipInterval` to `attachMediaSession` for
  another interval. On Apple platforms the lock screen, Control Centre and CarPlay show one pair
  of buttons beside play, so the skip pair is offered only for an item with no other item in the
  queue; a queue shows next and previous there (#836).
- The session takes audio focus, so a call or another app pauses or ducks the player, and the
  player pauses when the headphones come out. The focus request and the audio track say whether
  the item is music, speech or a film, from `MediaItem.audioContent`, which by default says film
  for a picture and music for sound alone. `interruptions = null` turns that off, and
  `background = null` leaves the app's background behavior alone.
- While the player plays or buffers, the notification keeps the processor awake, so a stream keeps
  loading with the screen off. Up to Android 13 it keeps Wi-Fi at full power too. Later versions let
  no app do that with the screen off, so give a stream over weak Wi-Fi a larger read-ahead there, with
  `BufferPolicy.totalDuration` and `totalBytes`. The lock needs `WAKE_LOCK`. Pick another `wakeLocks`
  policy in `MediaNotificationOptions`, or `WakeLockPolicy.None` to hold nothing.
- After a pause, the service stays in the foreground for ten minutes (`pausedForegroundTimeout`).
  Then the user can swipe the notification away, which stops the service and leaves the player
  paused. `onDismissed` tells you when the user puts the notification away.
- From Android 12, Android can refuse a start from the background. `onForegroundRefused` tells
  you, and the notification still shows. Android 13 and later need no notification permission for
  it.
- `MediaNotificationOptions` also sets the notification channel (`channelId`, `channelName`), the
  `notificationId`, the `contentIntent` that a tap opens, and the translated button `labels`.
- KitePlayer declares no service and no permission for background playback. Your manifest declares
  the service and the three permissions that [Set up Android](#set-up-android) lists.
- Android Automotive shows no media notification. There the media session alone shows what plays,
  and a `KitePlayerLibraryService` keeps the app reachable. [Media library for cars](media-library.md)
  shows how to set it up.

### With Media3

An app that has a `MediaSessionService` of AndroidX Media3 keeps it, and gives it a KitePlayer through
[`kiteplayer-media3`](media3.md). Then do not attach a session of KitePlayer to the same player, or the
system shows two. Pass `focusContext` to `asMedia3Player` so that a call pauses the player.

### Playing again after Android stopped the app

`KitePlayerResumption.save` keeps what played. Two things play it again, and both use the app's own
`KitePlayerResumptionService`, whose `onResume` builds the player:

- the card that the media controls keep after a reboot, from Android 11
- the play button of a headset, when the manifest also declares `KitePlayerMediaButtonReceiver` (#1332)

The button needs `android:foregroundServiceType="mediaPlayback"` on the resumption service, because a
press starts that service in the foreground. The KDoc of the receiver has both declarations. With nothing
saved, a press does nothing.

## Apple

On iOS, `player.attachMediaSession()` puts the player on the lock screen, once `UIBackgroundModes`
holds `audio` in `Info.plist`.

A native Mac app calls `player.attachMediaSession()` too. The player then shows in Now Playing, the
media keys and an AirPods tap control it, and it pauses when headphones disconnect and the speakers
take over.

On tvOS, `player.attachMediaSession()` fills the Now Playing card and takes the buttons of the remote. An
app that declares the background mode `audio` plays its sound on while another screen shows. Nobody has
confirmed this on an Apple TV yet: the card, the buttons, and the pause when another app takes the sound.

On iOS and tvOS, other apps stay silent from the first sound until the queue ends or the player stops,
closes or fails. The change from one item to the next does not let them start again.

## What the sound is for

`PlayerConfig.audio.purpose` says what the player's sound is for. The default is `AudioPurpose.Media`.

```kotlin
val player = KitePlayer.create(playerConfig { audio { purpose = AudioPurpose.VoiceMessage } })

// The phone moved to the ear, and away again.
player.setAudioPurpose(if (atEar) AudioPurpose.VoiceMessageAtEar else AudioPurpose.VoiceMessage)
```

| Purpose | The volume on Android | On iOS |
| --- | --- | --- |
| `Media` | Media | Plays with the silent switch on. The first play stops other apps. |
| `Alarm` | Alarm | As `Media`. |
| `Notification` | Notification | The silent switch silences it, and other apps play on. |
| `VoiceMessage` | Media | As `Media`, and a spoken prompt of another app pauses it. |
| `VoiceMessageAtEar` | Call | Plays from the earpiece, or in the headphones. |
| `Game` | Media | The silent switch silences it, and other apps play on. |
| `Navigation` | Navigation | Turns the music of other apps down and pauses their speech. |

- On Android the audio track, the focus request and the media session carry the purpose, so with
  `attachMediaSession` the volume keys change the volume of the table. An app without a session sets
  `Activity.volumeControlStream` itself. How much focus the player asks for stays the choice of
  `InterruptionPolicy.focus`: `TransientMayDuck` fits directions and a notification.
- The player does not watch the sensor at the ear. The app does, and calls `setAudioPurpose`. The message goes
  on at the same place, which can be heard as a short gap.
- On iOS the earpiece needs the category that can also record. The player records nothing, and iOS asks
  for no microphone permission. With `AppleAudioSessionPolicy.ApplicationManaged` the app sets the session.
- Compressed sound for a receiver and bit-perfect sound play for `Media` only. Another purpose plays PCM,
  with one `AudioOutputModeRefused` warning when the app asked for more.
- The desktop, the web and macOS ignore the purpose. An Apple TV sets the same session as iOS and has no
  earpiece.

## The desktop and the web

A desktop JVM app keeps playing without help. On Linux with Java 16 or later,
`attachMediaSession()` shows the player in the media controls of GNOME and KDE, with the title, the
artist and the cover, and the media keys control it. On the JVM on Windows and macOS it shows
nothing yet, and `isAvailable` is false there.

A web page plays while its tab is open. `attachMediaSession()` mirrors the player into the
browser's media session, which the operating system's media overlay, the media keys and a headset
read. KitePlayer plays through Web Audio, and whether a browser shows the session for that depends on
the browser:

- Chrome shows it while the page's sound can be heard.
- Safari shows it once the page has set `navigator.audioSession.type` to `"playback"`.
- Firefox shows it from version 163. An older one shows it only while an `<audio>` or `<video>`
  element plays.
