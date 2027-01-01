package io.github.yuroyami.kiteplayer.internal

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The reader of an HLS interstitial's `X-ASSET-LIST` (#1010). */
class InterstitialAssetListTest {

    @Test
    fun theAssetsComeInOrderWithTheirLengths() {
        val assets = assertNotNullList(
            parseInterstitialAssetList(
                """ { "ASSETS" : [ {"URI":"a\/one.m3u8","DURATION":15.5,"X-EXTRA":[1,true,null]},
                    {"URI":"two.m3u8"}, {"DURATION":3}, {"URI":"café.m3u8","DURATION":-1} ] , "OTHER": {} }""",
            ),
        )
        assertEquals(listOf("a/one.m3u8", "two.m3u8", "café.m3u8"), assets.map { it.uri })
        assertEquals(listOf(15_500_000L, null, null), assets.map { it.durationUs })
    }

    @Test
    fun textThatIsNoListGivesNothing() {
        assertNull(parseInterstitialAssetList(""))
        assertNull(parseInterstitialAssetList("[]"))
        assertNull(parseInterstitialAssetList("""{"ASSETS": [{"DURATION": 1.0}]}"""))
        assertEquals(0, parseInterstitialAssetList("""{"ASSETS": []}""")?.size, "an empty list is a list")
        assertNull(parseInterstitialAssetList("""{"ASSETS": [{"URI": "a"}"""))
        assertNull(parseInterstitialAssetList("""{"ASSETS": [{"URI": "a"}]} trailing"""))
        assertNull(parseInterstitialAssetList("""{"ASSETS": [{"URI": "\q"}]}"""))
    }

    private fun assertNotNullList(list: List<ListedAsset>?): List<ListedAsset> = kotlin.test.assertNotNull(list)

    @Test
    fun aParameterJoinsTheQueryOfAnAddressOnce() {
        assertEquals("https://a.test/l.json?id=1", "https://a.test/l.json".withQuery("id", "1"))
        assertEquals("https://a.test/l.json?b=2&id=1#x", "https://a.test/l.json?b=2#x".withQuery("id", "1"))
        assertEquals("https://a.test/l.json?id=7", "https://a.test/l.json?id=7".withQuery("id", "1"))
        assertEquals("file:///ad.mp4", "file:///ad.mp4".withQuery("id", "1"))
    }

    @Test
    fun aListIsReadToAHundredAssetsAndNotDeeperThanAnyRealOne() {
        val many = (1..500).joinToString(",") { """{"URI":"$it.m3u8"}""" }
        assertEquals(100, parseInterstitialAssetList("""{"ASSETS":[$many]}""")?.size)
        assertNull(parseInterstitialAssetList("""{"X":${"[".repeat(100_000)}"""))
    }
}
