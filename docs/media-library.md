# Media library for cars

An app gives KitePlayer one browse tree. KitePlayer shows that tree in Android Auto, in Android
Automotive and in CarPlay, and plays what the driver picks. This page is the contract: the types,
the routes a pick takes, what the app must do, the limits, and what is proven so far.

## The types

The types live in common code, in the `io.github.yuroyami.kiteplayer.session` package of
`kiteplayer`.

```kotlin
public abstract class MediaLibrary {
    public abstract suspend fun children(parentId: String, request: LibraryRequest): LibraryLoad
    public open suspend fun item(id: String): LibraryNode? = null
    public abstract suspend fun pick(id: String): LibraryPick
    public fun notifyChanged(parentId: String)
    public companion object { public const val ROOT_ID: String = "kiteplayer.library" }
}

public class LibraryNode(
    id: String, title: String, subtitle: String? = null, artworkUri: String? = null,
    playable: Boolean = false, browsable: Boolean = false, childrenStyle: LibraryStyle? = null,
    groupTitle: String? = null, progress: Double? = null, explicit: Boolean = false,
)
public enum class LibraryStyle { List, Grid }
public class LibraryRequest(limit: Int = Int.MAX_VALUE, foldersOnly: Boolean = false, artworkSidePx: Int? = null)

public sealed class LibraryLoad {
    public class Loaded(nodes: List<LibraryNode>) : LibraryLoad()
    public class Failed(message: String? = null) : LibraryLoad()
}

public sealed class LibraryPick {
    public class Queue(items: List<MediaItem>, startIndex: Int = 0) : LibraryPick()
    public data object Handled : LibraryPick()
    public class Refused(message: String? = null) : LibraryPick()
}
```

- `ROOT_ID` names the top level. `children(ROOT_ID, ...)` gives the top-level nodes.
- A node is playable, browsable or both. A node that is neither is refused.
- `progress` runs from 0.0 to 1.0. `explicit` marks content with explicit words.
- `LibraryRequest` is what the car can show: at most `limit` nodes, only folders when
  `foldersOnly` is true, and pictures of about `artworkSidePx` pixels.
- Every value type is a plain class, so it can gain a property later without a binary break.
- The constructors refuse a blank id, a progress outside 0.0 to 1.0, a limit below 1, an empty
  queue and a start index outside the queue.

## The platforms

- **Android Auto and Android Automotive:** `KitePlayerLibraryService`, in `kiteplayer`. It is
  built on the framework `MediaBrowserService`. It needs no Media3 and no androidx library.
- **CarPlay:** `KitePlayerCarPlay`, in the new iOS-only module `kiteplayer-carplay`. The app keeps
  a short Swift scene delegate that forwards to it.

## How a pick plays

1. The driver taps a playable node. The car sends its id.
2. On Android, a `MediaRequest.MediaId` handler that the app registered wins. Without one, the
   library takes the pick.
3. The library calls `pick(id)`.
4. For `Queue`, the library stops the player unless it is Idle, Ended or Failed, opens the queue
   and plays.
5. `Handled` means the app opened the item itself. `Refused` means nothing plays.

The app makes its player only when a pick or a resume needs one. A car that connects or browses
makes no player.

On Android, a few more rules apply:

- A pick plays on the player whose session the car controls. That is the newest
  `KitePlayerMediaSession`.
- A newer pick cancels an older one that is still under way.
- From the pick until the item plays or fails, the car shows that the item is loading, and the
  media notification shows buffering. The app therefore stays in the foreground while the player
  stops and opens the new queue.
- A prepare request by id is not answered by the library.
- A voice search with no `MediaRequest.Search` handler plays what the player has loaded, or what
  the resume card saved. The words of the search are ignored, and the library logs that once.

## What the app must do

- Answer `children`, `item` and `pick`. They run on `Dispatchers.Default`, possibly at the same
  time, never on the main thread.
