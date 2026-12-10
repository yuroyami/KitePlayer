package io.github.yuroyami.kiteplayer.smb

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

internal actual val smbDispatcher: CoroutineDispatcher get() = Dispatchers.IO
