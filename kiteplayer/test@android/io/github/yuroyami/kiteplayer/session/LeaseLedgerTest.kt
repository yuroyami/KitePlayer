package io.github.yuroyami.kiteplayer.session

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Who owns, borrows and drives the framework session under a library service. The ledger is
 * generic, so these tests use plain strings for sessions and borrowers.
 */
class LeaseLedgerTest {

    private val ledger = LeaseLedger<String, String>()
    private var made = 0
    private fun make(): String = "own${++made}"

    @Test
    fun withTheHostClosedEachSessionOwnsItsOwnAndReleasesIt() {
        val first = ledger.attach("a", ::make)
        val second = ledger.attach("b", ::make)
        assertFalse(first.borrowed)
        assertEquals("own1", first.session)
        assertEquals("own2", second.session)
        assertTrue(ledger.drives("a"))
        assertTrue(ledger.drives("b"))
        val released = assertIs<Detached.Release<String, String>>(ledger.detach("a"))
        assertEquals("own1", released.session)
    }

    @Test
    fun aSessionMadeWhileTheHostIsOpenBorrowsTheHostedOne() {
        val opened = ledger.open { "hosted" }
        assertTrue(opened.created)
        assertNull(opened.driver)
        val attached = ledger.attach("a", ::make)
        assertTrue(attached.borrowed)
        assertEquals("hosted", attached.session)
        assertEquals(0, made)
        assertEquals("a", ledger.driver)
    }

    @Test
    fun theNewestBorrowerDrives() {
        ledger.open { "hosted" }
        ledger.attach("a", ::make)
        ledger.attach("b", ::make)
        assertEquals("b", ledger.driver)
        assertFalse(ledger.drives("a"))
        assertTrue(ledger.drives("b"))
    }

    @Test
    fun givingBackHandsTheSessionToTheBorrowerBefore() {
        ledger.open { "hosted" }
        ledger.attach("a", ::make)
        ledger.attach("b", ::make)
        val handOver = assertIs<Detached.HandOver<String, String>>(ledger.detach("b"))
        assertEquals("a", handOver.to)
        assertEquals("hosted", handOver.session)
        assertTrue(ledger.drives("a"))
    }

    @Test
    fun anOlderBorrowerLeavingChangesNothing() {
        ledger.open { "hosted" }
        ledger.attach("a", ::make)
        ledger.attach("b", ::make)
        assertIs<Detached.Unchanged<String, String>>(ledger.detach("a"))
        assertEquals("b", ledger.driver)
    }

    @Test
    fun theLastGiveBackGoesIdle() {
        ledger.open { "hosted" }
        ledger.attach("a", ::make)
        val idle = assertIs<Detached.Idle<String, String>>(ledger.detach("a"))
        assertEquals("hosted", idle.session)
        assertNull(ledger.driver)
        assertEquals("hosted", ledger.hostedSession)
    }

    @Test
    fun theHostedSessionIsReleasedOnlyWhenNothingHoldsIt() {
        ledger.open { "hosted" }
        ledger.attach("a", ::make)
        // The service goes, a player still plays on the hosted session.
        assertNull(ledger.close())
        assertEquals("hosted", ledger.hostedSession)
        val released = assertIs<Detached.Release<String, String>>(ledger.detach("a"))
        assertEquals("hosted", released.session)
        assertNull(ledger.hostedSession)
    }

    @Test
    fun closingAnIdleHostReleasesItsSession() {
        ledger.open { "hosted" }
        assertEquals("hosted", ledger.close())
        assertFalse(ledger.hostOpen)
        assertNull(ledger.hostedSession)
    }

    @Test
    fun aSecondHolderKeepsTheHostOpen() {
        ledger.open { "hosted" }
        val again = ledger.open { "other" }
        assertEquals("hosted", again.session)
        assertFalse(again.created)
        assertNull(ledger.close())
        assertTrue(ledger.hostOpen)
        assertEquals("hosted", ledger.close())
    }

    @Test
    fun theHostAdoptsTheNewestLiveSession() {
        ledger.attach("a", ::make)
        ledger.attach("b", ::make)
        val opened = ledger.open { "idle" }
        assertEquals("own2", opened.session)
        assertEquals("b", opened.driver)
        assertFalse(opened.created)
        // The older session keeps its own.
        assertEquals("own1", ledger.sessionOf("a"))
        assertTrue(ledger.drives("a"))
        // A new session borrows the adopted one and drives it.
        assertEquals("own2", ledger.attach("c", ::make).session)
        assertEquals("c", ledger.driver)
        // The adopted session is given back, not released, while the host holds it.
        assertIs<Detached.HandOver<String, String>>(ledger.detach("c"))
        assertIs<Detached.Idle<String, String>>(ledger.detach("b"))
        val own = assertIs<Detached.Release<String, String>>(ledger.detach("a"))
        assertEquals("own1", own.session)
    }

    @Test
    fun aSessionMadeAfterTheHostClosedOwnsItsOwnAgain() {
        ledger.open { "hosted" }
        ledger.close()
        val attached = ledger.attach("a", ::make)
        assertFalse(attached.borrowed)
        assertEquals("own1", attached.session)
    }

    @Test
    fun anUnknownBorrowerLeavingChangesNothing() {
        assertIs<Detached.Unchanged<String, String>>(ledger.detach("nobody"))
        assertFalse(ledger.drives("nobody"))
    }
}
