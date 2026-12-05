package io.github.yuroyami.kiteplayer.srt

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO

internal actual val srtDispatcher: CoroutineDispatcher get() = Dispatchers.IO
