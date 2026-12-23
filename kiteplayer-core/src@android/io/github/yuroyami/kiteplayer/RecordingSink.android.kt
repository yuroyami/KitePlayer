package io.github.yuroyami.kiteplayer

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants

/**
 * A place to record into that writes to [descriptor], from the start (#1328). Open it with
 * `ContentResolver.openFileDescriptor(uri, "rwt")` for a document the user picked or a `MediaStore`
 * entry. A pipe works too, and gets a file with no index and no length.
 *
 * The sink owns [descriptor] and closes it when the recording ends. [name] is what a
 * [PlaybackWarning.RecordingStopped] calls the place.
 */
public fun recordingSink(descriptor: ParcelFileDescriptor, name: String = "the recording"): RecordingSink =
    DescriptorRecordingSink(descriptor, name)

private class DescriptorRecordingSink(
    private val descriptor: ParcelFileDescriptor,
    override val name: String,
) : RecordingSink {
    override val seekable: Boolean = try {
        OsConstants.S_ISREG(Os.fstat(descriptor.fileDescriptor).st_mode)
    } catch (_: ErrnoException) {
        false
    }

    override fun write(from: ByteArray, offset: Int, length: Int) {
        var done = 0
        // A write may take a part only, for example into a pipe.
        while (done < length) done += Os.write(descriptor.fileDescriptor, from, offset + done, length - done)
    }

    override fun seek(position: Long) {
        Os.lseek(descriptor.fileDescriptor, position, OsConstants.SEEK_SET)
    }

    override fun close() {
        descriptor.close()
    }
}
