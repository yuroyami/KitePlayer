@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.yuroyami.kiteplayer.output

import kotlin.js.JsAny
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

@JsFun(
    """(type) => {
      globalThis.__kiteTestNavigator = Object.getOwnPropertyDescriptor(globalThis, 'navigator');
      Object.defineProperty(globalThis, 'navigator', { value: { audioSession: { type: type } }, configurable: true, writable: true });
    }""",
)
private external fun fakeAudioSession(type: String)

@JsFun(
    """() => {
      const saved = globalThis.__kiteTestNavigator;
      if (saved) Object.defineProperty(globalThis, 'navigator', saved); else delete globalThis.navigator;
    }""",
)
private external fun restoreNavigator()

@JsFun("() => globalThis.navigator.audioSession.type")
private external fun sessionType(): String

@JsFun("(type) => { globalThis.navigator.audioSession.type = type; }")
private external fun chooseType(type: String)

@JsFun("() => { globalThis.navigator = {}; }")
private external fun noAudioSession()

@JsFun("() => ({ paused: false, closed: false })")
private external fun deviceState(): JsAny

/** The page's audio session is `playback` while a player with sound uses it (#1096). */
class WebAudioSessionTest {
    @BeforeTest
    fun fake(): Unit = fakeAudioSession("auto")

    @AfterTest
    fun restore() {
        WebAudioSession.managed = true
        restoreNavigator()
    }

    @Test
    fun theFirstPlayWithSoundAsksForPlaybackAndTheLastCloseGivesItBack() {
        val first = deviceState()
        val second = deviceState()
        webAudioSessionUse(first, audible = true)
        assertEquals("auto", sessionType(), "nothing plays yet")
        webAudioSessionUse(first, playing = true)
        assertEquals("playback", sessionType())
        webAudioSessionUse(second, playing = true)
        webAudioSessionLeave(first)
        assertEquals("playback", sessionType(), "the second player still uses it")
        webAudioSessionLeave(second)
        assertEquals("auto", sessionType())
    }

    @Test
    fun aMutedPlayerLeavesTheMusicOfOtherAppsAlone() {
        val device = deviceState()
        webAudioSessionUse(device, audible = false)
        webAudioSessionUse(device, playing = true)
        assertEquals("auto", sessionType())
        webAudioSessionUse(device, audible = true)
        assertEquals("playback", sessionType(), "the sound came on while it plays")
        webAudioSessionLeave(device)
    }

    @Test
    fun aTypeThePageChoseStays() {
        chooseType("transient")
        val device = deviceState()
        webAudioSessionUse(device, playing = true)
        webAudioSessionLeave(device)
        assertEquals("transient", sessionType())
    }

    @Test
    fun anAppCanTurnItOffAndABrowserWithoutItIsFine() {
        val device = deviceState()
        WebAudioSession.managed = false
        webAudioSessionUse(device, playing = true)
        assertEquals("auto", sessionType())
        WebAudioSession.managed = true
        noAudioSession()
        webAudioSessionUse(device, playing = true)
        webAudioSessionLeave(device)
    }
}
