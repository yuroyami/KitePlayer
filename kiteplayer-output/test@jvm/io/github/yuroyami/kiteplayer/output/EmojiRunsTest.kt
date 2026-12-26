package io.github.yuroyami.kiteplayer.output

import kotlin.test.Test
import kotlin.test.assertEquals

/** A joined emoji is one sign, and one with the colour mark is in colour (#1867). */
class EmojiRunsTest {
    private val family = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67"
    private val rainbowFlag = "\uD83C\uDFF3\uFE0F\u200D\uD83C\uDF08"
    private val redHeart = "\u2764\uFE0F"
    private val flag = "\uD83C\uDDEB\uD83C\uDDF7"
    private val doctor = "\uD83D\uDC69\uD83C\uDFFD\u200D\u2695\uFE0F"
    private val keycap = "1\uFE0F\u20E3"

    @Test
    fun eachEmojiIsOneRun() {
        for (emoji in listOf(family, rainbowFlag, redHeart, flag, doctor, keycap)) {
            assertEquals(listOf(emoji), emojiRuns("ab $emoji cd").map { "ab $emoji cd".substring(it) })
        }
        assertEquals(listOf(family + redHeart), emojiRuns(family + redHeart).map { (family + redHeart).substring(it) })
    }

    @Test
    fun textStaysText() {
        for (text in listOf("", "Hello 123 #1", "\u2764", "\u2764\uFE0E", "a\u200Db", "\u4F60\u597D", "\u00A9 2026")) {
            assertEquals(emptyList(), emojiRuns(text), text)
        }
    }

    /** A joiner at the end, or before a letter, belongs to no emoji. */
    @Test
    fun aJoinerWithNothingToJoinIsLeftOut() {
        assertEquals(listOf(0..1), emojiRuns("\uD83D\uDC68\u200D"))
        assertEquals(listOf(0..1), emojiRuns("\uD83D\uDC68\u200Da"))
    }
}
