package com.ioniqquick

import android.app.*
import android.content.*
import android.os.*
import android.net.Uri
import androidx.core.app.NotificationCompat
import com.bluedeck.data.repository.Result
import kotlinx.coroutines.*
import java.time.Instant

object Departures {
    private const val RESULT_CHANNEL="departures"
    private const val PRECHECK_CHANNEL="departure_precheck"
    fun allowed(context: Context): Boolean = Build.VERSION.SDK_INT < 31 || context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
    private fun pending(context: Context): PendingIntent = PendingIntent.getBroadcast(context,1,
        Intent(context,DepartureReceiver::class.java).setAction("com.ioniqquick.DEPARTURE"),PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    fun reschedule(context: Context,s: QuickState) {
        ContactCheck.schedule(context,s)
        val alarms=context.getSystemService(AlarmManager::class.java)
        alarms.cancel(pending(context))
        if(s.paused || !s.loggedIn || !allowed(context)) return
        // A single next alarm coalesces coincident departures and survives process death.
        val next=s.departures.mapNotNull { Policy.next(it,System.currentTimeMillis(),includeSkipped=true) }.minByOrNull { it.checkAt } ?: return
        try { alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,next.checkAt,pending(context)) }
        catch (_: SecurityException) { /* UI exposes missing alarm permission. */ }
    }
    private fun notification(context: Context,text: String,precheck: Boolean = false): Notification {
        val manager=context.getSystemService(NotificationManager::class.java)
        val channel=if(precheck) {
            NotificationChannel(PRECHECK_CHANNEL,"Departure precheck",NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            }
        } else NotificationChannel(RESULT_CHANNEL,"Departures",NotificationManager.IMPORTANCE_DEFAULT)
        manager.createNotificationChannel(channel)
        val open=PendingIntent.getActivity(context,0,Intent(context,MainActivity::class.java),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val builder=NotificationCompat.Builder(context,channel.id).setSmallIcon(R.drawable.ic_tile)
            .setContentTitle(context.getString(R.string.app_name)).setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text)).setContentIntent(open)
        if(precheck) {
            builder.setSilent(true).setPriority(NotificationCompat.PRIORITY_LOW)
                .setOngoing(true).setShowWhen(false)
        } else builder.setAutoCancel(true)
        return builder.build()
    }
    /**
     * Whether departure results can actually be seen. The precheck has its own channel,
     * so it can be turned off without hiding results; this catches the results channel itself being off.
     */
    fun resultsVisible(context: Context): Boolean {
        val manager=context.getSystemService(NotificationManager::class.java)
        // Create the channel first, so the settings screen for it exists even before the first result.
        val channel=manager.getNotificationChannel(RESULT_CHANNEL)
            ?: NotificationChannel(RESULT_CHANNEL,"Departures",NotificationManager.IMPORTANCE_DEFAULT).also { manager.createNotificationChannel(it) }
        return manager.areNotificationsEnabled() && channel.importance!=NotificationManager.IMPORTANCE_NONE
    }
    /** Opens the system screen for the departure results channel. */
    fun resultsSettings(context: Context): Intent =
        Intent(android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
            .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE,context.packageName)
            .putExtra(android.provider.Settings.EXTRA_CHANNEL_ID,RESULT_CHANNEL)
    fun precheckNotification(context: Context): Notification =
        notification(context,"Preparing scheduled departure",precheck=true)

    fun notify(context: Context,text: String) {
        try { context.getSystemService(NotificationManager::class.java).notify(8,notification(context,text)) }
        catch (_: SecurityException) { }
    }
}

class RestoreReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context,intent: Intent) {
        if(intent.action !in setOf(Intent.ACTION_BOOT_COMPLETED,Intent.ACTION_TIME_CHANGED,
                Intent.ACTION_TIMEZONE_CHANGED,Intent.ACTION_MY_PACKAGE_REPLACED,
                "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED")) return
        val pending=goAsync()
        context.graph.scope.launch {
            try { context.graph.ready.await(); Departures.reschedule(context,context.graph.state.value); ClimateEnd.schedule(context,context.graph.state.value) }
            finally { pending.finish() }
        }
    }
}
class DepartureReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context,intent: Intent) {
        if(intent.action!="com.ioniqquick.DEPARTURE") return
        // Only an explicit private alarm can start this short foreground service.
        try { context.startForegroundService(Intent(context,DepartureService::class.java)) }
        catch (_: Exception) { Departures.notify(context,"Departure could not run. Open the app to check permissions.") }
    }
}

