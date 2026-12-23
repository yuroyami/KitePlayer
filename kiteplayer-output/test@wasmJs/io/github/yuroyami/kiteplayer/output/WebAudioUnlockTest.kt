@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.yuroyami.kiteplayer.output

import kotlin.js.JsAny
import kotlin.test.Test
import kotlin.test.assertEquals

/** A fake device state: a context in [contextState] that counts the resumes it is asked for. */
@JsFun("(contextState, paused, closed) => ({ paused: paused, closed: closed, ctx: { state: contextState, resumes: 0, resume() { this.resumes++; return Promise.resolve(); } } })")
private external fun fakeDevice(contextState: String, paused: Boolean, closed: Boolean): JsAny

@JsFun("(s) => s.ctx.resumes")
private external fun resumesOf(state: JsAny): Int

/** A gesture on the page resumes the audio a browser holds back, but never a paused player's (#910). */
class WebAudioUnlockTest {

    private fun resumesAfterGesture(contextState: String, paused: Boolean = false, closed: Boolean = false): Int {
        val device = fakeDevice(contextState, paused, closed)
        webAudioUnlock(device)
        return resumesOf(device)
    }

    @Test
    fun aGestureResumesASuspendedContext() {
        assertEquals(1, resumesAfterGesture("suspended"))
    }

    /** Safari on iOS leaves the context `interrupted` after a call or another app (#1214). */
    @Test
    fun aGestureResumesAnInterruptedContext() {
        assertEquals(1, resumesAfterGesture("interrupted"))
        assertEquals(0, resumesAfterGesture("interrupted", paused = true))
    }

    @Test
    fun aGestureLeavesAPausedPlayerSilent() {
        assertEquals(0, resumesAfterGesture("suspended", paused = true), "what was left queued would play")
    }

    @Test
    fun aGestureLeavesARunningOrClosedContextAlone() {
        assertEquals(0, resumesAfterGesture("running"))
        assertEquals(0, resumesAfterGesture("closed"))
        assertEquals(0, resumesAfterGesture("suspended", closed = true))
    }
}

@JsFun("() => { const d = globalThis.document; if (d) d.dispatchEvent(new Event('pointerdown')); }")
private external fun dispatchPointerDown()

/** The real device's setup, its gesture listener and its close run in a browser; Node has no Web Audio. */
class WebAudioDeviceSmokeTest {
    @Test
    fun aRealDeviceTakesAGestureAndClosesCleanly() = kotlinx.coroutines.test.runTest {
        val device = WebAudioWorkletDevice.createOrNull(requestedChannels = 2, blockFrames = 512) ?: return@runTest
        dispatchPointerDown()
        device.suspendPlayback()
        dispatchPointerDown()
        device.close()
        dispatchPointerDown()
    }
}

/**
 * One device whose context is running, and the steps a page goes through with it. A browser's own
 * `document` says for that time what the test sets. Node has none, so a fake one stands in.
 */
@JsFun(
    """(watch) => {
      const real = globalThis.document;
      const doc = real || new EventTarget();
      Object.defineProperty(doc, 'visibilityState', { value: 'visible', configurable: true, writable: true });
      const ctx = new EventTarget();
      ctx.state = 'running';
      ctx.resumes = 0;
      ctx.resume = () => { ctx.resumes++; return Promise.resolve(); };
      const s = { ctx: ctx, paused: false, closed: false };
      const seen = [];
      if (!real) globalThis.document = doc;
      try {
        watch(s);
        ctx.state = 'interrupted'; doc.visibilityState = 'hidden';
        ctx.dispatchEvent(new Event('statechange')); seen.push(ctx.resumes);
        doc.visibilityState = 'visible';
        doc.dispatchEvent(new Event('visibilitychange')); seen.push(ctx.resumes);
        ctx.dispatchEvent(new Event('statechange')); seen.push(ctx.resumes);
        ctx.state = 'running';
        ctx.dispatchEvent(new Event('statechange')); seen.push(ctx.resumes);
        globalThis.__kiteAudioUnwatch(s);
        ctx.state = 'interrupted';
        doc.dispatchEvent(new Event('visibilitychange')); doc.dispatchEvent(new Event('pointerdown')); seen.push(ctx.resumes);
      } finally {
        delete doc.visibilityState;
        if (!real) delete globalThis.document;
      }
      return seen.join(' ');
    }""",
)
private external fun interruptedAndBack(watch: (JsAny) -> Unit): String

@JsFun("(s) => globalThis.__kiteAudioWatch(s)")
private external fun watchDevice(state: JsAny)

/** The page brings an interrupted context back by itself once it is visible again (#1214). */
class WebAudioInterruptionTest {
    @Test
    fun aVisiblePageResumesAnInterruptedContext() {
        installWebAudioUnlock()
        assertEquals("0 1 2 2 2", interruptedAndBack { watchDevice(it) })
    }
}
