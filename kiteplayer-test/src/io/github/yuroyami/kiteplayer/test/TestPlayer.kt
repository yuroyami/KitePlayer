package io.github.yuroyami.kiteplayer.test

import io.github.yuroyami.kiteplayer.KitePlayer
import io.github.yuroyami.kiteplayer.MediaItem
import io.github.yuroyami.kiteplayer.Backends
import io.github.yuroyami.kiteplayer.PlayerConfig
import io.github.yuroyami.kiteplayer.playerOn
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlin.time.Duration

/**
 * A real [KitePlayer] for the tests of an app, on made-up media and on the time of [scope]. It reads no
 * file, opens no sound device and loads no native library, so an hour of a film takes moments.
 *
 * ```kotlin
 * @Test
 * fun theScreenSaysThatTheFilmIsMissing() = runTest {
 *     val test = TestPlayer(this)
 *     test.put("https://cdn.example/film.mp4", TestMedia(failsToOpen = SourceFailureReason.NotFound))
 *     val model = FilmViewModel(test.player)
 *     model.show("https://cdn.example/film.mp4")
 *     test.run(1.seconds)
 *     assertEquals("This film is gone", model.message.value)
 * }
 * ```
 *
 * Time stands still until the test moves it with [run]. Do not use `advanceUntilIdle`: a player that plays
 * is never idle. The player closes with [scope], or earlier with [KitePlayer.close].
 *
 * [config] is the configuration of the player. Its backends are replaced.
 */
public class TestPlayer(private val scope: TestScope, config: PlayerConfig = PlayerConfig()) {

    private val media = mutableMapOf<String, TestMedia>()

    /** What the player finds at an address that [put] did not name. */
    public var otherMedia: TestMedia = TestMedia()

    private val waits = MutableStateFlow(false)

    /**
     * True keeps the player from reading more, as a network that stands still does. It plays what it read
     * already, then waits for data, and goes on when this is false again.
     */
    public var waitsForData: Boolean by waits::value

    private val device = TestDevice(scope)

    /** The items that the player opened, oldest first, with those it opened ahead. */
    public val opened: List<MediaItem> get() = backend.opened.toList()

    private val backend = TestBackend(waits) { media[it.uri] ?: otherMedia }

    /** The player under test. Hand it to the code of the app. */
    public val player: KitePlayer = playerOn(
        StandardTestDispatcher(scope.testScheduler),
        scope.backgroundScope.coroutineContext[Job],
        // The media is made up at a network address too, so nothing is to be read there.
        config.copy(backends = Backends(backend, device), network = config.network.copy(autoResolve = false)),
    )

    /** Puts [item] at the address [uri]. */
    public fun put(uri: String, item: TestMedia) {
        media[uri] = item
    }

    /**
     * Opens [items] and plays them, without waiting for either. For a test that is about what follows; code
     * of the app that opens its own media does not need it.
     */
    public fun play(vararg items: MediaItem) {
        require(items.isNotEmpty()) { "name an item to play" }
        scope.backgroundScope.launch {
            // An item that cannot be opened is what the test looks for, in the state of the player.
            if (runCatching { player.openQueue(items.toList()) }.isSuccess) player.play()
        }
    }

    /** Moves the time of the test on by [time], in which the player does all that it would do. */
    public fun run(time: Duration) {
        scope.testScheduler.advanceTimeBy(time)
        scope.testScheduler.runCurrent()
    }
}
