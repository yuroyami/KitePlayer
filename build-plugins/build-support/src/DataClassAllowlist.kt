/* Copyright 2026 yuroyami. Apache License, Version 2.0 (see LICENSE). */

package io.github.yuroyami.kiteplayer.build

import java.io.File

/**
 * Keeps new public data classes out of the published API, unless the allowlist names them (#676).
 *
 * A data class cannot gain a property without a binary break, so `CONTRIBUTING.md` makes a type
 * that can grow a plain class. The check reads the committed ABI dumps of every published module
 * and finds each public class with a `component1` function, which is what a data class has and
 * what a plain class of that rule must not have. Every such class must be on the list in
 * [FILE_NAME]. The dumps are the public API as the ABI check holds it, so the check needs no build.
 */
object DataClassAllowlist {
    const val FILE_NAME: String = "data-class-allowlist.txt"

    private val JVM_CLASS = Regex("""^(?:public|protected)\b.*\bclass\s+(\S+)""")
    private val JVM_COMPONENT = Regex("""\bfun\s+component1[\s(-]""")
    private val KLIB_COMPONENT = Regex("""\bfun\s+component1\(.*//\s+(\S+)\.component1\|""")

    /** The ABI dumps of [modules]: the JVM and Android `.api` files and the `.klib.api` file. */
    fun dumpsOf(repositoryRoot: File, modules: Collection<String>): List<File> = modules.sorted().flatMap { module ->
        val api = repositoryRoot.resolve("$module/api")
        if (!api.isDirectory) emptyList() else api.walkTopDown().filter { it.isFile && it.name.endsWith(".api") }.sortedBy { it.path }.toList()
    }

    /** The qualified names, with `.` between every part, of the classes in [dump] that destructure. */
    fun destructuringClasses(dump: File): Set<String> {
        val found = sortedSetOf<String>()
        if (dump.name.endsWith(".klib.api")) {
            for (line in dump.readLines()) {
                KLIB_COMPONENT.find(line)?.let { found += it.groupValues[1].replace('/', '.') }
            }
        } else {
            var current: String? = null
            for (line in dump.readLines()) {
                JVM_CLASS.find(line)?.let { current = it.groupValues[1].replace('/', '.').replace('$', '.') }
                if (JVM_COMPONENT.containsMatchIn(line)) {
                    found += current ?: throw BuildFailure("${dump.path}: a component1 function outside a class.")
                }
            }
        }
        return found
    }

    /** Reads one qualified class name per line. Blank lines and text after `#` are ignored. */
    fun parse(allowlist: File): Set<String> {
        if (!allowlist.isFile) throw BuildFailure("The data class allowlist is missing: ${allowlist.path}.")
        val names = sortedSetOf<String>()
        allowlist.readLines().forEachIndexed { index, raw ->
            val line = raw.substringBefore('#').trim()
            if (line.isEmpty()) return@forEachIndexed
            if (line.any { it.isWhitespace() } || '/' in line || '$' in line) {
                throw BuildFailure("${allowlist.path}:${index + 1}: expected one qualified class name, found `$raw`.")
            }
            if (!names.add(line)) throw BuildFailure("${allowlist.path}:${index + 1}: `$line` is listed twice.")
        }
        return names
    }

    /** Fails when a class in [dumps] destructures and [allowlist] does not name it. */
    fun check(repositoryRoot: File, dumps: List<File>, allowlist: File, log: (String) -> Unit) {
        if (dumps.isEmpty()) throw BuildFailure("No ABI dumps under the published modules of ${repositoryRoot.path}.")
        val allowed = parse(allowlist)
        val found = sortedMapOf<String, MutableList<String>>()
        for (dump in dumps) {
            val path = dump.relativeTo(repositoryRoot).invariantSeparatorsPath
            for (name in destructuringClasses(dump)) found.getOrPut(name) { mutableListOf() } += path
        }
        val unlisted = found.keys - allowed
        if (unlisted.isNotEmpty()) {
            throw BuildFailure(
                buildString {
                    appendLine("Public classes that destructure, which ${allowlist.name} does not allow:")
                    for (name in unlisted) appendLine("  $name (${found.getValue(name).joinToString()})")
                    appendLine()
                    appendLine("A type that can gain a property must be a plain class with hand-written equals,")
                    appendLine("hashCode, toString and copy, and no componentN: see \"Value types that grow\" in")
                    appendLine("CONTRIBUTING.md. Add a name to ${allowlist.name} only for a value that cannot grow,")
                    appendLine("with its reason, in the same commit.")
                },
            )
        }
        log("public classes that destructure: ${found.size}, all on ${allowlist.name}, across ${dumps.size} dumps")
        val stale = allowed - found.keys
        if (stale.isNotEmpty()) {
            log("listed but no longer a data class (stale lines, removable in a normal commit):")
            for (name in stale) log("  $name")
        }
    }
}
