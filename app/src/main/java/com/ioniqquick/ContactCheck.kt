package com.ioniqquick

import android.app.*
import android.content.*
import android.os.*
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale

/** A car that answered this recently doesn't need waking for the daily check. */
const val CONTACT_FRESH_MS = 12 * Policy.HOUR
/** Gap between tries: longer than [CAR_SILENT_MS], so a second failed try can flag an outage. */
const val CONTACT_RETRY_MS = 15 * 60_000L
const val CONTACT_TRIES = 3
/** A retry that couldn't run within this long (phone off, say) is dropped, not caught up. */
private const val RETRY_EXPIRY_MS = 2 * Policy.HOUR

/** The user's choice, or on whenever a departure could run. */
internal fun contactCheckOn(s: QuickState): Boolean =
    s.contactCheck ?: (!s.paused && s.departures.any { it.enabled })

/** Cars with a departure that could run, or the selected car if there are none. */
internal fun contactVins(s: QuickState): List<String> {
    val known = s.vehicles.map { it.vin }
    val planned = if (s.paused) emptyList() else s.departures.filter { it.enabled }.map { it.vehicleVin }
    return planned.distinct().filter { it in known }.ifEmpty { listOf(s.selected).filter { it in known } }
}

/** Not if the car answered in the last 12 hours, unless a reading has failed since. */
internal fun needsContactCheck(s: QuickState, vin: String, now: Long): Boolean =
    vin in s.silentSinceByVin || now - (s.answeredAtByVin[vin] ?: 0L) !in 0 until CONTACT_FRESH_MS

/** Which try a check starting now is: 1, or the next one if a retry is pending. */
internal fun contactTry(s: QuickState, now: Long): Int =
    if (s.contactRetryAt > 0 && now - s.contactRetryAt < RETRY_EXPIRY_MS) s.contactTry + 1 else 1

/**
 * After a failed try: whether the outage is certain enough to notify about, and not yet notified.
 * Never on one failed try alone, unless the car was already judged offline before it ([knownOffline]).
 */
internal fun shouldWarn(after: QuickState, vin: String, knownOffline: Boolean, attempt: Int): Boolean =
    vin !in after.offlineNotifiedByVin && vin in after.offlineSinceByVin && (knownOffline || attempt > 1)

/**
 * Moves [at] to just after any departure it could get in the way of. Both need the car to
 * themselves, and the departure reads it anyway. Claims are ignored, so the answer stays the
 * same once that departure has started.
 */
internal fun clearOfDepartures(s: QuickState, at: Long, zone: ZoneId): Long {
    if (s.paused) return at
    var time = at
    repeat(5) {
        val clash = s.departures.mapNotNull { Policy.next(it.copy(lastClaim = 0), time - 20 * 60_000L, zone, includeSkipped = true) }
            .filter { time > it.checkAt - 10 * 60_000L && time < it.readyAt + 60_000L }.maxByOrNull { it.readyAt } ?: return time
        time = clash.readyAt + 60_000L
    }
    return time
}

/** When the next check is due, or null if there is nothing to check. A missed one is not caught up. */
internal fun nextContactCheck(s: QuickState, now: Long, zone: ZoneId = ZoneId.systemDefault()): Long? {
    if (!s.loggedIn || !contactCheckOn(s) || contactVins(s).isEmpty()) return null
    if (s.contactRetryAt > 0 && now - s.contactRetryAt < RETRY_EXPIRY_MS)
        return clearOfDepartures(s, maxOf(s.contactRetryAt, now + 1000), zone)
    val minute = s.contactCheckMinute.coerceIn(0, 1439)
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    // From yesterday, because a late check moved past a departure can land after midnight.
    return (-1L..2L).map { today.plusDays(it).atTime(minute / 60, minute % 60).atZone(zone).toInstant().toEpochMilli() }
        .filter { it > s.contactClaimedAt }.map { clearOfDepartures(s, it, zone) }.firstOrNull { it > now }
}

/** The notification: what's wrong, which departure it threatens, and what to do. */
internal fun contactText(s: QuickState, vin: String, now: Long, zone: ZoneId = ZoneId.systemDefault()): String {
    val next = if (s.paused) null else s.departures.filter { it.vehicleVin == vin }.mapNotNull { Policy.next(it, now, zone) }.minByOrNull { it.readyAt }
    val departure = next?.let {
        val ready = Instant.ofEpochMilli(it.readyAt).atZone(zone)
        val days = java.time.temporal.ChronoUnit.DAYS.between(Instant.ofEpochMilli(now).atZone(zone).toLocalDate(), ready.toLocalDate())
        val day = when {
            days == 0L -> "Today's"
            days == 1L -> "Tomorrow's"
            days < 7L -> ready.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.UK) + "'s"
            else -> "Your next"
        }
        " $day ${"%02d:%02d".format(Locale.UK, ready.hour, ready.minute)} departure may not run."
    } ?: ""
    return "Hyundai is answering but your car isn't.$departure $RECONFIGURE_HINT If it's parked without signal, it should answer once it's moved."
}

