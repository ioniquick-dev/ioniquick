package com.ioniqquick

import android.app.Application
import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.bluedeck.data.api.Region
import com.bluedeck.data.demo.DemoVehicleStore
import com.bluedeck.data.models.Vehicle
import com.bluedeck.data.models.VehicleStatusData
import com.bluedeck.data.repository.*
import com.bluedeck.data.repository.Result
import com.google.gson.Gson
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

class QuickApp : Application() {
    val graph by lazy { QuickGraph(this) }
    override fun onCreate() { super.onCreate(); graph }
}
val Context.graph: QuickGraph get() = (applicationContext as QuickApp).graph

data class ChargeLimits(val ac: Int, val dc: Int)
data class SentLimits(val ac: Int, val dc: Int, val at: Long)

data class QuickState(val vehicles: List<Vehicle> = emptyList(), val selected: String = "",
    val snapshot: VehicleStatusData? = null, val receivedAt: Long = 0, val live: Boolean = false,
    val climate: Climate = Climate(), val departures: List<Departure> = emptyList(),
    val evidence: Map<String,DriveEvidence> = emptyMap(), val minimumBattery: Int = 20,
    val recentHours: Int = 36, val checkAux: Boolean = false, val minimumAux: Int = 50,
    val events: List<Event> = emptyList(),
    val paused: Boolean = false, val loggedIn: Boolean = false, val demo: Boolean = false,
    val climateFinishByVin: Map<String, Long> = emptyMap(),
    val chargeLimitsByVin: Map<String, ChargeLimits> = emptyMap(),
    /** When the charging section shown was actually received; older than receivedAt if carried over. */
    val evReceivedAt: Long = 0,
    /** Seconds to wait before reading the car after a command, and between retries. */
    val checkDelaySeconds: Int = 8,
    val sentLimitsByVin: Map<String, SentLimits> = emptyMap(),
    /** The account's departures, set aside while demo mode is on so demo ones never mix with them. */
    val setAside: List<Departure> = emptyList(),
    /** Start of the current run of failed live readings, per car, while Hyundai itself was answering. */
    val silentSinceByVin: Map<String, Long> = emptyMap(),
    /** Set to the start of that run once the car's Bluelink connection is judged offline. */
    val offlineSinceByVin: Map<String, Long> = emptyMap(),
    /** Finished outages, newest first. Kept apart from [events], which only holds a few days. */
    val outages: List<Outage> = emptyList(),
    /** Daily connection check: null until the user chooses, meaning on while a departure is set. */
    val contactCheck: Boolean? = null,
    val contactCheckMinute: Int = 20 * 60,
    /** When the last check started; its pending retry (0 if none) and which try it was. */
    val contactClaimedAt: Long = 0, val contactRetryAt: Long = 0, val contactTry: Int = 0,
    /** Last live reading that worked, per car. */
    val answeredAtByVin: Map<String, Long> = emptyMap(),
    /** When the daily check warned about the current outage, so it warns once. */
    val offlineNotifiedByVin: Map<String, Long> = emptyMap()) {
    val vehicle: Vehicle? get() = vehicles.firstOrNull { it.vin == selected }
    /**
     * Charge limits from the latest status, or the last ones the car reported or accepted.
     * Hyundai's cached status sometimes omits them; null means genuinely unknown, never a guess.
     */
    /** Limits Hyundai accepted that no live reading from the car has confirmed yet. */
    fun limitsUnconfirmed(): Boolean = sentLimitsByVin[selected]?.let { !(live && receivedAt > it.at) } ?: false
    fun chargeLimits(): ChargeLimits? = sentLimitsByVin[selected]
        // Limits Hyundai just accepted win until a live reading from the car comes in after them;
        // Hyundai's cached status keeps the old values for a while.
        ?.takeUnless { live && receivedAt > it.at }?.let { ChargeLimits(it.ac, it.dc) }
        ?: snapshot?.evStatus?.let { ev ->
        val ac = ev.acChargeTarget; val dc = ev.dcChargeTarget
        if (ac != null && dc != null) ChargeLimits(ac, dc) else null
    } ?: chargeLimitsByVin[selected]
    /** Finish time this app expects for climate it started, if still in the future. */
    fun climateFinish(now: Long): Long? = climateFinishByVin[selected]?.takeIf { it > now }
    /**
     * The shown reading was taken during a climate run this app timed, and that run has since ended.
     * Its "on" says nothing about now. A reading within a minute of the end counts as part of the
     * run, as the car can take a few seconds to switch off; any later one is believed as usual.
     */
    private fun readingFromEndedRun(now: Long): Boolean = climateFinishByVin[selected]?.let {
        it <= now && receivedAt < it + CLIMATE_END_GRACE_MS } ?: false
    /**
     * The car reported itself switched on (Ready) in a reading from the last 30 minutes.
     * Hyundai refuses remote climate then, and its climate is controlled from inside the car.
     * Not while the car is plugged in (it can't be driven) or running climate this app started,
     * as the car may report itself "on" during remote climate; that must never block Stop.
     */
    fun carInUse(now: Long): Boolean = snapshot?.engineStatus == true && now - receivedAt < 30 * 60_000L &&
        (snapshot.evStatus?.batteryPlugin ?: 0) == 0 && climateFinish(now) == null && !readingFromEndedRun(now)
    /** Best local belief, without asking the car: our own accepted start, or a recent "on" report. */
    fun climateRunning(now: Long): Boolean = climateFinish(now) != null ||
        (snapshot?.climateReported == true && snapshot.airCtrlOn && now - receivedAt < 30 * 60_000L && !readingFromEndedRun(now))
    /** What the car itself last reported running, e.g. "defrost · wheel"; null unless it reported climate on. */
    fun carClimate(now: Long): String? = snapshot?.takeIf { it.climateReported && it.airCtrlOn && now - receivedAt < 30 * 60_000L && !readingFromEndedRun(now) }
        ?.let { carClimateText(it.defrost, it.steerWheelHeat, it.sideBackWindowHeat) }
}

