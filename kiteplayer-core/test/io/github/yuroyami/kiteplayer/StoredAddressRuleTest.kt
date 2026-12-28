package io.github.yuroyami.kiteplayer

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class StoredAddressRuleTest {
    @Test
    fun namedPartsOfTheQueryAreLeftOut() {
        val rule = StoredAddressRule.withoutQueryParts("sig", "end")
        val names = listOf(
            "http://a.test/f.ts" to "http://a.test/f.ts",
            "http://a.test/f.ts?sig=1&end=2" to "http://a.test/f.ts",
            "http://a.test/f.ts?film=7&sig=a=b&q=hd&end" to "http://a.test/f.ts?film=7&q=hd",
            "http://a.test/f.ts?Sig=1&signature=2" to "http://a.test/f.ts?Sig=1&signature=2",
            "http://a.test/f.ts?film=7&sig=1#t=5?x" to "http://a.test/f.ts?film=7",
        )
        for ((address, name) in names) assertEquals(name, rule.nameOf(address), address)
        assertFailsWith<IllegalArgumentException> { StoredAddressRule.withoutQueryParts() }
    }
}
