package com.ioniqquick

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/** A weekday 07:30 departure; 2026-12-04 is a Friday, 2026-12-07 the Monday after. */
class WeekendTest {
    private val zone = ZoneId.of("Europe/London")
    private fun at(day: Int, h: Int, m: Int) = LocalDateTime.of(2026, 12, day, h, m).atZone(zone).toInstant().toEpochMilli()
    private val weekdays = Departure(minute = 7 * 60 + 30, days = (1..5).toSet())
    private val monday = Policy.next(weekdays, at(6, 12, 0), zone)!!
    // Worked out from Policy so the test follows CLIMATE_MINUTES.
    private val fridayCheck = Policy.next(weekdays, at(3, 12, 0), zone)!!.checkAt

    @Test fun previousOfMondayIsFriday() = assertEquals(fridayCheck, Policy.previous(weekdays, monday, zone)?.checkAt)
    @Test fun previousOfTuesdayIsMonday() {
        val tuesday = Policy.next(weekdays, at(7, 12, 0), zone)!!
        assertEquals(monday.checkAt, Policy.previous(weekdays, tuesday, zone)?.checkAt)
    }
    @Test fun oneOffHasNoPrevious() = assertNull(Policy.previous(Departure(minute = 450, date = "2026-12-07"), monday, zone))

    @Test fun mondayRunsAfterWeekendAtHome() {
        // Friday's check read 1000; driven home Friday; Monday's check reads 1020.
        val e = Policy.observe(DriveEvidence(1000, fridayCheck, fridayCheck - 86_400_000L), 1020, monday.checkAt)
        assertNotNull("36 hours alone would skip", Policy.eligibility(true, 80, 20, e, 36, null, null, monday.checkAt))
        assertNull(Policy.eligibility(true, 80, 20, e, 36, null, null, monday.checkAt, fridayCheck))
    }

    @Test fun carUnusedSinceFridayStillSkips() {
        // Friday's check read 1000 and Monday's still reads 1000: not driven since.
        val e = Policy.observe(DriveEvidence(1000, fridayCheck, fridayCheck - 86_400_000L), 1000, monday.checkAt)
        assertNotNull(Policy.eligibility(true, 80, 20, e, 36, null, null, monday.checkAt, fridayCheck))
    }

    @Test fun movementBeforeFridayDoesNotCount() {
        // Last reading Thursday (Friday's departure was skipped), so the drive can't be placed after Friday.
        val thursday = Policy.next(weekdays, at(2, 12, 0), zone)!!.checkAt
        val e = Policy.observe(DriveEvidence(1000, thursday, thursday - 86_400_000L), 1020, monday.checkAt)
        assertNotNull(Policy.eligibility(true, 80, 20, e, 36, null, null, monday.checkAt, fridayCheck))
    }

    @Test fun skippedOccurrenceStillGetsItsAlarmButIsNotShown() {
        val friday = Policy.next(weekdays, at(3, 12, 0), zone)!!
        val skipped = weekdays.copy(skipReadyAt = friday.readyAt)
        assertEquals(monday.readyAt, Policy.next(skipped, at(3, 12, 0), zone)?.readyAt)
        assertEquals(friday.readyAt, Policy.next(skipped, at(3, 12, 0), zone, includeSkipped = true)?.readyAt)
    }

    @Test fun skippedOccurrenceIsNeverShownAsUnderway() {
        val friday = Policy.next(weekdays, at(3, 12, 0), zone)!!
        val claimed = weekdays.copy(skipReadyAt = friday.readyAt, lastClaim = friday.readyAt)
        assertNull(Policy.underway(claimed, friday.startAt, zone))
    }
}
