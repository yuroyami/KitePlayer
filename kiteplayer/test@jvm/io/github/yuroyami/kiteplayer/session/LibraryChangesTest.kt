package io.github.yuroyami.kiteplayer.session

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals

/** `notifyChanged` from several threads at once reaches a host once per call. */
class LibraryChangesTest {

    private class Empty : MediaLibrary() {
        override suspend fun children(parentId: String, request: LibraryRequest): LibraryLoad = LibraryLoad.Loaded(emptyList())
        override suspend fun pick(id: String): LibraryPick = LibraryPick.Refused()
    }

    @Test
    fun everyCallFromEveryThreadArrives() = runBlocking {
        val library = Empty()
        val received = Channel<String>(Channel.UNLIMITED)
        val subscribed = CompletableDeferred<Unit>()
        val collector = launch(Dispatchers.Default) {
            library.changedParents.onSubscription { subscribed.complete(Unit) }.collect { received.send(it) }
        }
        subscribed.await()
        val threads = (0 until 8).map { t -> thread { repeat(8) { library.notifyChanged("folder:$t:$it") } } }
        threads.forEach { it.join() }
        val ids = withTimeout(10_000) { List(64) { received.receive() } }
        collector.cancel()
        assertEquals(64, ids.toSet().size)
    }
}
