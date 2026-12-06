package io.github.yuroyami.kiteplayer.ffmpeg

// FFmpeg registers VideoToolbox's VP9 decoder on macOS only (`!TARGET_OS_IPHONE` in videotoolbox.c), and KiteFFmpeg builds vp9_videotoolbox for macOS only.
internal actual val videoToolboxDecodesVp9: Boolean = false
