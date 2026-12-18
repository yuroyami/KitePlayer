package io.github.yuroyami.kiteplayer.ffmpeg

// FFmpeg registers VideoToolbox's VP9 decoder on macOS only (`!TARGET_OS_IPHONE` in videotoolbox.c, and tvOS sets TARGET_OS_IPHONE).
internal actual val videoToolboxDecodesVp9: Boolean = false
