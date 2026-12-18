package com.ioniqquick

import java.time.*
import java.util.UUID

data class Climate(val temperature: Double = 23.0, val minutes: Int = 10,
    val defrost: Boolean = false, val wheel: Boolean = false,
    /** Rear window and side mirror heating. */
    val rear: Boolean = false)
data class Departure(val id: String = UUID.randomUUID().toString(), val name: String = "Departure",
    val date: String = LocalDate.now().plusDays(1).toString(), val minute: Int = 8 * 60,
    val days: Set<Int> = emptySet(), val enabled: Boolean = true, val climate: Climate = Climate(),
    val skipReadyAt: Long = 0, val lastClaim: Long = 0, val vehicleVin: String = "")
data class Occurrence(val readyAt: Long, val checkAt: Long, val startAt: Long)
data class DriveEvidence(val odometer: Int = 0, val observedAt: Long = 0, val lastDriveAfter: Long = 0)
data class Event(val at: Long, val text: String)

object Policy {
    const val HOUR = 3_600_000L
    const val CHECK_LEAD = 120_000L
    // The drive happened strictly AFTER lastDriveAfter, so a reading taken exactly N hours
    // ago still proves a drive within N hours. The grace absorbs alarm and network jitter;
    // without it a daily departure with the 24-hour setting skipped almost every time.
    const val DRIVE_GRACE = 30 * 60_000L
    /**
     * Ready-by time for a new departure: 08:00 before 8am, 18:00 during the day, and
     * 08:00 (tomorrow, via [autoDate]) once 18:00 today is too late to run.
     */
    fun defaultMinute(now: Long = System.currentTimeMillis(), zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): Int {
        val time = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalTime()
        return when {
            time.isBefore(java.time.LocalTime.of(8, 0)) -> 8 * 60
            autoDate(18 * 60, now, zone) == java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate() -> 18 * 60
            else -> 8 * 60
        }
    }
    /**
     * Day for a time the user hasn't pinned to a date: today if it can still run today
     * (status check and 15 minutes of climate fit before it), otherwise tomorrow.
     */
    fun autoDate(minute: Int, now: Long = System.currentTimeMillis(), zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): java.time.LocalDate {
        val today = java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        return if (next(Departure(date = today.toString(), minute = minute), now, zone) != null) today else today.plusDays(1)
    }
    // European Ioniq 5 remote climate runs for a fixed 15 minutes (seen on the test car); the car
    // ignores any requested duration. Older saved settings may still hold another value, so nothing
    // reads Climate.minutes. Departures start climate this long before the ready-by time.
    const val CLIMATE_MINUTES = 15
    private const val CLIMATE_MS = CLIMATE_MINUTES * 60_000L
    val chargeLimits = listOf(50, 60, 70, 80, 90, 100)
    private fun occurrences(d: Departure, now: Long, zone: ZoneId): List<Occurrence> {
        if (d.minute !in 0..1439) return emptyList()
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val dates = if (d.days.isEmpty()) listOfNotNull(runCatching { LocalDate.parse(d.date) }.getOrNull())
            else (0L..8L).map { today.plusDays(it) }.filter { it.dayOfWeek.value in d.days }
        return dates.map { date ->
            // java.time resolves spring gaps forward and chooses the first autumn offset.
            val ready = date.atTime(d.minute / 60, d.minute % 60).atZone(zone).toInstant().toEpochMilli()
            Occurrence(ready, ready - CLIMATE_MS - CHECK_LEAD, ready - CLIMATE_MS)
        }
    }
    /**
     * The next occurrence to show and run. With [includeSkipped], also one the user skipped:
     * its alarm still fires to read the mileage, so the drive check on the next one has a reading.
     */
    fun next(d: Departure, now: Long, zone: ZoneId = ZoneId.systemDefault(), includeSkipped: Boolean = false): Occurrence? =
        if (!d.enabled) null
        else occurrences(d, now, zone).firstOrNull { it.checkAt > now && (includeSkipped || it.readyAt != d.skipReadyAt) && it.readyAt > d.lastClaim }
    /**
     * Whether [o] is still a run of [latest] after edits made since the check began. Only the timing,
     * the car, enabled and a skip of this occurrence matter. Climate settings and the name can change
     * freely: the start uses the latest climate settings.
     */
    fun stillRuns(latest: Departure?, claimed: Departure, o: Occurrence, zone: ZoneId = ZoneId.systemDefault()): Boolean =
        latest != null && latest.enabled && latest.vehicleVin == claimed.vehicleVin && latest.skipReadyAt != o.readyAt &&
            occurrences(latest, o.checkAt, zone).any { it.readyAt == o.readyAt }
    /**
     * The occurrence being run right now: the departure service has claimed it (its check has started)
     * and its ready-by time hasn't passed. Only a claim counts, so a missed alarm never shows as under way.
     */
    fun underway(d: Departure, now: Long, zone: ZoneId = ZoneId.systemDefault()): Occurrence? =
        occurrences(d, now, zone).firstOrNull { it.readyAt == d.lastClaim && it.readyAt != d.skipReadyAt && it.checkAt <= now && now < it.readyAt }
    fun observe(old: DriveEvidence, mileage: Int, now: Long): DriveEvidence {
        if (mileage <= 0 || now <= old.observedAt) return old
        // Movement occurred sometime AFTER the previous observation, not necessarily now.
        // Never let an older odometer bound replace a more recent one (e.g. a drive the user confirmed).
        val lowerBound = if (old.odometer > 0 && mileage > old.odometer) maxOf(old.observedAt, old.lastDriveAfter) else old.lastDriveAfter
        return DriveEvidence(mileage, now, lowerBound)
    }
    /**
     * The scheduled occurrence of a repeating departure before [o], ignoring skips and claims,
     * or null for a one-off. Used so a weekday departure on Monday accepts a drive since Friday's.
     */
    fun previous(d: Departure, o: Occurrence, zone: ZoneId = ZoneId.systemDefault()): Occurrence? {
        if (d.days.isEmpty() || d.minute !in 0..1439) return null
        val date = Instant.ofEpochMilli(o.readyAt).atZone(zone).toLocalDate()
        val day = (1L..7L).map { date.minusDays(it) }.firstOrNull { it.dayOfWeek.value in d.days } ?: return null
        val ready = day.atTime(d.minute / 60, d.minute % 60).atZone(zone).toInstant().toEpochMilli()
        return Occurrence(ready, ready - CLIMATE_MS - CHECK_LEAD, ready - CLIMATE_MS)
    }
    /**
     * Whether the evidence shows a recent drive: within [recentHours], or since [sinceCheck]
     * (the previous scheduled check of the same departure, 0 if none). The second covers
     * Monday after a weekend at home; a car unused since the last departure still fails both.
     */
    fun drivenRecently(evidence: DriveEvidence, recentHours: Int, sinceCheck: Long, now: Long): Boolean {
        val after = evidence.lastDriveAfter
        if (after <= 0 || after > now) return false
        return now - after <= recentHours * HOUR + DRIVE_GRACE || (sinceCheck > 0 && after >= sinceCheck - DRIVE_GRACE)
    }
    fun eligibility(repeating: Boolean, battery: Int?, minimum: Int, evidence: DriveEvidence,
        recentHours: Int, aux: Int?, minimumAux: Int?, now: Long, sinceCheck: Long = 0): String? {
        if (battery == null || battery !in 0..100) return "Skipped: traction battery charge unavailable"
        if (battery < minimum) return "Skipped: traction battery below minimum"
        if (repeating && !drivenRecently(evidence, recentHours, sinceCheck, now)) return if (evidence.lastDriveAfter > 0)
            "Skipped: car not driven since the last departure" else "Skipped: the app hasn't seen the car driven yet"
        if (minimumAux != null && (aux == null || aux !in 0..100)) return "Skipped: 12V charge unavailable"
        if (minimumAux != null && aux!! < minimumAux) return "Skipped: 12V charge below minimum"
        return null
    }
    fun fahrenheit(celsius: Double): String = (celsius * 9.0 / 5.0 + 32.0).toString()
}
