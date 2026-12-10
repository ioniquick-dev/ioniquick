package com.ioniqquick

import com.bluedeck.data.models.VehicleStatusData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CarClimateTest {
    private val now = 1_000_000_000L

    @Test fun listsWhatTheCarReports() {
        assertEquals("defrost · wheel · rear & mirrors", carClimateText(true, 1, 2))
        assertEquals("wheel", carClimateText(false, 1, 0))
        assertEquals("no defrost or heaters", carClimateText(false, 0, 0))
    }

    @Test fun onlyShownWhileTheCarReportsClimateOn() {
        val on = VehicleStatusData(climateReported = true, airCtrlOn = true, defrost = true)
        assertEquals("defrost", QuickState(snapshot = on, receivedAt = now).carClimate(now))
        assertNull(QuickState(snapshot = on.copy(airCtrlOn = false), receivedAt = now).carClimate(now))
        assertNull(QuickState(snapshot = on.copy(climateReported = false), receivedAt = now).carClimate(now))
        assertNull("old reading", QuickState(snapshot = on, receivedAt = now - 31 * 60_000L).carClimate(now))
    }
}