- Answer within 8 seconds. A later answer counts as failed and is dropped.
- Call `notifyChanged(parentId)` when a folder changes. Every car that shows it asks again.
- Give artwork as a local address: a `content:` or `android.resource:` address on Android, and a
  file path, a `file:` address, an asset name or a system symbol name on iOS.
- On Android, register a `MediaRequest.Search` handler for voice requests.
- On iOS, request the CarPlay audio entitlement from Apple and declare the CarPlay scene.

## Set up on Android

1. Subclass `KitePlayerLibraryService`:

   ```kotlin
   class CarService : KitePlayerLibraryService() {
       // Called once per service instance. Android can make the service many times in one
       // process, so return the app's one library object.
       override fun createLibrary(): MediaLibrary = MyLibrary.instance

       // Called on the main thread, only when a pick or a resume finds no player.
       override fun player(): KitePlayer {
           val player = KitePlayer()
           player.attachMediaSession(applicationContext, MediaNotificationOptions(smallIcon = R.drawable.ic_notification))
           return player
       }
   }
   ```

2. Declare it, exported, in place of any `KitePlayerResumptionService`. Keep one browser service
   only, because the media resume card binds the first one it finds. The library service answers
   the resume card too.

   ```xml
   <service android:name=".CarService" android:exported="true">
       <intent-filter>
           <action android:name="android.media.browse.MediaBrowserService" />
       </intent-filter>
   </service>
   <meta-data
       android:name="com.google.android.gms.car.application"
       android:resource="@xml/automotive_app_desc" />
   ```

3. Add `res/xml/automotive_app_desc.xml`:

   ```xml
   <automotiveApp>
       <uses name="media" />
   </automotiveApp>
   ```

