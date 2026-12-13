package com.ioniqquick

import com.google.gson.Gson
import com.bluedeck.data.models.Vehicle
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class ContactCheckTest {
    private val zone = ZoneId.of("Europe/London")
    private fun ms(text: String) = Instant.parse(text).toEpochMilli()
    private val car = Gson().fromJson("""{"vin":"A"}""", Vehicle::class.java)
    private val weekdays = Departure(id = "d", minute = 7 * 60 + 30, days = setOf(1, 2, 3, 4, 5), vehicleVin = "A")
    private val st = QuickState(vehicles = listOf(car), selected = "A", loggedIn = true, departures = listOf(weekdays))
    private val sunday = ms("2026-12-13T12:00:00Z")
    private val eight = ms("2026-12-13T20:00:00Z")

    @Test fun onByDefaultOnlyWithADepartureThatCanRun() {
        assertTrue(contactCheckOn(st))
        assertFalse(contactCheckOn(st.copy(departures = emptyList())))
        assertFalse(contactCheckOn(st.copy(paused = true)))
        assertFalse(contactCheckOn(st.copy(departures = listOf(weekdays.copy(enabled = false)))))
    }
    @Test fun theUsersChoiceWins() {
        assertFalse(contactCheckOn(st.copy(contactCheck = false)))
        assertTrue(contactCheckOn(st.copy(contactCheck = true, departures = emptyList())))
    }
    @Test fun checksTheSelectedCarWhenNothingIsPlanned() {
        assertEquals(listOf("A"), contactVins(st.copy(departures = emptyList())))
        assertEquals(emptyList<String>(), contactVins(st.copy(vehicles = emptyList())))
    }

    @Test fun dueThisEveningThenTomorrow() {
        assertEquals(eight, nextContactCheck(st, sunday, zone))
        assertEquals(eight + 24 * Policy.HOUR, nextContactCheck(st.copy(contactClaimedAt = eight + 50), eight + 60, zone))
    }
    @Test fun aMissedCheckIsNotCaughtUp() = assertEquals(eight + 24 * Policy.HOUR, nextContactCheck(st, eight + 60_000, zone))
    @Test fun nothingWhenSignedOutOrOff() {
        assertNull(nextContactCheck(st.copy(loggedIn = false), sunday, zone))
        assertNull(nextContactCheck(st.copy(contactCheck = false), sunday, zone))
    }
    @Test fun followsTheClockChange() =
        assertEquals(ms("2026-06-01T19:00:00Z"), nextContactCheck(st, ms("2026-06-01T12:00:00Z"), zone))

    @Test fun movesPastADepartureAndStaysThereOnceItStarts() {
        val evening = weekdays.copy(days = setOf(7), minute = 20 * 60 + 15) // ready 20:15, check 19:58
        val s = st.copy(departures = listOf(evening))
        val ready = ms("2026-12-13T20:15:00Z")
        assertEquals(ready + 60_000, nextContactCheck(s, sunday, zone))
        val claimed = s.copy(departures = listOf(evening.copy(lastClaim = ready)))
        assertEquals(ready + 60_000, nextContactCheck(claimed, eight + 5 * 60_000, zone))
        assertEquals("paused departures don't run", eight, nextContactCheck(s.copy(paused = true, contactCheck = true), sunday, zone))
    }
    @Test fun movedPastMidnightStillRuns() {
        val late = weekdays.copy(days = setOf(1), minute = 5) // Monday 00:05
        val s = st.copy(departures = listOf(late), contactCheckMinute = 23 * 60 + 55)
        assertEquals(ms("2026-12-14T00:06:00Z"), nextContactCheck(s, ms("2026-12-14T00:01:00Z"), zone))
    }

    @Test fun retryRunsNextAndExpires() {
        val s = st.copy(contactClaimedAt = eight, contactRetryAt = eight + CONTACT_RETRY_MS, contactTry = 1)
        assertEquals(eight + CONTACT_RETRY_MS, nextContactCheck(s, eight + 60_000, zone))
        assertEquals(2, contactTry(s, eight + CONTACT_RETRY_MS))
        val nextDay = eight + 24 * Policy.HOUR
        assertEquals(1, contactTry(s, nextDay))
        assertEquals(nextDay, nextContactCheck(s, nextDay - Policy.HOUR, zone))
    }
    @Test fun secondTryIsLateEnoughToFlagAnOutage() = assertTrue(dueOfflineCheck(eight, null, eight + CONTACT_RETRY_MS))

    @Test fun skippedOnlyIfTheCarAnsweredRecently() {
        assertTrue(needsContactCheck(st, "A", eight))
        val answered = st.copy(answeredAtByVin = mapOf("A" to eight - 11 * Policy.HOUR))
        assertFalse(needsContactCheck(answered, "A", eight))
        assertTrue(needsContactCheck(answered, "A", eight + Policy.HOUR))
        assertTrue("a later failure counts", needsContactCheck(answered.copy(silentSinceByVin = mapOf("A" to eight - 1000)), "A", eight))
    }
    @Test fun warnsOncePerOutageAndNeverOnOneFailedTry() {
        val flagged = st.copy(silentSinceByVin = mapOf("A" to sunday), offlineSinceByVin = mapOf("A" to sunday))
        assertFalse("not flagged", shouldWarn(st, "A", false, 2))
        assertFalse("first try", shouldWarn(flagged, "A", false, 1))
        assertTrue("second try", shouldWarn(flagged, "A", false, 2))
        assertTrue("known before", shouldWarn(flagged, "A", true, 1))
        assertFalse("already told", shouldWarn(flagged.copy(offlineNotifiedByVin = mapOf("A" to eight)), "A", true, 1))
    }
    @Test fun answeringAllowsTheNextOutageToNotify() {
        val up = carAnswered(st.copy(offlineSinceByVin = mapOf("A" to sunday), offlineNotifiedByVin = mapOf("A" to eight)), "A", eight + 1)
        assertTrue(up.offlineNotifiedByVin.isEmpty())
        assertEquals(eight + 1, up.answeredAtByVin["A"])
    }

    @Test fun textNamesTheDepartureAtRisk() {
        assertTrue(contactText(st, "A", eight, zone).contains("Tomorrow's 07:30 departure may not run."))
        assertTrue(contactText(st, "A", ms("2026-12-11T20:00:00Z"), zone).contains("Monday's 07:30"))
        assertFalse(contactText(st.copy(departures = emptyList()), "A", eight, zone).contains("departure"))
        assertTrue(contactText(st, "A", eight, zone).contains(RECONFIGURE_HINT))
    }
    @Test fun stateSavedByOlderVersionsStillLoads() {
        val old = Gson().fromJson("""{"selected":"A","loggedIn":true}""", QuickState::class.java)
        assertNull(old.contactCheck)
        assertEquals(20 * 60, old.contactCheckMinute)
        assertTrue(old.answeredAtByVin.isEmpty() && old.offlineNotifiedByVin.isEmpty())
    }
}
