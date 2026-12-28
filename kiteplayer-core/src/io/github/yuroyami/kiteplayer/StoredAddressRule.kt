package io.github.yuroyami.kiteplayer

/**
 * Says which addresses mean the same file to a [SegmentStore] (#1761), for a service that signs its addresses anew each
 * time. The store then finds a segment or a download again although the signature is another one.
 *
 * The transport asks for each address before it looks into the store: segments, and for a download the playlists, the
 * keys and the address of the item too. Requests always go to the full address.
 *
 * **Two files must never get one name.** The player would show the wrong film, or bytes of one film inside another. So
 * take out only what is another value for the same file, and keep the host, the path and every part of the query that
 * chooses a file, a quality or a user.
 *
 * Use one rule for a store from its first use on. What was stored under another rule, or under none, is not found again.
 */
public fun interface StoredAddressRule {
    /**
     * The name for [address], which can be any text that is not empty. It has to be the same text for the same address
     * each time, and it is called from any thread.
     */
    public fun nameOf(address: String): String

    public companion object {
        /**
         * The rule that leaves out the parts of the query called [names], such as `Expires`, `Signature` and
         * `Key-Pair-Id`. Capital letters count. The other parts stay as they are, in their order.
         *
         * @throws IllegalArgumentException when [names] is empty.
         */
        @kotlin.jvm.JvmStatic
        @Throws(IllegalArgumentException::class)
        public fun withoutQueryParts(vararg names: String): StoredAddressRule {
            require(names.isNotEmpty()) { "name at least one part of the query to leave out" }
            val left = names.toSet()
            return StoredAddressRule { address ->
                val query = address.substringBefore('#').substringAfter('?', "")
                if (query.isEmpty()) return@StoredAddressRule address
                val kept = query.split('&').filter { it.substringBefore('=') !in left }
                address.substringBefore('?') + if (kept.isEmpty()) "" else kept.joinToString("&", prefix = "?")
            }
        }
    }
}
