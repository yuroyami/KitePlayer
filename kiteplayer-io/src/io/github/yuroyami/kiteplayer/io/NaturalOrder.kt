package io.github.yuroyami.kiteplayer.io

/**
 * A name as a person sorts it (#1685): episode 2 before episode 10, with no difference between capital and small letters,
 * nor between `é` and `e`, and with a dot, a dash or an underscore read as a space. The name as it is written decides
 * between two that are equal then.
 */
internal class NaturalKey(private val name: String) : Comparable<NaturalKey> {
    private val parts: List<Any> = partsOf(name)

    override fun compareTo(other: NaturalKey): Int {
        for (index in 0 until minOf(parts.size, other.parts.size)) {
            val order = compare(parts[index], other.parts[index])
            if (order != 0) return order
        }
        val length = parts.size.compareTo(other.parts.size)
        return if (length != 0) length else name.compareTo(other.name)
    }

    private fun compare(one: Any, two: Any): Int = when {
        one is Digits && two is Digits -> one.compareTo(two)
        one is Digits -> if (two == SPACE) 1 else -1
        two is Digits -> if (one == SPACE) -1 else 1
        else -> (one as Char).compareTo(two as Char)
    }

    /** A number of any length, without the zeros in front. */
    private class Digits(private val text: String) : Comparable<Digits> {
        override fun compareTo(other: Digits): Int {
            val length = text.length.compareTo(other.text.length)
            return if (length != 0) length else text.compareTo(other.text)
        }
    }

    private companion object {
        const val SPACE = ' '

        fun partsOf(name: String): List<Any> {
            val parts = ArrayList<Any>(name.length)
            var at = 0
            while (at < name.length) {
                val char = name[at]
                if (char.isDigit()) {
                    val from = at
                    while (at < name.length && name[at].isDigit()) at++
                    // The digits of every alphabet, an Arabic or a full width one as well.
                    parts += Digits(name.substring(from, at).map { it.digitToInt().digitToChar() }.joinToString("").trimStart('0'))
                    continue
                }
                at++
                when {
                    char.isWhitespace() || char in "._-" -> if (parts.lastOrNull() != SPACE) parts += SPACE
                    // An accent that stands alone behind its letter, as macOS writes names.
                    char in '\u0300'..'\u036F' -> Unit
                    else -> for (small in char.lowercase()) {
                        when (small) {
                            'ß' -> { parts += 's'; parts += 's' }
                            'æ' -> { parts += 'a'; parts += 'e' }
                            'œ' -> { parts += 'o'; parts += 'e' }
                            in '\u0300'..'\u036F' -> Unit
                            else -> parts += PLAIN[small] ?: small
                        }
                    }
                }
            }
            return parts
        }

        /** A letter with an accent and the one without. */
        val PLAIN: Map<Char, Char> = (
            "àa áa âa ãa äa åa āa ăa ąa çc ćc ĉc ċc čc ďd đd ðd èe ée êe ëe ēe ĕe ėe ęe ěe ĝg ğg ġg ģg ĥh ħh ìi íi îi ïi ĩi īi ĭi įi ıi ĵj ķk ĺl ļl ľl ŀl łl " +
                "ñn ńn ņn ňn òo óo ôo õo öo øo ōo ŏo őo ŕr ŗr řr śs ŝs şs šs șs ţt ťt ŧt țt ùu úu ûu üu ũu ūu ŭu ůu űu ųu ŵw ýy ÿy ŷy źz żz žz ёе йи"
            ).split(' ').associate { it[0] to it[1] }
    }
}
