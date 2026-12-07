package com.ioniqquick

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class UnderwayTest {
    private val zone = ZoneId.of("Europe/London")
    private fun at(h: Int, m: Int) = LocalDateTime.of(2026, 12, 7, h, m).atZone(zone).toInstant().toEpochMilli()
    private val ready = at(18, 49)
    private val daily = Departure(minute = 18 * 60 + 49, days = (1..7).toSet())

    @Test fun claimedDepartureIsUnderwayUntilReady() {
        val d = daily.copy(lastClaim = ready)
        assertEquals(ready, Policy.underway(d, at(18, 39), zone)?.readyAt)
        assertEquals(ready, Policy.underway(d, at(18, 48), zone)?.readyAt)
        assertNull(Policy.underway(d, at(18, 49), zone))
    }

    @Test fun unclaimedDepartureIsNeverUnderway() = assertNull(Policy.underway(daily, at(18, 40), zone))

    @Test fun nextStillMovesOnOnceClaimed() =
        assertEquals(ready + 86_400_000L, Policy.next(daily.copy(lastClaim = ready), at(18, 40), zone)?.readyAt)
}
