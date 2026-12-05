package io.github.yuroyami.kiteplayer.srt

import kotlinx.coroutines.CoroutineDispatcher

/** The dispatcher for the blocking socket loop of each receiver: the platform's IO pool. */
internal expect val srtDispatcher: CoroutineDispatcher
