@file:OptIn(ExperimentalForeignApi::class)

package io.github.yuroyami.kiteplayer.srt

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.toKString
import kotlinx.cinterop.value
import platform.Foundation.NSFileHandle
import platform.Foundation.NSTask
import platform.Foundation.NSURL
import platform.Foundation.fileHandleWithNullDevice
import platform.posix.AF_INET
import platform.posix.SOCK_DGRAM
import platform.posix.bind
import platform.posix.close
import platform.posix.getenv
import platform.posix.getsockname
import platform.posix.sockaddr
import platform.posix.sockaddr_in
import platform.posix.socket
import platform.posix.socklen_tVar
import platform.posix.usleep

// Kotlin/Native has no posix_spawn binding on macOS, so a test starts its tools through NSTask.
internal actual fun startProcess(command: List<String>): TestProcess {
    val task = NSTask()
    task.setExecutableURL(NSURL.fileURLWithPath("/usr/bin/env"))
    task.setArguments(command)
    task.setStandardOutput(NSFileHandle.fileHandleWithNullDevice())
    task.setStandardError(NSFileHandle.fileHandleWithNullDevice())
    check(task.launchAndReturnError(null)) { "Cannot start ${command[0]}" }
    return object : TestProcess {
        override fun stop() {
            if (!task.isRunning()) return
            task.terminate()
            repeat(50) {
                if (!task.isRunning()) return
                usleep(100_000u)
            }
            platform.posix.kill(task.processIdentifier, platform.posix.SIGKILL)
        }
    }
}

internal actual fun freeUdpPort(): Int = memScoped {
    val fd = socket(AF_INET, SOCK_DGRAM, 0)
    check(fd >= 0) { "Cannot open a UDP socket" }
    try {
        val address = alloc<sockaddr_in>()
        address.sin_family = AF_INET.convert()
        address.sin_port = 0u
        // 127.0.0.1 in network order on a little-endian Mac.
        address.sin_addr.s_addr = 0x0100007Fu
        check(bind(fd, address.ptr.reinterpret<sockaddr>(), sizeOf<sockaddr_in>().convert()) == 0) { "Cannot bind a UDP socket" }
        val length = alloc<socklen_tVar>().apply { value = sizeOf<sockaddr_in>().convert() }
        check(getsockname(fd, address.ptr.reinterpret<sockaddr>(), length.ptr) == 0) { "Cannot read the UDP port" }
        val port = address.sin_port.toInt()
        ((port and 0xFF) shl 8) or (port ushr 8)
    } finally {
        close(fd)
    }
}

internal actual fun testMediaDirectory(): String =
    getenv("KITEPLAYER_TESTMEDIA")?.toKString() ?: error("KITEPLAYER_TESTMEDIA is not set: source scripts/test-env.sh first")
