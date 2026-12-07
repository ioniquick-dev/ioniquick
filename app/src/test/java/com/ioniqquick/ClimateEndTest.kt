package com.ioniqquick

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ClimateEndTest {
    private val now = 1_000 * 60_000L
    private val vin = "TESTVIN"
    private fun state(finish: Long?, departures: List<Departure> = emptyList()) = QuickState(selected = vin,
        climateFinishByVin = finish?.let { mapOf(vin to it) } ?: emptyMap(), departures = departures)

    @Test fun manualClimate() =
        assertEquals("Climate has finished and the cabin is ready.", ClimateEnd.message(state(now + 20_000), now))

    @Test fun departureNamesItself() {
        val d = Departure(name = "School run", minute = 8 * 60 + 15, vehicleVin = vin, lastClaim = now)
        assertEquals("School run 08:15: climate has finished and the cabin is ready.",
            ClimateEnd.message(state(now, listOf(d)), now))
    }

    @Test fun stoppedEarlyOrFoundOffNeverNotifies() = assertNull(ClimateEnd.message(state(null), now))

    @Test fun restartedClimateWaitsForItsOwnFinish() = assertNull(ClimateEnd.message(state(now + 9 * 60_000L), now))
}
