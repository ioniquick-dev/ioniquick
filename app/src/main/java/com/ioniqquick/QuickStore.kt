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
    val sentLimitsByVin: Map<String, SentLimits> = emptyMap()) {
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
    /** Best local belief, without asking the car: our own accepted start, or a recent "on" report. */
    /**
     * The car reported itself switched on (Ready) in a reading from the last 30 minutes.
     * Hyundai refuses remote climate then, and its climate is controlled from inside the car.
     * Not while the car is plugged in (it can't be driven) or running climate this app started,
     * as the car may report itself "on" during remote climate; that must never block Stop.
     */
    fun carInUse(now: Long): Boolean = snapshot?.engineStatus == true && now - receivedAt < 30 * 60_000L &&
        (snapshot.evStatus?.batteryPlugin ?: 0) == 0 && climateFinish(now) == null
    fun climateRunning(now: Long): Boolean = climateFinish(now) != null ||
        (snapshot?.climateReported == true && snapshot.airCtrlOn && now - receivedAt < 30 * 60_000L)
}

const val CHECK_RETRIES = 3
private const val RETRY_GAP_MS = 5_000L

class QuickGraph(private val context: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val preferences = PreferencesManager(context)
    val repository = VehicleRepository(preferences, SecureCredentialsManager(context), DemoVehicleStore())
    private val gson = Gson()
    private val key = stringPreferencesKey("ioniq_quick_state_v1")
    private val stateLock = Mutex()
    val operations = Mutex()
    private val _state = MutableStateFlow(QuickState())
    val state = _state.asStateFlow()
    val busy = MutableStateFlow(false)
    val loaded = MutableStateFlow(false)
    val message = MutableStateFlow("Ready")
    val ready = scope.async {
        try {
            val raw = context.dataStore.data.first()[key]
            _state.value = raw?.let { gson.fromJson(it,QuickState::class.java) } ?: QuickState()
            _state.value = _state.value.copy(loggedIn=preferences.isLoggedIn.first())
            message.value = _state.value.events.firstOrNull()?.text ?: "Ready"
            Departures.reschedule(context,_state.value)
        } catch (_: Exception) { message.value="Saved data could not be opened. Sign in again." }
        finally { loaded.value=true }
    }
    suspend fun update(change: (QuickState)->QuickState) = stateLock.withLock {
        val next = change(_state.value)
        context.dataStore.edit { it[key] = gson.toJson(next) }
        _state.value = next
    }
    suspend fun event(text: String) {
        // Callers pass fixed operational messages only, never raw backend responses.
        message.value=text
        update { it.copy(events=(listOf(Event(System.currentTimeMillis(),text))+it.events).take(150)) }
    }
    fun launch(block: suspend QuickGraph.()->Unit) {
        scope.launch {
            ready.await()
            if (!operations.tryLock()) return@launch
            busy.value=true
            try { withTimeout(150_000) { block() } }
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
        when(val fleet=repository.getVehicles()) {
            is Result.Success -> {
                val selected=fleet.data.firstOrNull()?.vin.orEmpty()
                update { it.copy(vehicles=fleet.data,selected=selected,loggedIn=true,demo=demo,snapshot=null,receivedAt=0) }
                event(if(demo) "Demo mode — no vehicle commands" else "Signed in")
                state.value.vehicle?.let { refresh(it,false) }
            }
            else -> event("Signed in, but vehicle list unavailable. Try signing in again.")
        }
    }
    suspend fun refresh(v: Vehicle, live: Boolean): VehicleStatusData? {
        return when(val result=repository.getVehicleStatus(v.vin,forceRefresh=live,registrationId=v.regId,generation=v.generation,brandIndicator=v.brandIndicator)) {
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
                lastFailure=""
                data
            }
            is Result.Error -> { noteFailure(result); null }
        }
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
        if (!stillSignedIn) {
            update { it.copy(loggedIn=false) }
            Departures.reschedule(context,state.value)
            event("Hyundai ended the sign-in. Sign in again to resume departures.")
            Departures.notify(context,"Sign in again: Hyundai ended the session")
        }
    }
    suspend fun start(v: Vehicle, climate: Climate): Result<Unit> =
        repository.startClimate(
            vin=v.vin,tempF=Policy.fahrenheit(climate.temperature),defrost=climate.defrost,heatedSteering=climate.wheel,rearHeating=climate.rear,
            durationMinutes=Policy.CLIMATE_MINUTES,isEv=true,registrationId=v.regId,generation=v.generation,brandIndicator=v.brandIndicator)
            .also { repository.takeLastEuropeCommand() } // Hyundai's command records don't track completion here.

    /** Climate runs for 10 minutes from when the car is believed to have started it. */
    suspend fun climateStarted(v: Vehicle) =
        update { it.copy(climateFinishByVin=it.climateFinishByVin+(v.vin to System.currentTimeMillis()+Policy.CLIMATE_MINUTES*60_000L)) }
    suspend fun climateStopped(v: Vehicle) = update { it.copy(climateFinishByVin=it.climateFinishByVin-v.vin) }

    /** True while the app is reading the car to confirm a command it just sent. */
    val checking = MutableStateFlow(false)
    /** 0 during the first check, then 1..[CHECK_RETRIES] while retrying. */
    val checkRetry = MutableStateFlow(0)

    /**
     * Hyundai's saved status lags behind the car, so after a command read the car itself.
     * First reading after the user's chosen delay (default 8 s). If it fails (the car refuses
     * readings while busy) or doesn't show the change yet, retry every 5 s, up to 3 times.
     * Returns the last successful reading (null if none) and whether it shows the change.
     */
    suspend fun checkWithCar(v: Vehicle, shows: (VehicleStatusData) -> Boolean?): Pair<VehicleStatusData?, Boolean?> {
        checking.value=true
        checkRetry.value=0
        ClimateTile.update(context)
        try {
            var last: VehicleStatusData?=null
            var verdict: Boolean?=null
            for(attempt in 0..CHECK_RETRIES) {
                checkRetry.value=attempt
                if(attempt>0) ClimateTile.update(context)
                delay(if(attempt==0) state.value.checkDelaySeconds.coerceIn(3, 30)*1000L else RETRY_GAP_MS)
                val data=refresh(v,true)
                if(!state.value.loggedIn) return last to verdict
                if(data!=null) { last=data; verdict=shows(data); if(verdict==true) return last to verdict }
            }
            return last to verdict
        } finally { checking.value=false; checkRetry.value=0; ClimateTile.update(context) }
    }

    suspend fun command(action: String) {
        val s=state.value; val v=s.vehicle ?: return
        val result=when(action) {
            "start" -> start(v,s.climate)
            "stop" -> repository.stopClimate(v.vin,true,v.regId,v.generation,v.brandIndicator)
            "lock" -> repository.lockDoors(v.vin,v.regId,v.generation,v.brandIndicator)
            "unlock" -> repository.unlockDoors(v.vin,v.regId,v.generation,v.brandIndicator)
            "charge" -> repository.startCharging(v.vin,v.regId,v.generation,v.brandIndicator,v.vehicleIdentifier)
            "stopcharge" -> repository.stopCharging(v.vin,v.regId,v.generation,v.brandIndicator,v.vehicleIdentifier)
            else -> return
        }
        repository.takeLastEuropeCommand()
        if(result !is Result.Success) {
            if (result is Result.Error) noteFailure(result)
            if (state.value.loggedIn) event("Didn't go through ($lastFailure). Check the car's status before trying again.")
            ClimateTile.update(context)
            return
        }
        val words=CommandWords.of(action)
        event("${words.sent} · checking with the car…")
        val (data, shown)=checkWithCar(v) { words.shows(it) }
        if(!state.value.loggedIn) return
        when {
            shown==true -> {
                if(action=="start") climateStarted(v)
                if(action=="stop") climateStopped(v)
                event(words.done)
            }
            data==null -> {
                // Couldn't read the car: keep the best belief that the command worked.
                if(action=="start") climateStarted(v)
                if(action=="stop") climateStopped(v)
                event("${words.sent}, but the car couldn't be checked after $CHECK_RETRIES retries ($lastFailure). Refresh later to confirm.")
            }
            shown==false -> {
                if(action=="start") climateStopped(v)
                event("${words.notShown} after $CHECK_RETRIES retries")
            }
            else -> {
                if(action=="start") climateStarted(v)
                if(action=="stop") climateStopped(v)
                event("${words.sent}; the car didn't report ${words.what}. Refresh later to confirm.")
            }
        }
        ClimateTile.update(context)
    }
    suspend fun targets(ac: Int,dc: Int) {
        val v=state.value.vehicle ?: return
        val result=repository.setChargeTarget(v.vin,ac,dc,v.regId,v.generation,v.brandIndicator)
        repository.takeLastEuropeCommand()
        if(result !is Result.Success) {
            if(result is Result.Error) noteFailure(result)
            if(state.value.loggedIn) event("Charge limit request failed ($lastFailure)")
            return
        }
        // Remember what Hyundai accepted, in case later saved statuses omit or lag the limits.
        update { it.copy(chargeLimitsByVin=it.chargeLimitsByVin+(v.vin to ChargeLimits(ac,dc)),
            sentLimitsByVin=it.sentLimitsByVin+(v.vin to SentLimits(ac,dc,System.currentTimeMillis()))) }
        event("Charge limits sent · checking with the car…")
        val (data, shown)=checkWithCar(v) { d ->
            val carAc=d.evStatus?.acChargeTarget; val carDc=d.evStatus?.dcChargeTarget
            if(carAc==null || carDc==null) null else carAc==ac && carDc==dc
        }
        if(!state.value.loggedIn) return
        val carAc=data?.evStatus?.acChargeTarget; val carDc=data?.evStatus?.dcChargeTarget
        event(when {
            shown==true -> "Charge limits confirmed by the car: home $ac%, rapid $dc%"
            data==null -> "Couldn't check the new limits with the car after $CHECK_RETRIES retries ($lastFailure). Refresh later to confirm."
            carAc==null || carDc==null -> "The car didn't report its limits. Refresh later to confirm."
            else -> "The car still reports home $carAc%, rapid $carDc% after $CHECK_RETRIES retries"
        })
    }
    suspend fun saveDeparture(d: Departure) {
        update { s -> s.copy(departures=s.departures.filterNot { it.id==d.id }+d) }
        Departures.reschedule(context,state.value)
        event("Departure saved")
    }
    suspend fun removeDeparture(id: String) {
        update { it.copy(departures=it.departures.filterNot { d->d.id==id }) }
        Departures.reschedule(context,state.value)
    }
    suspend fun logout() {
        update { it.copy(departures=emptyList(),vehicles=emptyList(),selected="",snapshot=null,loggedIn=false,demo=false,evidence=emptyMap(),climateFinishByVin=emptyMap()) }
        Departures.reschedule(context,state.value)
        repository.logout()
        event("Signed out; departures removed")
    }
}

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