class DepartureService : Service() {
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    override fun onBind(intent: Intent?) = null
    override fun onStartCommand(intent: Intent?,flags: Int,startId: Int): Int {
        startForeground(7,Departures.precheckNotification(this))
        val wake=getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"IoniqQuick:departure")
        wake.acquire(360_000)
        scope.launch {
            val g=graph
            try {
                // Room for a reading that gets no answer to be tried twice more (refreshForDeparture).
                withTimeout(330_000) {
                    g.ready.await()
                    g.operations.lock()
                    try { runDue(g) } finally { g.operations.unlock() }
                }
            } catch (_: Exception) {
                g.event("Departure interrupted; outcome may be unknown. No command retry.")
                Departures.notify(this@DepartureService,g.message.value)
            } finally {
                Departures.reschedule(this@DepartureService,g.state.value)
                if(wake.isHeld) wake.release()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }
    private suspend fun runDue(g: QuickGraph) {
        val now=System.currentTimeMillis()
        val s=g.state.value
        if(s.paused || !s.loggedIn) return
        // Reconstruct the occurrence due now. A late alarm is allowed only before departure.
        val due=s.departures.mapNotNull { d -> Policy.next(d,now-4*60_000L,includeSkipped=true)?.let { d to it } }
            .filter { (_,o)->o.checkAt<=now && o.readyAt>now }
            .sortedBy { it.second.readyAt }
        if(due.isEmpty()) { g.event("Departure missed; no late climate start"); return }
        // Skipped occurrences only read the mileage; a departure that isn't skipped takes priority.
        val running=due.filter { (d,o)->o.readyAt!=d.skipReadyAt }
        val (d,o)=running.firstOrNull() ?: due.first()
        // Persist the claim before touching the car: process death must never replay a start.
        g.update { it.copy(departures=it.departures.map { item ->
            if(due.any { pair->pair.first.id==item.id }) item.copy(lastClaim=due.first { pair->pair.first.id==item.id }.second.readyAt) else item }) }
        Departures.reschedule(this,g.state.value)
        if(running.isEmpty()) { readMileageOnly(g,d); return }
        if(running.size>1) g.event("Overlapping departures combined; earliest settings used")
        val v=s.vehicles.firstOrNull { it.vin==d.vehicleVin }
        if(v==null) { finish(g,"Skipped: scheduled vehicle unavailable"); return }
        val status=g.refreshForDeparture(v)
        if(status==null) { finish(g,"Skipped: vehicle status check failed (${g.lastFailure}).${g.offlineHint(v)}"); return }
        if(status.engineStatus) { finish(g,"Skipped: the car is in use"); return }
        val current=g.state.value
        val eligibility=Policy.eligibility(d.days.isNotEmpty(),
            if(status.tractionReported) status.evStatus?.batteryStatus else null,current.minimumBattery,
            current.evidence[v.vin] ?: DriveEvidence(),current.recentHours,
            if(status.auxReported) status.battery?.batteryLevel else null,
            if(current.checkAux) current.minimumAux else null,System.currentTimeMillis(),
            Policy.previous(d,o)?.checkAt ?: 0)
        if(eligibility!=null) { finish(g,eligibility); return }
        delay((o.startAt-System.currentTimeMillis()).coerceAtLeast(0))
        if(System.currentTimeMillis()>=o.readyAt) { finish(g,"Skipped: departure time has passed"); return }
        val latest=g.state.value.departures.firstOrNull {it.id==d.id}
        // Edits during the check (e.g. temperature) don't cancel the run. Only a change of time, day,
        // car, a skip or disabling does, and the new time is then scheduled as usual.
        if(g.state.value.paused || !Policy.stillRuns(latest,d,o)) {
            finish(g,"Skipped: departure time changed, skipped or disabled"); return
        }
        val climate=latest!!.climate
        // A start while climate is already running doesn't restart the car's timer (it only changes
        // temperature and defrost), so that climate would end early. Stop it and start again for the
        // full run with this departure's settings. Exception: plugged in and not started by this app,
        // which is most likely the car's own schedule (about 30 minutes): leave it, and say "Time to
        // leave" at the ready-by time.
        if(status.climateReported && status.airCtrlOn) {
            val ours=(g.state.value.climateFinishByVin[v.vin] ?: 0L)>System.currentTimeMillis()
            if((status.evStatus?.batteryPlugin ?: 0)!=0 && !ours) {
                g.climateEndsAt(v,o.readyAt)
                finish(g,"Climate already on while plugged in (probably the car's own schedule); left running"); return
            }
            g.progress.value=Progress.Sending
            val stopped=try { g.stop(v) } finally { g.progress.value=null }
            if(stopped !is Result.Success) {
                if(stopped is Result.Error) g.noteFailure(stopped)
                finish(g,"Climate already on and couldn't be stopped to restart it (${g.lastFailure}); left running"); return
            }
            val (_, off)=g.checkWithCar(v) { if(it.climateReported) !it.airCtrlOn else null }
            if(off!=true) { finish(g,"Climate already on; stop sent but not confirmed, so no restart"); return }
            g.climateStopped(v)
            g.event("Climate already on; stopped to restart for the full ${Policy.CLIMATE_MINUTES} minutes",show=false)
        }
        g.progress.value=Progress.Sending
        val sentAt=System.currentTimeMillis()
        val result=try { g.start(v,climate) } finally { g.progress.value=null }
        if(result !is Result.Success) {
            if(result is Result.Error) g.noteFailure(result)
            finish(g,"Scheduled climate failed (${g.lastFailure}); no automatic retry.${g.offlineHint(v)}"); return
        }
        // Same live check as a manual start: up to three readings of the car, then stop.
        val (data, shown)=g.checkWithCar(v) { if(it.climateReported) it.airCtrlOn else null }
        if(shown==false) g.climateStopped(v) else g.climateStarted(v,sentAt)
        finish(g,when {
            shown==true -> "Scheduled climate is on"
            shown==false -> "Scheduled climate: the car still reports climate off after $CHECK_RETRIES checks; no automatic restart"
            data==null -> "Scheduled climate sent; the car couldn't be checked (${g.lastFailure}).${g.offlineHint(v)}"
            else -> "Scheduled climate sent; the car didn't report its climate"
        })
    }
    /**
     * A departure the user skipped: no climate and no notification, but read the car once so the
     * next occurrence's drive check can compare against this one (e.g. Monday against Friday).
     */
    private suspend fun readMileageOnly(g: QuickGraph,d: Departure) {
        val v=g.state.value.vehicles.firstOrNull { it.vin==d.vehicleVin } ?: return
        val ok=g.refreshForDeparture(v)!=null
        g.event(if(ok) "Skipped as requested · mileage read for the drive check"
            else "Skipped as requested · mileage couldn't be read (${g.lastFailure})",show=false)
    }
    private suspend fun finish(g: QuickGraph,text: String) { g.event(text); Departures.notify(this,text) }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}

/**
 * "Time to leave" when climate finishes, however it was started (app, tile or departure).
 * One alarm at the earliest expected finish. Whether to notify is decided when it fires,
 * from the saved state, so climate stopped early or found off by a reading never notifies.
 */
object ClimateEnd {
    private const val CHANNEL="climate_finished"
    private const val GRACE=90_000L
    private fun pending(context: Context): PendingIntent = PendingIntent.getBroadcast(context,2,
        Intent(context,ClimateEndReceiver::class.java).setAction("com.ioniqquick.CLIMATE_END"),PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    fun schedule(context: Context,s: QuickState) {
        val alarms=context.getSystemService(AlarmManager::class.java)
        alarms.cancel(pending(context))
        if(!s.loggedIn) return
        val at=s.climateFinishByVin.values.filter { it>System.currentTimeMillis() }.minOrNull() ?: return
        try {
            if(Departures.allowed(context)) alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,at,pending(context))
            else alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,at,pending(context))
        } catch (_: SecurityException) { }
    }
    /** The notification text if climate is due to finish about now, or null if nothing should be posted. */
    fun message(s: QuickState,now: Long): String? {
        val vin=s.climateFinishByVin.entries.firstOrNull { kotlin.math.abs(it.value-now)<=GRACE }?.key ?: return null
        val departure=s.departures.firstOrNull { it.vehicleVin==vin && it.lastClaim>0 && kotlin.math.abs(it.lastClaim-now)<=10*60_000L }
        val prefix=departure?.let { "${it.name} ${"%02d:%02d".format(it.minute/60,it.minute%60)}: " } ?: ""
        return prefix+"climate has finished and the cabin is ready.".replaceFirstChar { if(prefix.isEmpty()) it.uppercaseChar() else it }
    }
    fun notify(context: Context,text: String) {
        val manager=context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL,"Climate finished",NotificationManager.IMPORTANCE_HIGH))
        val open=PendingIntent.getActivity(context,0,Intent(context,MainActivity::class.java),PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n=NotificationCompat.Builder(context,CHANNEL).setSmallIcon(R.drawable.ic_tile)
            .setContentTitle("Time to leave").setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open).setAutoCancel(true).setTimeoutAfter(30*60_000L).build()
        try { manager.notify(9,n) } catch (_: SecurityException) { }
    }
}

class ClimateEndReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context,intent: Intent) {
        if(intent.action!="com.ioniqquick.CLIMATE_END") return
        val pending=goAsync()
        context.graph.scope.launch {
            try {
                val g=context.graph
                g.ready.await()
                val now=System.currentTimeMillis()
                ClimateEnd.message(g.state.value,now)?.let { ClimateEnd.notify(context,it) }
                ClimateTile.update(context) // so an open Quick Settings shade stops saying "On"
                ClimateEnd.schedule(context,g.state.value) // another car's climate may finish later
            } finally { pending.finish() }
        }
    }
}
