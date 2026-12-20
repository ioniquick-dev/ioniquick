package com.ioniqquick

import org.junit.Assert.assertEquals
import org.junit.Test

class ProgressTest {
    private val now = 1_000_000L

    @Test fun sending() = assertEquals("Sending to the car…", Progress.Sending.text(now))
    @Test fun firstWaitCountsDown() =
        assertEquals("Command sent · checking status in 8 s…", Progress.Waiting(now + 7_600, 0, false).text(now))
    @Test fun busyRetry() =
        assertEquals("Car busy · retry 2 of 3 in 5 s…", Progress.Waiting(now + 5_000, 2, true).text(now))
    @Test fun unchangedRetry() =
        assertEquals("No change yet · retry 1 of 3 in 1 s…", Progress.Waiting(now + 200, 1, false).text(now))
    @Test fun countdownNeverNegative() =
        assertEquals("Command sent · checking status in 0 s…", Progress.Waiting(now - 500, 0, false).text(now))
    // Before a start the app reads the car to see if climate is already on: nothing has been sent yet.
    @Test fun checkBeforeSendingDoesNotSaySent() {
        assertEquals("Checking status…", Progress.Reading(0, sent = false).text(now))
        assertEquals("Checking status…", Progress.Reading(0, sent = false).short)
    }
    // 20 Dec 2026: after a tap the button and tile said "Reading the car…", not that the command had gone.
    @Test fun checkAfterSendingSaysSent() {
        assertEquals("Command sent · checking status…", Progress.Reading(0, sent = true).text(now))
        assertEquals("Command sent · checking status · retry 3 of 3…", Progress.Reading(3, sent = true).text(now))
        assertEquals("Sent · checking status…", Progress.Reading(0, sent = true).short)
        assertEquals("Sent · retry 2 of 3…", Progress.Reading(2, sent = true).short)
    }
    @Test fun shortLabels() {
        assertEquals("Sent · waiting…", Progress.Waiting(now, 0, false).short)
        assertEquals("Sent · retry 1 of 3…", Progress.Waiting(now, 1, true).short)
    }
}