/** How long after a timed run ends a reading of "on" is still put down to that run. */
private const val CLIMATE_END_GRACE_MS = 60_000L

/** The extras the car reports on, for showing beside the climate state. */
internal fun carClimateText(defrost: Boolean, wheel: Int, rear: Int): String =
    listOfNotNull("defrost".takeIf { defrost }, "wheel".takeIf { wheel > 0 }, "rear & mirrors".takeIf { rear > 0 })
        .joinToString(" · ").ifEmpty { "no defrost or heaters" }

/** One spell with the car's Bluelink offline: first failed reading to first one that worked. */
data class Outage(val from: Long, val to: Long)

/** How long live readings must have been failing before the car's connection is suspected. */
const val CAR_SILENT_MS = 10 * 60_000L
/** After Hyundai itself didn't answer, wait this long before asking it again. */
const val HYUNDAI_CHECK_GAP_MS = 60_000L
const val RECONFIGURE_HINT = "In the car: Settings > Bluelink > Reconfigure."

internal fun dueOfflineCheck(silentSince: Long?, offlineSince: Long?, now: Long): Boolean =
    silentSince != null && offlineSince == null && now - silentSince >= CAR_SILENT_MS

/** A refused sign-in says nothing about whether the car is reachable. */
internal fun countsAsSilence(code: Int?): Boolean = code != 401 && code != 403

/** [st] after a live reading worked: the silence is over, and a flagged outage is filed. */
internal fun carAnswered(st: QuickState, vin: String, now: Long): QuickState {
    val from = st.offlineSinceByVin[vin]
    return st.copy(silentSinceByVin = st.silentSinceByVin - vin, offlineSinceByVin = st.offlineSinceByVin - vin,
        offlineNotifiedByVin = st.offlineNotifiedByVin - vin, answeredAtByVin = st.answeredAtByVin + (vin to now),
        outages = if (from == null) st.outages else (listOf(Outage(from, now)) + st.outages).take(200))
}

/** Outage dates for the diagnostics export, newest first; empty if there have been none. */
internal fun outageLines(st: QuickState): List<String> =
    st.offlineSinceByVin.values.sortedDescending().map { "${Instant.ofEpochMilli(it)} to now (still offline)" } +
        st.outages.map { "${Instant.ofEpochMilli(it.from)} to ${Instant.ofEpochMilli(it.to)}" }

/** "HH:mm" for a time today, otherwise with the date. */
internal fun clock(at: Long, now: Long, zone: ZoneId = ZoneId.systemDefault()): String {
    val time = Instant.ofEpochMilli(at).atZone(zone)
    val today = time.toLocalDate() == Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    return time.format(DateTimeFormatter.ofPattern(if (today) "HH:mm" else "d MMM HH:mm", Locale.UK))
}

