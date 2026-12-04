package io.github.yuroyami.kiteplayer.session

import io.github.yuroyami.kiteplayer.ValueTypeContract
import kotlin.test.Test

// The Android-only value types that can grow (#676).
class MediaNotificationValueTypeTest {
    @Test
    fun mediaNotificationTypesKeepTheContractOfADataClass() {
        val labels = MediaNotificationLabels()
        val action = MediaNotificationAction("like", "Like", 7)
        val options = MediaNotificationOptions(smallIcon = 1)
        val donors = listOf(labels, action, options, MediaNotificationLabels(play = "Go"))
        ValueTypeContract.check(labels, donors)
        ValueTypeContract.check(action, donors)
        // A host test cannot make a PendingIntent: the Android stubs throw from every member.
        ValueTypeContract.check(options, donors, skipFields = setOf("contentIntent"))
    }
}
