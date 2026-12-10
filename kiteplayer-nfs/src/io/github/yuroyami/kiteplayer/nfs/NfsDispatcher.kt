package io.github.yuroyami.kiteplayer.nfs

import kotlinx.coroutines.CoroutineDispatcher

/** The dispatcher for the blocking socket loop of each reader: the platform's IO pool. */
internal expect val nfsDispatcher: CoroutineDispatcher