4. Declare `KitePlayerMediaService` and its permissions, as
   [Background playback](background-playback.md#set-up-android) shows.

Rules for `player()`:

- It must attach a media session and register the app's request handlers before it returns.
  Otherwise the pick is dropped and logged.
- The app closes the player it made. The service never closes it.

A subclass that overrides `onCreate` or `onDestroy` must call super.

### Who may browse

`acceptsClient(packageName, uid)` decides. By default it lets in:

- the app itself and the system,
- a caller that Android trusts for media control: from Android 9 the system's own check, and
  before Android 9 a caller that holds `MEDIA_CONTENT_CONTROL`,
- Android Auto, the Android Auto simulator, Wear OS, Google and Google Assistant on Android
  Automotive, each by the SHA-256 of its one signing certificate.

Any other app gets no root, so it cannot browse or control the session through this service.
Override `acceptsClient` to let in more apps.

The list of certificates comes from Google's Universal Android Music Player sample as of
2022-12-12, and from the Google Assistant page on developer.android.com. The maintainer checks both
sources at each release.

### The session in a car

The service holds one media session for its whole life, because a car keeps the session token it
got first.

- Each `KitePlayerMediaSession` made while the service runs borrows that session. Its `tag` is then
  ignored.
- The newest session drives the controls. When it closes, the one before it drives again. That
  older player gets the session back, but not its media notification.
- If a session was already open when the service started, the service takes it over, so a car
  that connects during playback controls what plays.
- With no session left, the car shows the item the resume card saved, paused. With nothing saved,
  the car shows no item. A play then resumes the saved item, and a pick or a search calls
  `player()`.

Android Automotive shows no media notification. The session alone shows what plays there.

## Set up on iOS

`kiteplayer-carplay` is an iOS-only module. Add it to `iosMain`, then:

1. Request the CarPlay audio entitlement from Apple at https://developer.apple.com/contact/carplay.
   Add `com.apple.developer.carplay-audio` to the app's entitlements, with a manual provisioning
   profile.
2. Keep one `KitePlayerCarPlay` for the life of the process, in Kotlin:

   ```kotlin
   object AppCar {
       private val car by lazy { KitePlayerCarPlay(MyLibrary.instance, player = { AppPlayer.current() }) }

       fun connect(interfaceController: CPInterfaceController) = car.connect(interfaceController)
       fun disconnect() = car.disconnect()
   }
   ```

3. Forward the CarPlay scene from Swift:

   ```swift
   import CarPlay
   import KotlinModules

   final class CarSceneDelegate: UIResponder, CPTemplateApplicationSceneDelegate {
       func templateApplicationScene(_ scene: CPTemplateApplicationScene,
                                     didConnect interfaceController: CPInterfaceController) {
           AppCar.shared.connect(interfaceController: interfaceController)
       }

       func templateApplicationScene(_ scene: CPTemplateApplicationScene,
                                     didDisconnectInterfaceController interfaceController: CPInterfaceController) {
           AppCar.shared.disconnect()
       }
   }
   ```

4. Declare the scene in `Info.plist`, under `UIApplicationSceneManifest` and
   `UISceneConfigurations`. The phone needs a `UIWindowSceneSessionRoleApplication` entry of its
   own, so the app must use scenes.

   ```xml
   <key>CPTemplateApplicationSceneSessionRoleApplication</key>
   <array>
       <dict>
           <key>UISceneClassName</key>
           <string>CPTemplateApplicationScene</string>
           <key>UISceneConfigurationName</key>
           <string>CarPlay</string>
           <key>UISceneDelegateClassName</key>
           <string>$(PRODUCT_MODULE_NAME).CarSceneDelegate</string>
       </dict>
   </array>
   ```

5. Keep `audio` in `UIBackgroundModes`.

How CarPlay shows the tree:

- The top level shows as tabs when it holds two or more folders and nothing else. Otherwise it is
  one list.
- A node that is a folder and also plays opens a list that starts with a "Play all" row.
- A list keeps to the row, section and tab limits that the car gives at that moment.
- A tapped row spins while its folder loads, or until the picked item plays, fails or 8 seconds
  pass. Then the system's Now Playing screen shows. A refused or failed pick shows an alert.
- `CarPlayLabels` holds the words for loading, empty, failed, the alert and "Play all". Pass
  translated words.

Rules for `player`:

- It runs on the main thread when a pick needs a player.
- It must return a player whose media session is attached with `attachMediaSession()`. Now Playing
  shows what that session publishes.

Write the library in Kotlin. Swift does not enforce Kotlin's abstract members, so a Swift subclass
without `children` or `pick` compiles and ends the process at the first call. From Swift, every
constructor argument must be passed, the ones with defaults too.

## Limits

- At most three browse levels below the top level, on both platforms.
- No paging. Android Auto does not page, and the framework slices a full list for a client that
  asks for a page.
- CarPlay caps the number of rows, sections and tabs. The library reads the caps each time it
  builds a screen.

## Not in this version

Paging, a common search call, error and sign-in states, the queue on the car screen, shuffle and
repeat buttons, CarPlay grids, CarPlay video, and Media3. [`kiteplayer-media3`](media3.md) puts a player
behind the `Player` of Media3, and an app with a `MediaLibraryService` of its own can use it there.

## Proven and not proven on hardware

| What | State |
|---|---|
| Value types, the browse engine, the Android mapping and the session handover | Host tests |
| Picks in the session, the idle state, the caller check and the root answer | Host tests |
| The sample's browse tree | Host tests |
| The Android service with a real `MediaBrowser` | Device test `LibraryBrowseTest` written, not run yet |
| The CarPlay screens, picks and reloads, against a fake car screen | Host test written and compiled, not run yet (CI runs it on the iOS simulator) |
| `kiteplayer-carplay` compiles for the iOS simulator | Built once on a Mac |
| Android Auto | Not proven: needs the Desktop Head Unit with a phone, then a real car |
| Android Automotive | Not proven on hardware |
| CarPlay | Not proven: needs Apple's CarPlay entitlement, then the CarPlay Simulator, then a real car |
| Limits that vary by car | Not proven |
| Bluetooth browsing (AVRCP) | Not proven |
| Wear OS browsing | Not proven |
| The Assistant in a car | Not proven |
| Android 8.0 and 8.1 with the default caller check | Not proven |
| A `MediaLibrary` subclass written in Swift | Not proven |
| A static-framework iOS app that links `kiteplayer-carplay` | Not proven |
