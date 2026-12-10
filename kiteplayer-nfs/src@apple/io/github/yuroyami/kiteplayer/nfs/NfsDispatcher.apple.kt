package io.github.yuroyami.kiteplayer.nfs

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO

internal actual val nfsDispatcher: CoroutineDispatcher get() = Dispatchers.IO
