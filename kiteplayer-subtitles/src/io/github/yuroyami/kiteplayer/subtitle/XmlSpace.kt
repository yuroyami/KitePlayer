package io.github.yuroyami.kiteplayer.subtitle

/**
 * White space as XML 1.0 defines it: the space, the tab, the carriage return and the line feed. An
 * ideographic space (U+3000), which indents a line of Japanese, and a no-break space are characters
 * of the text (#1359). `trim()` and `\s` take some of them for white space, and which ones depends
 * on the platform.
 */
internal fun isXmlSpace(char: Char): Boolean = char == ' ' || char == '\t' || char == '\r' || char == '\n'

/** Whether [text] is empty or holds only white space, as [isXmlSpace] has it. */
internal fun isXmlBlank(text: String): Boolean = text.all(::isXmlSpace)
