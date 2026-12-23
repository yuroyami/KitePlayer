@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.yuroyami.kiteplayer.output

import kotlin.js.JsAny

/**
 * What the players of this page do to the browser's audio session, `navigator.audioSession`, which
 * Safari has (#1096).
 *
 * Safari gives a page that plays through Web Audio the type `ambient`, which the ring switch of an
 * iPhone mutes and which plays over the sound of another app. A page with a `<video>` element gets
 * `playback`. So when a player starts to play with sound and the page's type is `auto`, the player sets
 * it to `playback`, and sets it back to `auto` when the last player that used it closes. A muted player
 * leaves it alone, so a silent video in the background does not stop the listener's music. A type the
 * page chose itself stays.
 */
public object WebAudioSession {
    /**
     * Whether the players choose the type. True by default. Set it to false before the first play
     * to leave the type to the page. It does not undo a choice already made.
     */
    public var managed: Boolean = true
}

/**
 * Tells the audio session of the page what the device [state] does: [playing] when it was resumed or
 * suspended, [audible] when its volume left or reached zero, and null for what did not change.
 */
internal fun webAudioSessionUse(state: JsAny, playing: Boolean? = null, audible: Boolean? = null) {
    installWebAudioUnlock()
    if (playing != null) webAudioSessionPlaying(state, playing)
    if (audible != null) webAudioSessionAudible(state, audible)
    if (WebAudioSession.managed) webAudioSessionClaim(state)
}

/** The device [state] closed. The last one that chose the type gives it back. */
internal fun webAudioSessionLeave(state: JsAny) {
    installWebAudioUnlock()
    webAudioSessionRelease(state)
}

@JsFun("(s, playing) => { s.playing = playing; }")
private external fun webAudioSessionPlaying(state: JsAny, playing: Boolean)

@JsFun("(s, audible) => { s.silent = !audible; }")
private external fun webAudioSessionAudible(state: JsAny, audible: Boolean)

@JsFun(
    """(s) => {
      const session = globalThis.navigator && globalThis.navigator.audioSession;
      if (!session || s.closed || s.silent || !s.playing) return;
      const users = globalThis.__kiteAudioSessionUsers;
      if (users.size === 0) {
        if (session.type !== 'auto') return;
        try { session.type = 'playback'; } catch (e) { return; }
      }
      users.add(s);
    }""",
)
private external fun webAudioSessionClaim(state: JsAny)

@JsFun(
    """(s) => {
      const users = globalThis.__kiteAudioSessionUsers;
      if (!users.delete(s) || users.size > 0) return;
      const session = globalThis.navigator && globalThis.navigator.audioSession;
      // A type the page chose meanwhile stays.
      if (session && session.type === 'playback') { try { session.type = 'auto'; } catch (e) {} }
    }""",
)
private external fun webAudioSessionRelease(state: JsAny)
