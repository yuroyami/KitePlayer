package io.github.yuroyami.kiteplayer.nfs

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

internal actual val nfsDispatcher: CoroutineDispatcher get() = Dispatchers.IO
