package com.ioniqquick

import org.junit.Assert.assertEquals
import org.junit.Test

class ProgressTest {
    private val now = 1_000_000L

    @Test fun sending() = assertEquals("Sending to the car…", Progress.Sending.text(now))
    @Test fun firstWaitCountsDown() =
        assertEquals("Sent · reading the car in 8 s…", Progress.Waiting(now + 7_600, 0, false).text(now))
    @Test fun busyRetry() =
        assertEquals("Car busy · retry 2 of 3 in 5 s…", Progress.Waiting(now + 5_000, 2, true).text(now))
    @Test fun unchangedRetry() =
        assertEquals("No change yet · retry 1 of 3 in 1 s…", Progress.Waiting(now + 200, 1, false).text(now))
    @Test fun countdownNeverNegative() =
        assertEquals("Sent · reading the car in 0 s…", Progress.Waiting(now - 500, 0, false).text(now))
    @Test fun reading() {
        assertEquals("Reading the car…", Progress.Reading(0).text(now))
        assertEquals("Reading the car · retry 3 of 3…", Progress.Reading(3).text(now))
    }
    @Test fun shortLabels() {
        assertEquals("Sent · waiting…", Progress.Waiting(now, 0, false).short)
        assertEquals("Retry 1 of 3…", Progress.Waiting(now, 1, true).short)
    }
}
