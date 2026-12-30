package com.ioniqquick

import com.bluedeck.data.models.VehicleStatusData
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClimateRunningTest {
    private val min = 60_000L
    private val start = 1_000 * min
    private val end = start + 15 * min
    private val vin = "TESTVIN"
    private fun state(readAt: Long, finish: Long? = end, engine: Boolean = false) = QuickState(selected = vin,
        snapshot = VehicleStatusData(climateReported = true, airCtrlOn = true, defrost = true, engineStatus = engine),
        receivedAt = readAt, climateFinishByVin = finish?.let { mapOf(vin to it) } ?: emptyMap())

    @Test fun onDuringTheRun() = assertTrue(state(start).climateRunning(end - 1))

    @Test fun offOnceTheRunEndsDespiteTheOldReading() {
        assertFalse(state(start).climateRunning(end))
        assertFalse(state(start).climateRunning(start + 25 * min))
        assertNull(state(start).carClimate(end))
    }

    @Test fun readingWhileTheCarSwitchesOffIsPartOfTheRun() =
        assertFalse(state(end + 10_000).climateRunning(end + 20_000))

    @Test fun laterReadingOfOnIsBelieved() = assertTrue(state(end + 2 * min).climateRunning(end + 3 * min))

    @Test fun climateStartedElsewhereKeepsTheThirtyMinuteLimit() {
        assertTrue(state(start, finish = null).climateRunning(start + 25 * min))
        assertFalse(state(start, finish = null).climateRunning(start + 30 * min))
    }

    @Test fun oldReadingFromOurRunDoesNotShowCarInUse() {
        assertFalse(state(start, engine = true).carInUse(end + min))
        assertTrue(state(end + 2 * min, engine = true).carInUse(end + 3 * min))
    }
}
