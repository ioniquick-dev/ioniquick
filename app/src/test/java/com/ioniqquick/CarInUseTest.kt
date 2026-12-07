package com.ioniqquick

import com.bluedeck.data.models.VehicleStatusData
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarInUseTest {
    private val now = 100 * 60_000L
    private fun state(on: Boolean, minutesAgo: Long) = QuickState(
        snapshot = VehicleStatusData(engineStatus = on, airCtrlOn = true, climateReported = true),
        receivedAt = now - minutesAgo * 60_000L)

    @Test fun recentReadingWithCarOnIsInUse() = assertTrue(state(on = true, minutesAgo = 5).carInUse(now))
    @Test fun oldReadingIsNotInUse() = assertFalse(state(on = true, minutesAgo = 45).carInUse(now))
    @Test fun parkedCarIsNotInUse() = assertFalse(state(on = false, minutesAgo = 5).carInUse(now))
}
