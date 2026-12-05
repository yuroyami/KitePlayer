package io.github.yuroyami.kiteplayer.srt

/** A child process that a test started. */
internal interface TestProcess {
    /** Ends the process and waits for it. */
    fun stop()
}

/** Starts [command], found on the PATH, with its output thrown away. */
internal expect fun startProcess(command: List<String>): TestProcess

/** A UDP port on loopback that nothing uses right now. */
internal expect fun freeUdpPort(): Int

/** The folder of the clips that scripts/testmedia.sh makes. */
internal expect fun testMediaDirectory(): String
