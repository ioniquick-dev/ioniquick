package com.ioniqquick

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChargeLimitsTest {
    @Test fun unknownIsNullNotEightyEighty() = assertNull(QuickState(selected = "V1").chargeLimits())
    @Test fun remembersLimitsWhenStatusOmitsThem() =
        assertEquals(ChargeLimits(70, 90), QuickState(selected = "V1", chargeLimitsByVin = mapOf("V1" to ChargeLimits(70, 90))).chargeLimits())
    @Test fun otherVehiclesLimitsAreNotUsed() =
        assertNull(QuickState(selected = "V2", chargeLimitsByVin = mapOf("V1" to ChargeLimits(70, 90))).chargeLimits())
    @Test fun sentLimitsBeatOlderStatus() =
        assertEquals(ChargeLimits(60, 90), QuickState(selected = "V1", receivedAt = 2000, live = false,
            sentLimitsByVin = mapOf("V1" to SentLimits(60, 90, 1000))).chargeLimits())
    @Test fun liveReadingAfterSendWins() =
        assertNull(QuickState(selected = "V1", receivedAt = 2000, live = true,
            sentLimitsByVin = mapOf("V1" to SentLimits(60, 90, 1000))).chargeLimits())
    @Test fun sentLimitsAreUnconfirmedUntilLiveReading() {
        val sent = mapOf("V1" to SentLimits(60, 90, 1000))
        assertEquals(true, QuickState(selected = "V1", receivedAt = 2000, live = false, sentLimitsByVin = sent).limitsUnconfirmed())
        assertEquals(false, QuickState(selected = "V1", receivedAt = 2000, live = true, sentLimitsByVin = sent).limitsUnconfirmed())
    }
}
