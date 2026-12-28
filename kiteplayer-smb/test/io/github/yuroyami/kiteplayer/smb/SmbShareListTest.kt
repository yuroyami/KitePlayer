package io.github.yuroyami.kiteplayer.smb

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** A server's list of shares, whole and broken (#1566). */
class SmbShareListTest {

    private fun LeWriter.text(value: String) = u32(value.length + 1).u32(0).u32(value.length + 1).bytes("$value\u0000".utf16le()).align(4)

    private fun answer(status: Int = 0): ByteArray = LeWriter()
        .u32(1).u32(1).u32(1).u32(3).u32(2).u32(3)
        .u32(3).u32(0).u32(4).u32(5).u32(1).u32(6).u32(7).u32(0x80000003.toInt()).u32(0)
        .text("Films é").text("").text("Printer").text("odd").text("IPC$")
        .u32(3).u32(0).u32(status).toByteArray()

    @Test
    fun onlyFoldersOfFilesAreShares() = assertEquals(listOf("Films é"), SmbShareList.shares(answer()).map { it.name })

    @Test
    fun aRefusalIsNoEmptyList() {
        assertEquals(SmbClient.STATUS_ACCESS_DENIED, assertFailsWith<SmbStatusException> { SmbShareList.shares(answer(status = 5)) }.status)
        val _ = assertFailsWith<SmbRefusedException> { SmbShareList.shares(answer(status = 87)) }
    }

    @Test
    fun aBrokenListEndsInAnErrorOfTheReader() {
        val whole = answer()
        val random = Random(1566)
        fun survives(bytes: ByteArray) {
            try {
                val _ = SmbShareList.shares(bytes)
            } catch (_: SmbProtocolException) {
            } catch (_: SmbRefusedException) {
            } catch (_: SmbStatusException) {
            }
        }
        for (size in whole.indices) survives(whole.copyOf(size))
        repeat(20_000) { survives(whole.copyOf().also { bytes -> repeat(random.nextInt(1, 5)) { bytes[random.nextInt(bytes.size)] = random.nextInt().toByte() } }) }
        for (size in 16 until 40) {
            val piece = ByteArray(size) { random.nextInt().toByte() }
            piece[2] = 2
            try {
                val _ = SmbShareList.payload(piece)
            } catch (_: SmbProtocolException) {
            }
        }
    }
}