const val CHECK_RETRIES = 3
/** Wait before trying a departure's reading again after it got no answer. */
const val NO_ANSWER_GAP_MS = 15_000L
/** Charge-limit changes take the car longer to settle: on the test car 5 s never worked, 8 s did. */
const val LIMITS_MIN_DELAY_SECONDS = 8

/** Stages of a command in flight. Shown live; only the outcome goes in the activity log. */
sealed interface Progress {
    /** Sending the command to Hyundai. */
    data object Sending : Progress
    /** Waiting before reading the car; [retry] 0 is the first reading, [busy] if the last reading was refused. */
    data class Waiting(val until: Long, val retry: Int, val busy: Boolean) : Progress
    /** Reading the car now; [sent] once a command has gone, so the label says the command is already on its way. */
    data class Reading(val retry: Int, val sent: Boolean) : Progress

    /** Full line for the climate card and charging tab, with a countdown while waiting. */
    fun text(now: Long): String = when (this) {
        Sending -> "Sending to the car…"
        is Waiting -> {
            val secs = ((until - now + 999) / 1000).coerceAtLeast(0)
            when {
                retry == 0 -> "Command sent · checking status in $secs s…"
                busy -> "Car busy · retry $retry of $CHECK_RETRIES in $secs s…"
                else -> "No change yet · retry $retry of $CHECK_RETRIES in $secs s…"
            }
        }
        is Reading -> when {
            !sent -> "Checking status…"
            retry == 0 -> "Command sent · checking status…"
            else -> "Command sent · checking status · retry $retry of $CHECK_RETRIES…"
        }
    }
    /** Short label for buttons and the Quick Settings tile. */
    val short: String get() = when (this) {
        Sending -> "Sending…"
        is Waiting -> if (retry == 0) "Sent · waiting…" else "Sent · retry $retry of $CHECK_RETRIES…"
        is Reading -> when {
            !sent -> "Checking status…"
            retry == 0 -> "Sent · checking status…"
            else -> "Sent · retry $retry of $CHECK_RETRIES…"
        }
    }
}
private const val RETRY_GAP_MS = 5_000L

