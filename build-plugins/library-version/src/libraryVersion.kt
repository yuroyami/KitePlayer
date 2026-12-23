/* Copyright 2026 yuroyami. Apache License, Version 2.0 (see LICENSE). */

package io.github.yuroyami.kiteplayer.build.version

import org.jetbrains.amper.plugins.Output
import org.jetbrains.amper.plugins.TaskAction
import java.nio.file.Path

/** Writes the [version] that the module is published with into a constant, so that no release has to edit it. */
@TaskAction
fun writeLibraryVersion(version: String?, @Output sources: Path) {
    requireNotNull(version) { "library.module-template.yaml sets no settings.publishing.version" }
    val file = sources.toFile().resolve("LibraryVersion.kt")
    file.parentFile.mkdirs()
    file.writeText(
        """
        package io.github.yuroyami.kiteplayer.internal

        /** Written by build-plugins/library-version from library.module-template.yaml. */
        internal const val LIBRARY_VERSION: String = "$version"

        """.trimIndent(),
    )
}
