package io.github.yuroyami.kiteplayer.ffmpeg

import io.github.yuroyami.kiteplayer.spi.tagLettersOf
import io.github.yuroyami.kiteplayer.subtitle.EastAsianText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Which song titles are read in another encoding, and which stay as they are (#1822). */
class TagLettersTest {

    private fun letters(vararg texts: String, encoding: String? = null, language: String? = null) =
        tagLettersOf(texts.toList(), encoding, language, EastAsianText::decode)

    private fun read(text: String, vararg beside: String, encoding: String? = null): String =
        assertNotNull(letters(text, *beside, encoding = encoding), "nothing changed in $text")(text)

    @Test
    fun oldTitlesGetTheirLetters() {
        assertEquals("Группа крови", read("Ãðóïïà êðîâè"))
        assertEquals("Ζορμπάς", read("ÆïñìðÜò"))
        assertEquals("上を向いて歩こう", read("\u008F\u00E3\u0082\u00F0\u008C\u00FC\u0082\u00A2\u0082\u00C4\u0095\u00E0\u0082\u00B1\u0082\u00A4"))
    }

    @Test
    fun czechTitlesGetTheirLetters() {
        assertEquals("Antonín Dvořák", read("Antonín Dvoøák", "Novosvìtská nº 9"))
        assertEquals("Jiří Dvořák", read("Jiøí Dvoøák", "Píseò o pøíteli"))
        assertEquals("Píseň o příteli", read("Píseò o pøíteli", "© 1996 Bonton"))
    }

    @Test
    fun aTitleThatIsUtf8IsReadAsThat() {
        assertEquals("Группа", read("Ð\u0093Ñ\u0080Ñ\u0083Ð¿Ð¿Ð°"))
        assertEquals("Für Elise", read("FÃ¼r Elise"))
    }

    @Test
    fun marksOfWindowsAreReadInAnyTitle() {
        assertEquals("Don’t “Stop”", read("Don\u0092t \u0093Stop\u0094"))
        assertEquals("Café – Bar", read("Café \u0096 Bar"))
    }

    /** One word is not enough for a guess, and the artist beside it is. */
    @Test
    fun theTagsOfAFileAreReadTogether() {
        assertNull(letters("Êèíî"))
        assertEquals("Кино", read("Êèíî", "Çâåçäà ïî èìåíè Ñîëíöå"))
    }

    @Test
    fun aNamedEncodingIsUsedWithNoGuess() {
        assertEquals("Кино", read("Êèíî", encoding = "cp1251"))
        assertNull(letters("Für Элиза", "Plain", encoding = "windows-1251"))
    }

    @Test
    fun westernTitlesStayAsTheyAre() {
        val titles = """
            Für Elise|Ludwig van Beethoven
            Café del Mar|José Padilla
            La Vie en Rose|Édith Piaf
            Été 67
            Ça plane pour moi|Plastic Bertrand
            Où sont les femmes ?|Patrick Juvet
            À la claire fontaine
            Françoise Hardy|Tous les garçons et les filles|Âge tendre
            À l'envers, à l'endroit|Noir Désir|Tostaky
            Die Ärzte|Männer sind Schweine
            Über sieben Brücken mußt du gehn|Karat
            Motörhead|Ace of Spades
            Mötley Crüe|Shout at the Devil
            Queensrÿche|Silent Lucidity
            Sigur Rós|Ágætis byrjun|Svefn-g-englar
            Þursaflokkurinn|Þögn
            Mugison|Ég er ekki alveg nógu
            Røyksopp|Eple
            Kaizers Orchestra|Bøn fra helvete|Ompa til du dør
            Åge Aleksandersen|Levva livet
            Kim Larsen|Kvinde min|Værsgo
            Håkan Hellström|Känn ingen sorg för mig Göteborg
            Hassisen Kone|Täältä tullaan Venäjä
            Maná|¿Dónde jugarán los niños?
            Alejandro Sanz|Corazón partío
            João Gilberto|O amor, o sorriso e a flor
            Gilberto Gil|Não chore mais
            Amália Rodrigues|Coração independente
            Andrea Bocelli|Città vuota|Così è la vita
            Béla Bartók|Magyar képek
            © 1998 Sony|Greatest Hits
            50° North|±1|½ Mix
            Sinfonia nº 9|Ludwig van Beethoven
            Mambo Nº 5|Lou Bega
            1ª parte|Volumen 1º|Banda Sonora
            Danza Húngara nº 5|Brahms
            Jørn Lande|Río
            José González|Røst
            Café Rygekupé|Rasmus Nøhr
            Più bella cosa|Eros Ramazzotti|© 1996 BMG Ricordi
            Così celeste|Zucchero|© 1995 Polydor
            Où va le monde|La Femme|© 2016 Disque Pointu
            Où va le monde|® La Femme
            Perché no|Lucio Battisti|(© 1977 Numero Uno)
            Così celeste|Zucchero|©1995 Polydor
            £1|¡Hola!
            § 1|·
            São Tomé ja Príncipe|Süüria|Prantsuse Lõunaalad|Türkmenistan|Türgi
            Ø
            Él
            ß
        """.trimIndent().lines().map { it.split('|') }
        for (file in titles) {
            assertNull(letters(*file.toTypedArray()), "changed $file")
            for (title in file) assertNull(letters(title), "changed $title alone")
        }
    }
}
