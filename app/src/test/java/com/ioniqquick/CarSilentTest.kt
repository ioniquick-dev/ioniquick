package com.ioniqquick

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class CarSilentTest {
    private val zone = ZoneId.of("Europe/London")
    private fun ms(text: String) = Instant.parse(text).toEpochMilli()
    private val start = ms("2026-12-12T08:30:00Z")

    @Test fun firstFailureIsNotChecked() = assertFalse(dueOfflineCheck(null, null, start))
    @Test fun twoMinuteBurstIsNotChecked() = assertFalse(dueOfflineCheck(start, null, start + 2 * 60_000L))
    @Test fun checkedAtExactlyTheThreshold() {
        assertFalse(dueOfflineCheck(start, null, start + CAR_SILENT_MS - 1))
        assertTrue(dueOfflineCheck(start, null, start + CAR_SILENT_MS))
    }
    @Test fun failuresHoursApartAreChecked() = assertTrue(dueOfflineCheck(start, null, ms("2026-12-12T18:23:00Z")))
    @Test fun notCheckedAgainOnceFlagged() = assertFalse(dueOfflineCheck(start, start, start + 5 * CAR_SILENT_MS))

    @Test fun onlySignInRefusalsAreIgnored() {
        listOf(401, 403).forEach { assertFalse("$it", countsAsSilence(it)) }
        listOf(null, 400, 515).forEach { assertTrue("$it", countsAsSilence(it)) }
    }

    @Test fun clockAddsTheDateOnlyForEarlierDays() {
        assertEquals("08:30", clock(start, ms("2026-12-12T18:23:00Z"), zone))
        assertEquals("12 Dec 08:30", clock(start, ms("2026-12-13T07:00:00Z"), zone))
        assertEquals("summer time", "1 Jun 08:30", clock(ms("2026-06-01T07:30:00Z"), start, zone))
    }

    @Test fun answeringFilesAFlaggedOutage() {
        val down = QuickState(silentSinceByVin = mapOf("A" to start, "B" to start), offlineSinceByVin = mapOf("A" to start))
        val up = carAnswered(down, "A", start + 60_000L)
        assertEquals(listOf(Outage(start, start + 60_000L)), up.outages)
        assertEquals(mapOf("B" to start), up.silentSinceByVin)
        assertTrue(up.offlineSinceByVin.isEmpty())
    }
    @Test fun briefSilenceIsNotAnOutage() {
        val up = carAnswered(QuickState(silentSinceByVin = mapOf("A" to start)), "A", start + 60_000L)
        assertTrue(up.outages.isEmpty())
        assertTrue(up.silentSinceByVin.isEmpty())
    }

    @Test fun exportListsOngoingThenFinishedWithoutTheVin() {
        val st = QuickState(offlineSinceByVin = mapOf("SECRETVIN" to start), outages = listOf(Outage(start - 2000, start - 1000)))
        assertEquals(listOf("2026-12-12T08:30:00Z to now (still offline)",
            "2026-12-12T08:29:58Z to 2026-12-12T08:29:59Z"), outageLines(st))
    }

    @Test fun stateSavedByOlderVersionsStillLoads() {
        val old = Gson().fromJson("""{"selected":"A","loggedIn":true}""", QuickState::class.java)
        assertTrue(old.silentSinceByVin.isEmpty() && old.offlineSinceByVin.isEmpty() && old.outages.isEmpty())
    }
}
