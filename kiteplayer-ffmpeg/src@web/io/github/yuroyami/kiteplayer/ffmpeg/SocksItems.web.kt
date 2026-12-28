package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.NetworkProxy

// A web page has no sockets, and the browser's own proxy carries what it asks for.
internal actual fun openProxyRelay(server: StreamServer, proxy: NetworkProxy): ProxyRelay? = null