class QuickGraph(private val context: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val preferences = PreferencesManager(context)
    /** Email and password, AES-GCM encrypted with a Keystore key that never leaves this phone. */
    private val credentials = SecureCredentialsManager(context)
    val repository = VehicleRepository(preferences, credentials, DemoVehicleStore())
    private val reSignIn = Mutex()
    private val gson = Gson()
    private val key = stringPreferencesKey("ioniq_quick_state_v1")
    private val stateLock = Mutex()
    val operations = Mutex()
    private val _state = MutableStateFlow(QuickState())
    val state = _state.asStateFlow()
    val busy = MutableStateFlow(false)
    val loaded = MutableStateFlow(false)
    val message = MutableStateFlow("")
    /** When [message] was set, so the card can say when a result came in. */
    val messageAt = MutableStateFlow(0L)
    val ready = scope.async {
        try {
            val raw = context.dataStore.data.first()[key]
            _state.value = raw?.let { gson.fromJson(it,QuickState::class.java) } ?: QuickState()
            _state.value = _state.value.copy(loggedIn=preferences.isLoggedIn.first())
            // The line under the climate button is for this session's results only; older ones are in Activity.
            message.value = ""
            Departures.reschedule(context,_state.value)
        } catch (_: Exception) { message.value="Saved data could not be opened. Sign in again." }
        finally { loaded.value=true }
    }
    suspend fun update(change: (QuickState)->QuickState) = stateLock.withLock {
        val next = change(_state.value)
        context.dataStore.edit { it[key] = gson.toJson(next) }
        _state.value = next
    }
    /** Logs [text]; with [show], also makes it the line under the climate button. */
    suspend fun event(text: String, show: Boolean = true) {
        // Callers pass fixed operational messages only, never raw backend responses.
        if(show) { message.value=text; messageAt.value=System.currentTimeMillis() }
        update { it.copy(events=(listOf(Event(System.currentTimeMillis(),text))+it.events).take(150)) }
    }
    fun launch(block: suspend QuickGraph.()->Unit) {
        scope.launch {
            ready.await()
            if (!operations.tryLock()) return@launch
            busy.value=true
            // Room for a command, its four readings and a check that Hyundai itself is answering.
            try { withTimeout(210_000) { block() } }
            catch (_: TimeoutCancellationException) { event("Timed out; outcome may be unknown. Check status before retrying.") }
            catch (_: Exception) { event("Could not complete the request. Check connection and account.") }
            finally { busy.value=false; operations.unlock() }
        }
    }
    suspend fun signIn(email: String, password: String, demo: Boolean = false) {
        preferences.setRegion(Region.EU.name)
        preferences.setStayLoggedIn30Days(true)
        val result=if(demo) repository.enterDemoMode() else repository.login(email,password)
        if(result !is Result.Success) { event("Sign-in failed. Check credentials or complete verification in myHyundai."); return }
        preferences.setStayLoggedIn30Days(true)
        // Saved so the app can sign in again by itself when Hyundai ends the session.
        if(!demo) credentials.saveCredentials(email.trim(),password,"") else credentials.clearSavedCredentials()
        when(val fleet=repository.getVehicles()) {
            is Result.Success -> {
                val selected=fleet.data.firstOrNull()?.vin.orEmpty()
                val vins=fleet.data.map { v -> v.vin }.toSet()
                update { st -> signedIn(st,vins,demo).copy(vehicles=fleet.data,selected=selected,snapshot=null,receivedAt=0) }
                Departures.reschedule(context,state.value)
                event(if(demo) "Demo mode — no vehicle commands" else "Signed in")
                state.value.vehicle?.let { refresh(it,false) }
            }
            else -> event("Signed in, but vehicle list unavailable. Try signing in again.")
        }
    }
    /**
     * Hyundai sometimes refuses to renew the sign-in, and the backend then ends the session.
     * If that happens during [call], sign in again with the saved email and password and
     * retry once. A call that failed for that reason never reached the car, so retrying is safe.
     */
    private suspend fun <T> withSignIn(call: suspend () -> Result<T>): Result<T> {
        val first=call()
        if(first !is Result.Error || state.value.demo || preferences.isLoggedIn.first()) return first
        return if(signInAgain()) call() else first
    }
    /** With [fresh], signs in again even though the session still looks valid (its renewal got no answer). */
    private suspend fun signInAgain(fresh: Boolean = false): Boolean = reSignIn.withLock {
        if(!fresh && preferences.isLoggedIn.first()) return true // another call already did it
        val saved=credentials.getSavedCredentials() ?: return false
        preferences.setRegion(Region.EU.name)
        preferences.setStayLoggedIn30Days(true)
        val ok=repository.login(saved.username,saved.password) is Result.Success && preferences.isLoggedIn.first()
        event(when {
            fresh && ok -> "Signed in afresh after no answer from Hyundai"
            fresh -> "Signing in afresh after no answer from Hyundai didn't work"
            ok -> "Hyundai ended the sign-in; signed in again automatically"
            else -> "Hyundai ended the sign-in and signing in again didn't work"
        },show=false)
        ok
    }
    suspend fun refresh(v: Vehicle, live: Boolean): VehicleStatusData? {
        return when(val result=withSignIn { repository.getVehicleStatus(v.vin,forceRefresh=live,registrationId=v.regId,generation=v.generation,brandIndicator=v.brandIndicator) }) {
            is Result.Success -> {
                val now=System.currentTimeMillis()
                val data=if(state.value.demo) result.data.copy(tractionReported=true,auxReported=true,lockReported=true,climateReported=true,chargeReported=true) else result.data
                // Hyundai's cached status sometimes omits the whole charging section. Keep the last
                // one for display (with its age), but callers still get the raw reply, so departure
                // checks never act on carried-over battery data.
                val previous=state.value.snapshot?.takeIf { state.value.selected==v.vin }
                val hasEv=data.evStatus!=null
                val shown=if(!hasEv && previous?.evStatus!=null)
                    data.copy(evStatus=previous.evStatus,chargeReported=previous.chargeReported,tractionReported=previous.tractionReported) else data
                update { s -> s.copy(snapshot=if(s.selected==v.vin) shown else s.snapshot,
                    evReceivedAt=if(s.selected==v.vin && hasEv) now else s.evReceivedAt,
                    sentLimitsByVin=if(live && hasEv) s.sentLimitsByVin-v.vin else s.sentLimitsByVin,
                    receivedAt=if(s.selected==v.vin) now else s.receivedAt,
                    live=if(s.selected==v.vin) live else s.live,
                    chargeLimitsByVin=data.evStatus?.let { ev -> val ac=ev.acChargeTarget; val dc=ev.dcChargeTarget
                        if(ac!=null && dc!=null) s.chargeLimitsByVin+(v.vin to ChargeLimits(ac,dc)) else null } ?: s.chargeLimitsByVin,
                    climateFinishByVin=if(live && data.climateReported && !data.airCtrlOn)
                        s.climateFinishByVin-v.vin else s.climateFinishByVin,
                    evidence=if(live) s.evidence + (v.vin to Policy.observe(s.evidence[v.vin] ?: DriveEvidence(),result.data.totalMileage,now)) else s.evidence) }
                // Without an odometer the drive check can't move on, so say so instead of failing silently.
                if(live && !state.value.demo && result.data.totalMileage<=0)
                    event("Reading from the car had no odometer; drive check not updated",show=false)
                lastFailure=""; lastNoAnswer=false
                if(live) liveAnswered(v)
                data
            }
            is Result.Error -> {
                noteFailure(result)
                if(live && countsAsSilence(result.code)) liveFailed(v)
                null
            }
        }
    }
    @Volatile private var hyundaiSilentAt = 0L
    /**
     * A live reading failed. If Hyundai still serves its saved status, the car is the one not
     * answering: note when that began, and once it has lasted [CAR_SILENT_MS] say its Bluelink
     * connection has probably dropped. If Hyundai doesn't answer either, the phone's network or
     * Hyundai is the problem, so nothing is held against the car. Reading the saved status never
     * wakes the car, and bypasses refresh() so the shown status and lastFailure stay as they are.
     */
    private suspend fun liveFailed(v: Vehicle) {
        val s=state.value; val now=System.currentTimeMillis()
        if(s.demo || !s.loggedIn) return
        val since=s.silentSinceByVin[v.vin]
        if(since!=null && !dueOfflineCheck(since,s.offlineSinceByVin[v.vin],now)) return
        if(now-hyundaiSilentAt in 0 until HYUNDAI_CHECK_GAP_MS) return
        if(!hyundaiAnswers(v)) { hyundaiSilentAt=System.currentTimeMillis(); return }
        if(since==null) { update { it.copy(silentSinceByVin=it.silentSinceByVin+(v.vin to now)) }; return }
        update { it.copy(offlineSinceByVin=it.offlineSinceByVin+(v.vin to since)) }
        event("Hyundai is answering but the car hasn't since ${clock(since,now)}. Its Bluelink connection has probably dropped. $RECONFIGURE_HINT")
    }
    private suspend fun liveAnswered(v: Vehicle) {
        val s=state.value; val now=System.currentTimeMillis()
        update { carAnswered(it,v.vin,now) }
        ContactCheck.clear(context,v.vin)
        s.offlineSinceByVin[v.vin]?.let { event("The car is answering again (Bluelink was down from ${clock(it,now)})",show=false) }
    }
    /** Whether Hyundai serves its saved status right now. Never wakes the car or changes what's shown. */
    suspend fun hyundaiAnswers(v: Vehicle): Boolean =
        withSignIn { repository.getVehicleStatus(v.vin,forceRefresh=false,registrationId=v.regId,generation=v.generation,brandIndicator=v.brandIndicator) } is Result.Success
    /** Added to failure messages while the car is judged offline; "" otherwise. */
    fun offlineHint(v: Vehicle): String =
        if(v.vin in state.value.offlineSinceByVin) " The car's Bluelink looks offline. $RECONFIGURE_HINT" else ""
    /** The last failure got no answer at all (network, or a sign-in renewal that didn't complete). */
    @Volatile private var lastNoAnswer = false
    /**
     * A live reading for a departure, which has only one chance. A reading that gets no answer is
     * tried again after [NO_ANSWER_GAP_MS] (the phone's network may still be waking up), and then once
     * more after signing in afresh with the saved details, since a renewal that went unanswered can
     * leave a session that looks valid but isn't. Any other failure is final.
     */
    suspend fun refreshForDeparture(v: Vehicle): VehicleStatusData? {
        refresh(v,true)?.let { return it }
        for(attempt in 1..2) {
            if(!lastNoAnswer || !state.value.loggedIn || state.value.demo) return null
            event("No answer from Hyundai; trying again",show=false)
            delay(NO_ANSWER_GAP_MS)
            if(attempt==2 && !signInAgain(fresh=true)) return null
            refresh(v,true)?.let { return it }
        }
        return null
    }
    /** Short, fixed reason for the most recent failed call ("" if the last call worked). */
    @Volatile var lastFailure: String = ""
        private set
    /**
     * Records why a call failed using only a category and HTTP status code: never the
     * server's text, which can echo account details. If the repository ended the session
     * (renewal refused), the app returns to sign-in instead of failing silently forever.
     */
    suspend fun noteFailure(error: Result.Error) {
        val stillSignedIn = state.value.demo || runCatching { preferences.isLoggedIn.first() }.getOrDefault(true)
        lastFailure = failureReason(error.code, stillSignedIn)
        lastNoAnswer = error.code==null && stillSignedIn
        if (!stillSignedIn) {
            update { it.copy(loggedIn=false) }
            Departures.reschedule(context,state.value)
            event("Hyundai ended the sign-in. Sign in again to resume departures.")
            Departures.notify(context,"Sign in again: Hyundai ended the session")
        }
    }
    suspend fun start(v: Vehicle, climate: Climate): Result<Unit> =
        withSignIn { repository.startClimate(
            vin=v.vin,tempF=Policy.fahrenheit(climate.temperature),defrost=climate.defrost,heatedSteering=climate.wheel,rearHeating=climate.rear,
            durationMinutes=Policy.CLIMATE_MINUTES,isEv=true,registrationId=v.regId,generation=v.generation,brandIndicator=v.brandIndicator) }
            .also { repository.takeLastEuropeCommand() } // Hyundai's command records don't track completion here.

    suspend fun stop(v: Vehicle): Result<Unit> =
        withSignIn { repository.stopClimate(v.vin,true,v.regId,v.generation,v.brandIndicator) }
            .also { repository.takeLastEuropeCommand() }

    /**
     * Climate runs for [Policy.CLIMATE_MINUTES] from when the car started it. [sentAt] is when the
     * start command went out: the run time counts from then, not from the check. Only call this for
     * climate this app saw go from off to on: a start sent while climate is already running doesn't
     * restart the car's timer (seen on the test car), so the end time would be wrong.
     */
    suspend fun climateStarted(v: Vehicle, sentAt: Long = System.currentTimeMillis()) =
        climateEndsAt(v, sentAt+Policy.CLIMATE_MINUTES*60_000L)
    /** Records when climate is expected to end, for the countdown and "Time to leave". */
    suspend fun climateEndsAt(v: Vehicle, at: Long) {
        update { it.copy(climateFinishByVin=it.climateFinishByVin+(v.vin to at)) }
        ClimateEnd.schedule(context,state.value)
    }
    suspend fun climateStopped(v: Vehicle) {
        update { it.copy(climateFinishByVin=it.climateFinishByVin-v.vin) }
        ClimateEnd.schedule(context,state.value)
    }

    /** What a command in flight is doing, for the climate card, charging tab and tile; null when idle. */
    val progress = MutableStateFlow<Progress?>(null)

    /**
     * Hyundai's saved status lags behind the car, so after a command read the car itself.
     * First reading after the user's chosen delay (default 8 s). If it fails (the car refuses
     * readings while busy) or doesn't show the change yet, retry every 5 s, up to 3 times.
     * Returns the last successful reading (null if none) and whether it shows the change.
     */
    suspend fun checkWithCar(v: Vehicle, minDelaySeconds: Int = 0, shows: (VehicleStatusData) -> Boolean?): Pair<VehicleStatusData?, Boolean?> {
        try {
            var last: VehicleStatusData?=null
            var verdict: Boolean?=null
            var busyLast=false
            for(attempt in 0..CHECK_RETRIES) {
                val wait=if(attempt==0) maxOf(state.value.checkDelaySeconds.coerceIn(3, 30),minDelaySeconds)*1000L else RETRY_GAP_MS
                progress.value=Progress.Waiting(System.currentTimeMillis()+wait,attempt,busyLast)
                ClimateTile.update(context)
                delay(wait)
                progress.value=Progress.Reading(attempt,sent=true)
                ClimateTile.update(context)
                val data=refresh(v,true)
                if(!state.value.loggedIn) return last to verdict
                busyLast=data==null
                if(data!=null) { last=data; verdict=shows(data); if(verdict==true) return last to verdict }
            }
            return last to verdict
        } finally { progress.value=null; ClimateTile.update(context) }
    }

    suspend fun command(action: String) {
        val s=state.value; val v=s.vehicle ?: return
        // A start sent while climate is already running (from the official app, or the car's own
        // schedule) changes its temperature and defrost but not its heaters or its end time. So read
        // the car first and leave climate started elsewhere alone. If the reading fails, start anyway.
        if(action=="start") {
            progress.value=Progress.Reading(0,sent=false); ClimateTile.update(context)
            val before=try { refresh(v,true) } finally { progress.value=null }
            if(!state.value.loggedIn) return
            if(before!=null && before.climateReported && before.airCtrlOn) {
                event("Climate is already on, started elsewhere. Nothing sent, so its settings stay as they are.")
                ClimateTile.update(context); return
            }
        }
        progress.value=Progress.Sending; ClimateTile.update(context)
        val sentAt=System.currentTimeMillis()
        val result=try { when(action) {
            "start" -> start(v,s.climate)
            "stop" -> withSignIn { repository.stopClimate(v.vin,true,v.regId,v.generation,v.brandIndicator) }
            "lock" -> withSignIn { repository.lockDoors(v.vin,v.regId,v.generation,v.brandIndicator) }
            "unlock" -> withSignIn { repository.unlockDoors(v.vin,v.regId,v.generation,v.brandIndicator) }
            "charge" -> withSignIn { repository.startCharging(v.vin,v.regId,v.generation,v.brandIndicator,v.vehicleIdentifier) }
            "stopcharge" -> withSignIn { repository.stopCharging(v.vin,v.regId,v.generation,v.brandIndicator,v.vehicleIdentifier) }
            else -> return
        } } finally { progress.value=null }
        repository.takeLastEuropeCommand()
        if(result !is Result.Success) {
            if (result is Result.Error) noteFailure(result)
            if (state.value.loggedIn) event("Didn't go through ($lastFailure). Check the car's status before trying again.${offlineHint(v)}")
            ClimateTile.update(context)
            return
        }
        val words=CommandWords.of(action)
        event(words.sent, show=false)
        val (data, shown)=checkWithCar(v) { words.shows(it) }
        if(!state.value.loggedIn) return
        when {
            shown==true -> {
                if(action=="start") climateStarted(v,sentAt)
                if(action=="stop") climateStopped(v)
                event(words.done)
            }
            data==null -> {
                // Couldn't read the car: keep the best belief that the command worked.
                if(action=="start") climateStarted(v,sentAt)
                if(action=="stop") climateStopped(v)
                event("${words.sent}, but the car couldn't be checked after $CHECK_RETRIES retries ($lastFailure). Refresh later to confirm.${offlineHint(v)}")
            }
            shown==false -> {
                if(action=="start") climateStopped(v)
                event("${words.notShown} after $CHECK_RETRIES retries")
            }
            else -> {
                if(action=="start") climateStarted(v,sentAt)
                if(action=="stop") climateStopped(v)
                event("${words.sent}; the car didn't report ${words.what}. Refresh later to confirm.")
            }
        }
        ClimateTile.update(context)
    }
    suspend fun targets(ac: Int,dc: Int) {
        val v=state.value.vehicle ?: return
        progress.value=Progress.Sending
        val result=try { withSignIn { repository.setChargeTarget(v.vin,ac,dc,v.regId,v.generation,v.brandIndicator) } } finally { progress.value=null }
        repository.takeLastEuropeCommand()
        if(result !is Result.Success) {
            if(result is Result.Error) noteFailure(result)
            if(state.value.loggedIn) event("Charge limit request failed ($lastFailure).${offlineHint(v)}")
            return
        }
        // Remember what Hyundai accepted, in case later saved statuses omit or lag the limits.
        update { it.copy(chargeLimitsByVin=it.chargeLimitsByVin+(v.vin to ChargeLimits(ac,dc)),
            sentLimitsByVin=it.sentLimitsByVin+(v.vin to SentLimits(ac,dc,System.currentTimeMillis()))) }
        event("Charge limits sent", show=false)
        val (data, shown)=checkWithCar(v,LIMITS_MIN_DELAY_SECONDS) { d ->
            val carAc=d.evStatus?.acChargeTarget; val carDc=d.evStatus?.dcChargeTarget
            if(carAc==null || carDc==null) null else carAc==ac && carDc==dc
        }
        if(!state.value.loggedIn) return
        val carAc=data?.evStatus?.acChargeTarget; val carDc=data?.evStatus?.dcChargeTarget
        event(when {
            shown==true -> "Charge limits confirmed by the car: home $ac%, rapid $dc%"
            data==null -> "Couldn't check the new limits with the car after $CHECK_RETRIES retries ($lastFailure). Refresh later to confirm.${offlineHint(v)}"
            carAc==null || carDc==null -> "The car didn't report its limits. Refresh later to confirm."
            else -> "The car still reports home $carAc%, rapid $carDc% after $CHECK_RETRIES retries"
        })
    }
    suspend fun saveDeparture(d: Departure) {
        // The claim belongs to the departure service. An editor opened before the check holds an
        // older claim, and saving it must not wipe the one for the run under way.
        update { s ->
            val claim=s.departures.firstOrNull { it.id==d.id }?.lastClaim ?: 0L
            s.copy(departures=s.departures.filterNot { it.id==d.id }+d.copy(lastClaim=maxOf(claim,d.lastClaim)))
        }
        Departures.reschedule(context,state.value)
        event("Departure saved", show=false)
    }
    suspend fun removeDeparture(id: String) {
        update { it.copy(departures=it.departures.filterNot { d->d.id==id }) }
        Departures.reschedule(context,state.value)
    }
    suspend fun logout() {
        update { signedOut(it) }
        Departures.reschedule(context,state.value)
        repository.logout()
        credentials.clearSavedCredentials()
        event("Signed out; departures kept for when you sign in again")
    }
}

