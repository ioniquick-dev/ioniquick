package com.ioniqquick

import com.bluedeck.data.models.EVStatus
import com.bluedeck.data.models.VehicleStatusData
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarInUseTest {
    private val now = 100 * 60_000L
    private val vin = "TESTVIN"
    private fun state(on: Boolean, minutesAgo: Long, plug: Int = 0, ourClimateUntil: Long? = null) = QuickState(
        selected = vin,
        snapshot = VehicleStatusData(engineStatus = on, airCtrlOn = true, climateReported = true,
            evStatus = EVStatus(batteryPlugin = plug)),
        receivedAt = now - minutesAgo * 60_000L,
        climateFinishByVin = ourClimateUntil?.let { mapOf(vin to it) } ?: emptyMap())

    @Test fun recentReadingWithCarOnIsInUse() = assertTrue(state(on = true, minutesAgo = 5).carInUse(now))
    @Test fun oldReadingIsNotInUse() = assertFalse(state(on = true, minutesAgo = 45).carInUse(now))
    @Test fun parkedCarIsNotInUse() = assertFalse(state(on = false, minutesAgo = 5).carInUse(now))
    @Test fun pluggedInCarIsNotInUse() = assertFalse(state(on = true, minutesAgo = 5, plug = 2).carInUse(now))
    @Test fun climateWeStartedNeverBlocksStop() =
        assertFalse(state(on = true, minutesAgo = 1, ourClimateUntil = now + 5 * 60_000L).carInUse(now))
}
