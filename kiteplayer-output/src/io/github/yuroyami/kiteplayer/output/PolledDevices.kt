package io.github.yuroyami.kiteplayer.output

import io.github.yuroyami.kiteplayer.AudioOutputDevice
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * [list], asked again every [every] while collected, and given on when it changed (#1182).
 * `javax.sound` has no notice of a device that comes or goes, and a menu can wait two seconds.
 */
internal fun polledDevices(
    list: () -> List<AudioOutputDevice>,
    every: Duration = 2.seconds,
    on: CoroutineDispatcher = Dispatchers.Default,
): Flow<List<AudioOutputDevice>> = flow {
    while (true) {
        emit(list())
        delay(every)
    }
}.distinctUntilChanged().flowOn(on)