/**
 * Departures for the account's own cars survive signing in; ones for cars it doesn't have are
 * dropped. Demo mode starts empty and sets the account's departures aside until it ends.
 */
internal fun signedIn(st: QuickState, vins: Set<String>, demo: Boolean): QuickState {
    val own=if(st.demo) st.setAside else st.departures
    return st.copy(loggedIn=true,demo=demo,
        departures=if(demo) emptyList() else own.filter { it.vehicleVin in vins },
        setAside=if(demo) own else emptyList())
}

/**
 * Departures and drive evidence stay, so signing back in to the same account picks them up.
 * Nothing runs while signed out: Departures.reschedule needs loggedIn.
 */
internal fun signedOut(st: QuickState): QuickState =
    st.copy(departures=if(st.demo) st.setAside else st.departures,setAside=emptyList(),
        vehicles=emptyList(),selected="",snapshot=null,loggedIn=false,demo=false,climateFinishByVin=emptyMap(),contactRetryAt=0)

/** Fixed wording only, so the activity log can tell failures apart without storing server text. */
internal fun failureReason(code: Int?, stillSignedIn: Boolean): String = when {
    !stillSignedIn -> "sign-in ended"
    code == null -> "no answer: network or sign-in renewal"
    code == 401 || code == 403 -> "sign-in refused, HTTP $code"
    code == 408 || code == 504 -> "car or Hyundai timed out, HTTP $code"
    code >= 500 -> "Hyundai server error, HTTP $code"
    else -> "Hyundai refused, HTTP $code"
}