/** Once a day, checks the car can still be reached, so a dropped connection is known before a departure needs it. */
object ContactCheck {
    private const val CHANNEL = "car_connection"
    private const val PROGRESS_CHANNEL = "car_connection_check"
    private const val ID = 10
    private fun pending(context: Context): PendingIntent = PendingIntent.getBroadcast(context, 3,
        Intent(context, ContactCheckReceiver::class.java).setAction("com.ioniqquick.CONTACT_CHECK"), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    /** Called from [Departures.reschedule], so it follows every change to departures and sign-in. */
    fun schedule(context: Context, s: QuickState) {
        val alarms = context.getSystemService(AlarmManager::class.java)
        alarms.cancel(pending(context))
        // Only an exact alarm may start the foreground service from the background.
        if (!Departures.allowed(context)) return
        val at = nextContactCheck(s, System.currentTimeMillis()) ?: return
        try { alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending(context)) } catch (_: SecurityException) { }
    }
    private fun builder(context: Context, channel: String, text: String) = NotificationCompat.Builder(context, channel)
        .setSmallIcon(R.drawable.ic_tile).setContentText(text).setContentIntent(PendingIntent.getActivity(context, 0,
            Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
    fun progress(context: Context): Notification {
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(PROGRESS_CHANNEL, "Daily connection check", NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        return builder(context, PROGRESS_CHANNEL, "Checking the car can be reached").setContentTitle(context.getString(R.string.app_name))
            .setSilent(true).setPriority(NotificationCompat.PRIORITY_LOW).setOngoing(true).setShowWhen(false).build()
    }
    fun notify(context: Context, vin: String, text: String) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Car can't be reached", NotificationManager.IMPORTANCE_DEFAULT))
        try { manager.notify(tag(vin), ID, builder(context, CHANNEL, text).setContentTitle("Your car can't be reached")
            .setStyle(NotificationCompat.BigTextStyle().bigText(text)).setAutoCancel(true).build()) }
        catch (_: SecurityException) { }
    }
    /** The car answered, so the warning no longer applies. */
    fun clear(context: Context, vin: String) = context.getSystemService(NotificationManager::class.java).cancel(tag(vin), ID)
    // One notification per car, without putting the VIN itself in the system's notification records.
    private fun tag(vin: String) = vin.hashCode().toString()

    suspend fun run(context: Context, g: QuickGraph) {
        val now = System.currentTimeMillis()
        val s = g.state.value
        if (!s.loggedIn || !contactCheckOn(s)) return
        val attempt = contactTry(s, now)
        // Claimed before touching the car, so a crash can't cause a loop of checks.
        g.update { it.copy(contactClaimedAt = now, contactRetryAt = 0, contactTry = attempt) }
        var again = false
        for (v in s.vehicles.filter { it.vin in contactVins(s) }) {
            if (!needsContactCheck(g.state.value, v.vin, now)) {
                if (attempt == 1) g.event("Daily check not needed: the car answered at ${clock(g.state.value.answeredAtByVin[v.vin] ?: now, now)}", show = false)
                continue
            }
            val knownOffline = v.vin in s.offlineSinceByVin
            if (g.refreshForDeparture(v) != null) { g.event("Daily check: the car answered", show = false); continue }
            val after = g.state.value
            if (!after.loggedIn) return // noteFailure has already said so
            val why = g.lastFailure
            when {
                v.vin in after.offlineNotifiedByVin -> g.event("Daily check: the car still isn't answering ($why)", show = false)
                // Not while Hyundai or the phone's network is down either.
                shouldWarn(after, v.vin, knownOffline, attempt) && g.hyundaiAnswers(v) -> {
                    g.update { it.copy(offlineNotifiedByVin = it.offlineNotifiedByVin + (v.vin to System.currentTimeMillis())) }
                    notify(context, v.vin, contactText(g.state.value, v.vin, System.currentTimeMillis()))
                    g.event("Daily check: the car didn't answer ($why). Notification sent.", show = false)
                }
                attempt < CONTACT_TRIES -> { again = true; g.event("Daily check: no reading from the car ($why). Trying again in about 15 minutes.", show = false) }
                else -> g.event("Daily check couldn't be completed ($why), so the car's connection is unknown", show = false)
            }
        }
        if (again) g.update { it.copy(contactRetryAt = System.currentTimeMillis() + CONTACT_RETRY_MS) }
    }
}

class ContactCheckReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != "com.ioniqquick.CONTACT_CHECK") return
        try { context.startForegroundService(Intent(context, ContactCheckService::class.java)) }
        catch (_: Exception) {
            val pending = goAsync()
            context.graph.scope.launch {
                try { context.graph.ready.await(); context.graph.event("Daily check couldn't start", show = false)
                    ContactCheck.schedule(context, context.graph.state.value) } finally { pending.finish() }
            }
        }
    }
}

/** Separate from [DepartureService], so finishing one never ends the other. */
class ContactCheckService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(11, ContactCheck.progress(this))
        val wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "IoniqQuick:contact")
        wake.acquire(360_000)
        scope.launch {
            val g = graph
            try {
                withTimeout(330_000) {
                    g.ready.await()
                    g.operations.lock()
                    g.busy.value = true
                    try { ContactCheck.run(this@ContactCheckService, g) } finally { g.busy.value = false; g.operations.unlock() }
                }
            } catch (_: Exception) {
                g.event("Daily check interrupted", show = false)
            } finally {
                ContactCheck.schedule(this@ContactCheckService, g.state.value)
                if (wake.isHeld) wake.release()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}
