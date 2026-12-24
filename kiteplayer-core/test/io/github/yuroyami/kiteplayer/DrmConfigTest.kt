package io.github.yuroyami.kiteplayer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class DrmConfigTest {

    private val id = "9eb4050de44b4802932e27d75083e266"
    private val uuid = "9EB4050D-E44B-4802-932E-27D75083E266"
    private val key = "166634c675823c235a4a9446fad52e4d"
    private val otherId = "00000000000000000000000000000001"

    private fun assertShowsNone(refused: IllegalArgumentException, texts: List<String>) {
        for (text in texts.filter { it.isNotEmpty() }) {
            assertFalse(text in refused.message.orEmpty(), "the message shows '$text': ${refused.message}")
        }
    }

    @Test
    fun anIdIsTakenAsDigitsAndAsAUuid() {
        assertEquals(mapOf(id to key), DrmConfig(mapOf(id to key)).keys)
        assertEquals(mapOf(uuid to key.uppercase()), DrmConfig(mapOf(uuid to key.uppercase())).keys)
        assertEquals(emptyMap(), DrmConfig().keys)
    }

    @Test
    fun anIdThatIsNotSixteenBytesIsRefusedByItsPlace() {
        for (wrong in listOf("", "abc", id.dropLast(1), id + "0", "g" + id.drop(1), "0x" + id.drop(2), uuid.replace("-", "") + "-", "9eb4-050de44b4802932e27d75083e266")) {
            val refused = assertFailsWith<IllegalArgumentException>("'$wrong' was taken") { DrmConfig(mapOf(otherId to key, wrong to key)) }
            assertTrue("the key id of entry 2 " in refused.message.orEmpty(), "${refused.message}")
            assertShowsNone(refused, listOf(wrong, key))
        }
    }

    @Test
    fun aKeyThatIsNotSixteenBytesIsRefusedWithoutBeingShown() {
        for (wrong in listOf("166634c6", key + "00", "g" + key.drop(1), "166634c6-7582-3c23-5a4a-9446fad52e4d")) {
            val refused = assertFailsWith<IllegalArgumentException>("'$wrong' was taken") { DrmConfig(mapOf(id to wrong)) }
            assertTrue("the key of entry 1 " in refused.message.orEmpty(), "${refused.message}")
            assertShowsNone(refused, listOf(id, wrong))
        }
    }

    @Test
    fun oneIdInTwoSpellingsIsRefused() {
        val refused = assertFailsWith<IllegalArgumentException> { DrmConfig(mapOf(id to key, uuid to key)) }
        assertTrue("entry 2 " in refused.message.orEmpty(), "${refused.message}")
        assertShowsNone(refused, listOf(id, uuid, key))
    }

    @Test
    fun aKeyGivenInThePlaceOfItsIdIsNotShown() {
        val swapped = assertFailsWith<IllegalArgumentException> { DrmConfig(mapOf(key to uuid)) }
        assertShowsNone(swapped, listOf(key, uuid))
        val keyInBase64 = "FmY0xnWCPCNaSpRG+tUuTQ=="
        val idInBase64 = "nrQFDeRLSAKTLifXUIPiZg=="
        for (entry in listOf(keyInBase64 to idInBase64, idInBase64 to keyInBase64)) {
            val refused = assertFailsWith<IllegalArgumentException> { DrmConfig(mapOf(entry)) }
            assertShowsNone(refused, listOf(keyInBase64, idInBase64))
        }
    }

    @Test
    fun itComparesAndCopiesByItsKeys() {
        val config = DrmConfig(mapOf(id to key))
        assertEquals(DrmConfig(mapOf(id to key)), config)
        assertEquals(DrmConfig(mapOf(id to key)).hashCode(), config.hashCode())
        assertEquals(config, config.copy())
        assertEquals(DrmConfig(), config.copy(keys = emptyMap()))
        assertNotEquals(DrmConfig(), config)
        assertNotEquals(MediaItem("film.mp4"), MediaItem("film.mp4", drm = config))
        assertEquals(config, MediaItem("film.mp4", drm = config).copy(title = "Film").drm)
    }
}
