package com.drmohammed.antiporn.core.network.dns

import org.junit.Assert.assertEquals
import org.junit.Test

class CellularHandoffTest {
    private fun decide(elapsed: Long, next: String? = null, verified: Boolean = false, eligible: Boolean = true) =
        CellularHandoff.decide("195", next, elapsed, eligible, verified)

    @Test fun report24ShortGapThenVerifiedReplacement() {
        assertEquals(CellularHandoff.Action.WAIT, decide(0))
        assertEquals(CellularHandoff.Action.WAIT, decide(6126, "199"))
        assertEquals(CellularHandoff.Action.TRANSFER, decide(7100, "199", true))
    }

    @Test fun lateOldReplyAndUnconfirmedReplacementNeverTransfer() {
        assertEquals(CellularHandoff.Action.WAIT, decide(500, "195", true))
        assertEquals(CellularHandoff.Action.RESTORE, decide(8000, "199"))
        assertEquals(CellularHandoff.Action.RESTORE, decide(8001, "203", true))
    }

    @Test fun policyRevocationWinsOverVerifiedReplacement() {
        assertEquals(CellularHandoff.Action.RESTORE, decide(1, "199", true, false))
    }
}