/** Fixed activity-log wording for each command, so no server text is ever shown or stored. */
internal data class CommandWords(val sent: String, val done: String, val notShown: String, val what: String,
                                 val shows: (VehicleStatusData) -> Boolean?) {
    companion object {
        private fun climate(on: Boolean): (VehicleStatusData) -> Boolean? = { d -> if (d.climateReported) d.airCtrlOn == on else null }
        private fun locked(on: Boolean): (VehicleStatusData) -> Boolean? = { d -> if (d.lockReported) d.doorsLocked == on else null }
        private fun charging(on: Boolean): (VehicleStatusData) -> Boolean? = { d ->
            if (d.chargeReported) d.evStatus?.batteryCharge?.let { it == on } else null }
        fun of(action: String) = when(action) {
            "start" -> CommandWords("Climate start sent to the car", "Climate is on", "The car still reports climate off", "its climate", climate(true))
            "stop" -> CommandWords("Climate stop sent to the car", "Climate is off", "The car still reports climate on", "its climate", climate(false))
            "lock" -> CommandWords("Lock sent to the car", "Car locked", "The car still reports unlocked", "its locks", locked(true))
            "unlock" -> CommandWords("Unlock sent to the car", "Car unlocked", "The car still reports locked", "its locks", locked(false))
            "charge" -> CommandWords("Charge start sent to the car", "Charging", "The car still reports not charging", "charging", charging(true))
            else -> CommandWords("Charge stop sent to the car", "Charging stopped", "The car still reports charging", "charging", charging(false))
        }
    }
}
