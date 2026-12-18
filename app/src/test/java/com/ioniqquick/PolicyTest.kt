package com.ioniqquick

import org.junit.Assert.*
import org.junit.Test
import java.time.*

class PolicyTest {
    private val zone = ZoneId.of("Europe/London")
    private fun ms(s: String) = Instant.parse(s).toEpochMilli()
    @Test fun oneOffUsesReadyTimeAndCheckLead() {
        val o = Policy.next(Departure(date="2026-12-07",minute=480),ms("2026-12-06T20:00:00Z"),zone)!!
        assertEquals(ms("2026-12-07T08:00:00Z"),o.readyAt)
        assertEquals(ms("2026-12-07T07:43:00Z"),o.checkAt)
    }
    @Test fun neverCatchUpMissedOneOff() {
        assertNull(Policy.next(Departure(date="2026-12-07",minute=480),ms("2026-12-07T07:49:00Z"),zone))
    }
    @Test fun savedDurationIsIgnoredCarRunsFifteenMinutes() {
        // Older versions saved 5/15/20; the car always runs 15, so timing ignores the saved value.
        val d = Departure(date="2026-12-07", minute=480, climate=Climate(minutes=20))
        val occurrence = Policy.next(d, ms("2026-12-06T20:00:00Z"), zone)!!
        assertEquals(ms("2026-12-07T07:43:00Z"), occurrence.checkAt)
        assertEquals(ms("2026-12-07T07:45:00Z"), occurrence.startAt)
    }
    @Test fun repeatSelectsWeekdays() {
        val o=Policy.next(Departure(days=setOf(1),minute=480),ms("2026-12-07T09:00:00Z"),zone)!!
        assertEquals(ms("2026-12-14T08:00:00Z"),o.readyAt)
    }
    @Test fun skipOnlyNextOccurrence() {
        val d=Departure(days=setOf(1),minute=480,skipReadyAt=ms("2026-12-07T08:00:00Z"))
        assertEquals(ms("2026-12-14T08:00:00Z"),Policy.next(d,ms("2026-12-06T20:00:00Z"),zone)!!.readyAt)
    }
    @Test fun claimedOccurrenceCannotRepeat() {
        assertNull(Policy.next(Departure(date="2026-12-07",lastClaim=ms("2026-12-07T08:00:00Z")),ms("2026-12-06T20:00:00Z"),zone))
    }
    @Test fun disabledHasNoOccurrence() { assertNull(Policy.next(Departure(enabled=false),0,zone)) }
    @Test fun springGapUsesLocalResolution() {
        val o=Policy.next(Departure(date="2027-03-28",minute=90),ms("2027-03-27T20:00:00Z"),zone)!!
        assertEquals(ms("2027-03-28T01:30:00Z"),o.readyAt)
    }
    @Test fun autumnDoesNotRunTwice() {
        assertNull(Policy.next(Departure(date="2027-10-31",minute=90),ms("2027-10-31T00:40:00Z"),zone))
    }
    @Test fun odometerUsesConservativePreviousTime() {
        assertEquals(1000L,Policy.observe(DriveEvidence(100,1000,0),101,5000).lastDriveAfter)
    }
    @Test fun initialOdometerDoesNotProveRecentDrive() { assertEquals(0L,Policy.observe(DriveEvidence(),100,5000).lastDriveAfter) }
    @Test fun sameMileageDoesNotProveDriving() { assertEquals(0L,Policy.observe(DriveEvidence(100,1000),100,5000).lastDriveAfter) }
    @Test fun noMileageDoesNotResetBaseline() { assertEquals(DriveEvidence(100,1000),Policy.observe(DriveEvidence(100,1000),0,5000)) }
    @Test fun staleMovementIsNotMadeRecent() {
        val e=Policy.observe(DriveEvidence(100,1000),101,100*Policy.HOUR)
        assertNotNull(Policy.eligibility(true,80,20,e,36,null,null,100*Policy.HOUR))
    }
    @Test fun dailyDepartureWithTwentyFourHourWindowPasses() {
        // Yesterday's 07:48 check, today's check a little later after network latency.
        val yesterday = ms("2026-12-07T07:48:05Z")
        val e = Policy.observe(DriveEvidence(100, yesterday), 120, ms("2026-12-08T07:48:40Z"))
        assertNull(Policy.eligibility(true, 80, 20, e, 24, null, null, ms("2026-12-08T07:48:40Z")))
    }
    @Test fun noDriveSinceDayBeforeYesterdaySkips() {
        val e = DriveEvidence(120, ms("2026-12-08T07:48:00Z"), ms("2026-12-07T07:48:00Z"))
        assertNotNull(Policy.eligibility(true, 80, 20, e, 24, null, null, ms("2026-12-09T07:48:00Z")))
    }
    @Test fun confirmedDriveSurvivesNextOdometerReading() {
        val confirmed = DriveEvidence(100, 1000, lastDriveAfter = 9000)
        assertEquals(9000L, Policy.observe(confirmed, 130, 20000).lastDriveAfter)
    }
    @Test fun repeatRequiresEvidence() { assertNotNull(Policy.eligibility(true,80,20,DriveEvidence(),36,null,null,10000)) }
    @Test fun oneOffDoesNotRequireDrive() { assertNull(Policy.eligibility(false,80,20,DriveEvidence(),36,null,null,10000)) }
    @Test fun lowBatterySkips() { assertNotNull(Policy.eligibility(false,19,20,DriveEvidence(),36,null,null,10000)) }
    @Test fun missingBatterySkips() { assertNotNull(Policy.eligibility(false,null,20,DriveEvidence(),36,null,null,10000)) }
    @Test fun optionalAuxMissingSkips() { assertNotNull(Policy.eligibility(false,80,20,DriveEvidence(),36,null,50,10000)) }
    @Test fun freshDrivePasses() { assertNull(Policy.eligibility(true,80,20,DriveEvidence(lastDriveAfter=1000),36,80,50,10000)) }
    @Test fun futureDriveRejected() { assertNotNull(Policy.eligibility(true,80,20,DriveEvidence(lastDriveAfter=20000),36,null,null,10000)) }
    @Test fun savedSmartFlagFromOlderVersionsIsIgnored() {
        val d = com.google.gson.Gson().fromJson("""{"temperature":21.0,"defrost":true,"smart":true}""", Climate::class.java)
        assertEquals(Climate(temperature = 21.0, defrost = true), d)
    }
    @Test fun temperatureConversionPreservesHalfDegree() { assertEquals(74.3,Policy.fahrenheit(23.5).toDouble(),0.00001) }
    @Test fun defaultTimeFollowsTimeOfDay() {
        assertEquals(480, Policy.defaultMinute(ms("2026-12-07T07:59:00Z"), zone))
        assertEquals(1080, Policy.defaultMinute(ms("2026-12-07T08:00:00Z"), zone))
        assertEquals(1080, Policy.defaultMinute(ms("2026-12-07T17:40:00Z"), zone))
        // 18:00 is too late once climate would have to start in the past: next morning instead.
        assertEquals(480, Policy.defaultMinute(ms("2026-12-07T17:55:00Z"), zone))
        assertEquals(LocalDate.of(2026, 12, 8), Policy.autoDate(480, ms("2026-12-07T21:00:00Z"), zone))
    }
    @Test fun laterTimeIsToday() =
        assertEquals(LocalDate.of(2026, 12, 7), Policy.autoDate(18 * 60, ms("2026-12-07T12:00:00Z"), zone))
    @Test fun earlierTimeIsTomorrow() =
        assertEquals(LocalDate.of(2026, 12, 8), Policy.autoDate(8 * 60, ms("2026-12-07T12:00:00Z"), zone))
    @Test fun timeTooSoonForClimateIsTomorrow() =
        assertEquals(LocalDate.of(2026, 12, 8), Policy.autoDate(12 * 60 + 5, ms("2026-12-07T12:00:00Z"), zone))
    // 17 Dec 2026: temperature edited between the 07:13 check and the 07:15 start; the run was dropped.
    @Test fun climateEditDuringCheckStillRuns() {
        val d=Departure(days=setOf(4),minute=450,climate=Climate(temperature=21.0),vehicleVin="V")
        val o=Policy.next(d,ms("2026-12-16T20:00:00Z"),zone)!!
        assertTrue(Policy.stillRuns(d.copy(climate=Climate(temperature=23.0),name="Work"),d,o,zone))
    }
    @Test fun timeOrDayChangeDuringCheckStops() {
        val d=Departure(days=setOf(4),minute=450,vehicleVin="V")
        val o=Policy.next(d,ms("2026-12-16T20:00:00Z"),zone)!!
        assertFalse(Policy.stillRuns(d.copy(minute=480),d,o,zone))
        assertFalse(Policy.stillRuns(d.copy(days=setOf(5)),d,o,zone))
        assertFalse(Policy.stillRuns(d.copy(enabled=false),d,o,zone))
        assertFalse(Policy.stillRuns(d.copy(skipReadyAt=o.readyAt),d,o,zone))
        assertFalse(Policy.stillRuns(null,d,o,zone))
        assertTrue(Policy.stillRuns(d.copy(days=setOf(4,5)),d,o,zone))
    }
    @Test fun oneOffEditKeepsRunOnlyOnSameDate() {
        val d=Departure(date="2026-12-17",minute=450)
        val o=Policy.next(d,ms("2026-12-16T20:00:00Z"),zone)!!
        assertTrue(Policy.stillRuns(d.copy(climate=Climate(temperature=24.0)),d,o,zone))
        assertFalse(Policy.stillRuns(d.copy(date="2026-12-18"),d,o,zone))
    }
}
