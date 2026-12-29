package com.novatv.player.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpstreamRenewPolicyTest {

    @Test
    fun firstEofKeepsOldLink() {
        val p = UpstreamRenewPolicy()
        p.onBytes()
        p.onEof()
        assertTrue(p.lastCutWasEof)
        assertFalse(p.renewOnEof)
        assertFalse("la fin de flux seule ne renouvelle pas le lien", p.shouldRenewAfterCut())
    }

    @Test
    fun refusalAfterEofLearnsToRenewOnNextEof() {
        val p = UpstreamRenewPolicy()
        p.onBytes()
        p.onEof()
        p.onRefused()
        assertTrue(p.renewOnEof)
        assertTrue("la fin de flux suivante renouvelle le lien", p.shouldRenewAfterCut())
    }

    @Test
    fun refusalBeforeAnyEofDoesNotLearnEofRenew() {
        val p = UpstreamRenewPolicy()
        p.onRefused()
        assertFalse(p.renewOnEof)
        assertTrue("une coupure hors fin de flux renouvelle le lien", p.shouldRenewAfterCut())
    }

    @Test
    fun bytesKeepTheLearnedFlagButClearLastCut() {
        val p = UpstreamRenewPolicy()
        p.onEof()
        p.onRefused()
        p.onBytes()
        assertFalse(p.lastCutWasEof)
        assertTrue(p.renewOnEof)
        // Une coupure ultérieure hors fin de flux renouvelle aussi le lien.
        assertTrue(p.shouldRenewAfterCut())
    }

    @Test
    fun newPolicyStartsClean() {
        val p = UpstreamRenewPolicy()
        assertFalse(p.renewOnEof)
        assertTrue("sans coupure connue, on renouvelle par prudence", p.shouldRenewAfterCut())
    }
}
