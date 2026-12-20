package com.ioniqquick

import android.Manifest
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

private val ink = Color(0xFF101821)
private val panel = Color(0xFF1A2733)
private val panelHi = Color(0xFF26394A)
private val mint = Color(0xFF64E4D5)
private val muted = Color(0xFFA9BAC8)
private val amber = Color(0xFFFFC46B)
private val colors = darkColorScheme(primary = mint, onPrimary = ink, background = ink, surface = panel,
    onSurface = Color(0xFFE9F1F7), secondary = mint, secondaryContainer = Color(0xFF28424B),
    onSecondaryContainer = mint, surfaceVariant = panelHi)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme(colorScheme = colors) { Surface(Modifier.fillMaxSize(), color = ink) { QuickScreen(graph) } } }
    }
}

private enum class Tab(val title: String) { Climate("Climate"), Departures("Departures"), Charging("Charging"), Settings("Settings") }

@Composable private fun QuickScreen(g: QuickGraph) {
    val s by g.state.collectAsState()
    val loaded by g.loaded.collectAsState()
    val busy by g.busy.collectAsState()
    val message by g.message.collectAsState()
    var tab by rememberSaveable { mutableStateOf(Tab.Climate) }
    var editor by remember { mutableStateOf<Departure?>(null) }
    var confirm by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val activity = context as ComponentActivity
    var resumeTick by remember { mutableIntStateOf(0) }
    DisposableEffect(activity) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) {
            resumeTick++
            g.scope.launch { g.ready.await(); Departures.reschedule(context, g.state.value) }
        } }
        activity.lifecycle.addObserver(observer)
        onDispose { activity.lifecycle.removeObserver(observer) }
    }
    // A local clock so "on until 08:12" expires without asking the car.
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(15_000); now = System.currentTimeMillis() } }
    LaunchedEffect(s, resumeTick) { now = System.currentTimeMillis() }
    val scroll = rememberScrollState()
    LaunchedEffect(tab) { scroll.scrollTo(0) }

    if (!loaded) { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }; return }
    if (!s.loggedIn) { Login(g, busy, message); return }

    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        Header(g, s, busy, now)
        Box(Modifier.fillMaxWidth().height(3.dp)) { if (busy) LinearProgressIndicator(Modifier.fillMaxSize()) }
        Column(Modifier.weight(1f).verticalScroll(scroll).padding(horizontal = 14.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (s.vehicles.size > 1) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                s.vehicles.forEach { v -> FilterChip(selected = s.selected == v.vin, onClick = {
                    g.scope.launch { g.update { it.copy(selected = v.vin, snapshot = null, receivedAt = 0) } }
                }, label = { Text(v.displayName) }) }
            }
            when (tab) {
                Tab.Climate -> ClimateTab(g, s, busy, now, message, onDepartures = { tab = Tab.Departures }, onConfirm = { confirm = it })
                Tab.Departures -> DeparturesTab(g, s, now, resumeTick, onEdit = { editor = it })
                Tab.Charging -> ChargingTab(g, s, busy, now)
                Tab.Settings -> SettingsTab(g, s, busy, resumeTick, onConfirm = { confirm = it })
            }
        }
        BottomBar(tab) { tab = it }
    }

    editor?.let { d ->
        val isNew = s.departures.none { it.id == d.id }
        DepartureEditor(d, isNew, s, onDismiss = { editor = null },
            onSave = { value -> g.scope.launch { g.saveDeparture(value) }; editor = null },
            onDelete = { g.scope.launch { g.removeDeparture(d.id) }; editor = null })
    }
    confirm?.let { action ->
        AlertDialog(onDismissRequest = { confirm = null },
            title = { Text(when (action) { "drive" -> "Mark as recently driven?"; "logout" -> "Sign out?"; else -> "Unlock the car?" }) },
            text = { Text(when (action) {
                "drive" -> "Repeating departures only warm the car while it's being driven. Confirm to count a drive now; after that the app checks the mileage itself."
                "logout" -> "This removes the saved sign-in from this phone. Departures are kept but won't run until you sign in again."
                else -> "The car will be unlocked."
            }) },
            confirmButton = { TextButton(onClick = {
                if (action == "drive") g.scope.launch {
                    g.update { st -> st.copy(evidence = st.evidence + (st.selected to
                        (st.evidence[st.selected] ?: DriveEvidence()).copy(lastDriveAfter = System.currentTimeMillis()))) }
                    g.event("Marked as recently driven")
                } else g.launch { if (action == "logout") logout() else command("unlock") }
                confirm = null
            }) { Text("Confirm") } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } })
    }
}

@Composable private fun Header(g: QuickGraph, s: QuickState, busy: Boolean, now: Long) {
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 10.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(s.vehicle?.displayName?.ifBlank { "Your Ioniq" } ?: "Your vehicle", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                if (s.demo) {
                    Spacer(Modifier.width(8.dp))
                    Text("DEMO", color = ink, fontSize = 11.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.background(mint, RoundedCornerShape(4.dp)).padding(horizontal = 6.dp, vertical = 1.dp))
                }
            }
            Text(statusLine(s), color = Color(0xFFE9F1F7), fontSize = 15.sp)
            Text(if (s.receivedAt > 0) "Status ${ago(s.receivedAt, now)}" else "No status yet", color = muted, fontSize = 12.sp)
        }
        TextButton(onClick = { g.launch {
            val v = state.value.vehicle ?: return@launch
            progress.value = Progress.Reading(0, sent = false)
            val ok = try { refresh(v, true) != null } finally { progress.value = null }
            if (ok) event("Status updated from the car")
            else if (state.value.loggedIn) event("Couldn't reach the car ($lastFailure).${offlineHint(v)}")
        } }, enabled = !busy && s.vehicle != null) { Text("Refresh") }
    }
}

@Composable private fun BottomBar(tab: Tab, onSelect: (Tab) -> Unit) {
    Row(Modifier.fillMaxWidth().background(panel).padding(vertical = 4.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
        Tab.entries.forEach { t ->
            val on = t == tab
            Column(Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).clickable { onSelect(t) }.padding(vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.size(width = 24.dp, height = 3.dp).background(if (on) mint else Color.Transparent, RoundedCornerShape(2.dp)))
                Spacer(Modifier.height(6.dp))
                Text(t.title, fontSize = 13.sp, color = if (on) mint else muted, fontWeight = if (on) FontWeight.Bold else FontWeight.Normal)
            }
        }
    }
}

// ---------------------------------------------------------------- Climate

@Composable private fun ClimateTab(g: QuickGraph, s: QuickState, busy: Boolean, now: Long, message: String,
                                   onDepartures: () -> Unit, onConfirm: (String) -> Unit) {
    val inUse = s.carInUse(now)
    val running = !inUse && s.climateRunning(now)
    val finish = s.climateFinish(now)
    val progress by g.progress.collectAsState()
    Card(colors = CardDefaults.cardColors(containerColor = panel), shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(when {
                inUse -> "Car is in use · climate is controlled in the car"
                running && finish != null -> "Climate on · until ${hm(finish)}"
                running -> "Climate on"
                else -> "Climate off · runs ${Policy.CLIMATE_MINUTES} minutes"
            }, fontSize = 16.sp, color = if (running) mint else muted, fontWeight = FontWeight.Medium)
            // What the car reports, which can differ from the settings below (they're for the next start).
            if (running) s.carClimate(now)?.let { Text("Car reports: $it", fontSize = 13.sp, color = muted) }
            Button(onClick = { g.launch { command(if (running) "stop" else "start") } },
                enabled = !busy && progress == null && !inUse && s.vehicle != null,
                shape = RoundedCornerShape(20.dp),
                colors = if (running) ButtonDefaults.buttonColors(containerColor = panelHi, contentColor = mint) else ButtonDefaults.buttonColors(),
                modifier = Modifier.fillMaxWidth().height(76.dp)) {
                Text(when { progress != null -> progress!!.short; busy -> "Working…"; inUse -> "Car in use"; running -> "Stop climate"; else -> "Start climate" }, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            }
            // No separate Stop link: one button, one state. The main button turns to
            // "Stop climate" whenever the app believes climate is on.
            StatusLine(g, message)
            HorizontalDivider(color = panelHi)
            ClimateControls(s.climate) { c -> g.scope.launch { g.update { it.copy(climate = c) } } }
        }
    }
    NextDeparture(s, now, onDepartures, onConfirmDrive = { onConfirm("drive") })
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedButton(onClick = { g.launch { command("lock") } }, enabled = !busy && s.vehicle != null, modifier = Modifier.weight(1f)) { Text("Lock") }
        OutlinedButton(onClick = { onConfirm("unlock") }, enabled = !busy && s.vehicle != null, modifier = Modifier.weight(1f)) { Text("Unlock") }
    }
}

@Composable private fun ClimateControls(c: Climate, onChange: (Climate) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
            Stepper("−", c.temperature > 14.0) { onChange(c.copy(temperature = (c.temperature - 0.5).coerceAtLeast(14.0))) }
            Text("${fmtTemp(c.temperature)}°C", fontSize = 28.sp, fontWeight = FontWeight.Bold, color = mint, maxLines = 1, softWrap = false,
                textAlign = TextAlign.Center, modifier = Modifier.weight(1f))
            Stepper("+", c.temperature < 29.5) { onChange(c.copy(temperature = (c.temperature + 0.5).coerceAtMost(29.5))) }
        }
        ToggleBar(listOf(
            Toggleable("Defrost", c.defrost, true) { onChange(c.copy(defrost = !c.defrost)) },
            Toggleable("Wheel heat", c.wheel, true) { onChange(c.copy(wheel = !c.wheel)) },
            Toggleable("Rear & mirrors", c.rear, true) { onChange(c.copy(rear = !c.rear)) }))
    }
}

@Composable private fun Stepper(label: String, enabled: Boolean, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, enabled = enabled, shape = CircleShape, contentPadding = PaddingValues(0.dp),
        modifier = Modifier.size(44.dp)) { Text(label, fontSize = 22.sp) }
}

@Composable private fun NextDeparture(s: QuickState, now: Long, onOpen: () -> Unit, onConfirmDrive: () -> Unit) {
    underway(s, now)?.let { (d, o) ->
        Card(colors = CardDefaults.cardColors(containerColor = panel), modifier = Modifier.fillMaxWidth().clickable(onClick = onOpen)) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("Departure under way", color = muted, fontSize = 13.sp)
                Text("${dayLabel(o.readyAt, now)} ${hm(o.readyAt)} · ${d.name}", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                Text(underwayText(s, o, now), color = mint, fontSize = 14.sp)
            }
        }
        return
    }
    val next = s.departures.mapNotNull { d -> Policy.next(d, now)?.let { d to it } }.minByOrNull { it.second.readyAt }
    if (next == null || s.paused) {
        TextButton(onClick = onOpen) { Text(if (s.paused && s.departures.isNotEmpty()) "Departures are paused" else "Plan a departure") }
        return
    }
    val (d, o) = next
    val outlook = outlook(s, d, o)
    Card(colors = CardDefaults.cardColors(containerColor = panel), modifier = Modifier.fillMaxWidth().clickable(onClick = onOpen)) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("Next departure", color = muted, fontSize = 13.sp)
            Text("${dayLabel(o.readyAt, now)} ${hm(o.readyAt)} · ${d.name}", fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Text(outlook.text, color = if (outlook.warn) amber else mint, fontSize = 14.sp)
            if (outlook.offerDrive) OutlinedButton(onClick = onConfirmDrive, modifier = Modifier.padding(top = 8.dp)) { Text("Mark as recently driven") }
        }
    }
}

private data class Outlook(val text: String, val warn: Boolean, val offerDrive: Boolean = false)

/** What would happen at the check, judged from the last known status. Never contacts the car. */
private fun outlook(s: QuickState, d: Departure, o: Occurrence): Outlook {
    val snap = s.snapshot
    val battery = if (snap?.tractionReported == true) snap.evStatus?.batteryStatus else null
    if (battery != null && battery < s.minimumBattery) return Outlook("Would skip: battery $battery%, minimum ${s.minimumBattery}%", true)
    val aux = if (snap?.auxReported == true) snap.battery?.batteryLevel else null
    if (s.checkAux && aux != null && aux < s.minimumAux) return Outlook("Would skip: 12V at $aux%, minimum ${s.minimumAux}%", true)
    if (d.days.isNotEmpty()) {
        val e = s.evidence[d.vehicleVin.ifBlank { s.selected }] ?: DriveEvidence()
        val window = s.recentHours * Policy.HOUR + Policy.DRIVE_GRACE
        val since = Policy.previous(d, o)?.checkAt ?: 0L
        val provenNow = Policy.drivenRecently(e, s.recentHours, since, o.checkAt)
        if (!provenNow) {
            // The check itself reads the odometer: driving after the last reading will count,
            // if that reading is recent enough or since this departure's previous time.
            return if (e.observedAt > 0 && (o.checkAt - e.observedAt <= window || (since > 0 && e.observedAt >= since - Policy.DRIVE_GRACE)))
                Outlook("Starts if the car is driven before then", false)
            else Outlook(if (e.lastDriveAfter > 0) "Would skip: car not driven since the last departure"
                else "Would skip: the app hasn't seen the car driven yet", true, offerDrive = true)
        }
    }
    return Outlook("Ready · climate starts at ${hm(o.startAt)}", false)
}

// ---------------------------------------------------------------- Departures

@Composable private fun DeparturesTab(g: QuickGraph, s: QuickState, now: Long, resumeTick: Int, onEdit: (Departure) -> Unit) {
    val context = LocalContext.current
    val alarmAllowed = remember(resumeTick) { Departures.allowed(context) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("Departures", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
        Button(onClick = {
            val minute = Policy.defaultMinute()
            onEdit(Departure(climate = s.climate, vehicleVin = s.selected,
                minute = minute, date = Policy.autoDate(minute).toString()))
        }) { Text("Add") }
    }
    if (!alarmAllowed) Banner("Alarms are off, so departures can't run.", "Allow") {
        if (Build.VERSION.SDK_INT >= 31) context.startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${context.packageName}")))
    }
    // Whether all notifications or just the Departures category is off, results would be hidden silently.
    val resultsHidden = remember(resumeTick) { s.departures.isNotEmpty() && !Departures.resultsVisible(context) }
    if (resultsHidden) Banner("Departure notifications are off, so you won't hear when scheduled climate starts.", "Turn on") {
        val allOff = !androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled()
        context.startActivity(if (allOff) Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName) else Departures.resultsSettings(context))
    }
    if (s.departures.isEmpty()) {
        Text("Pick a ready-by time and the car will be warm when you leave. Before each start the app checks the battery " +
            "and, for repeating departures, that the car has been driven recently.", color = muted)
        return
    }
    Toggle("Pause all departures", s.paused) { value -> g.scope.launch {
        g.update { it.copy(paused = value) }; Departures.reschedule(context, g.state.value)
    } }
    s.departures.map { it to Policy.next(it, now) }
        .sortedWith(compareBy({ s.paused || Policy.underway(it.first, now) == null }, { it.second == null },{ it.second?.readyAt ?: 0L }, { it.first.minute }))
        .forEach { (d, next) -> key(d.id) {
            val active = d.enabled && next != null && !s.paused
            Card(colors = CardDefaults.cardColors(containerColor = panel), modifier = Modifier.fillMaxWidth().clickable { onEdit(d) }) {
                Column(Modifier.padding(start = 16.dp, end = 12.dp, top = 10.dp, bottom = 4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(clock(d.minute), fontSize = 30.sp, fontWeight = FontWeight.Bold, color = if (active) Color(0xFFE9F1F7) else muted)
                            Text("${d.name} · ${schedule(d)}", fontSize = 15.sp)
                        }
                        Switch(checked = d.enabled, onCheckedChange = { value -> g.scope.launch { g.saveDeparture(d.copy(enabled = value)) } })
                    }
                    val skipping = d.skipReadyAt > now
                    val current = if (s.paused) null else Policy.underway(d, now)
                    Text(when {
                        current != null -> "Now · " + underwayText(s, current, now)
                        !d.enabled -> "Off"
                        next == null -> "No upcoming time"
                        skipping -> "Skipping ${dayLabel(d.skipReadyAt, now)} · then ${dayLabel(next.readyAt, now)}"
                        else -> "Next ${dayLabel(next.readyAt, now)} · ${fmtTemp(d.climate.temperature)}°C"
                    }, color = muted, fontSize = 13.sp)
                    Row {
                        if (skipping) TextButton(onClick = { g.scope.launch { g.saveDeparture(d.copy(skipReadyAt = 0)) } }) { Text("Undo skip") }
                        else if (d.days.isNotEmpty() && next != null && d.enabled)
                            TextButton(onClick = { g.scope.launch { g.saveDeparture(d.copy(skipReadyAt = next.readyAt)) } }) { Text("Skip next") }
                        else Spacer(Modifier.height(8.dp))
                    }
                }
            }
        } }
    Text("Departures run on this phone, not the car. Keep it online and don't force-stop the app.", color = muted, fontSize = 12.sp)
}

@Composable private fun DepartureEditor(original: Departure, isNew: Boolean, s: QuickState,
                                        onDismiss: () -> Unit, onSave: (Departure) -> Unit, onDelete: () -> Unit) {
    var d by remember(original.id) { mutableStateOf(original) }
    var repeat by remember(original.id) { mutableStateOf(original.days.isNotEmpty()) }
    // A new departure's day follows its time until the user picks a day themselves.
    var dateChosen by remember(original.id) { mutableStateOf(!isNew) }
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val candidate = d.copy(days = if (repeat) d.days else emptySet(), name = d.name.ifBlank { "Departure" })
    val valid = (!repeat || d.days.isNotEmpty()) && Policy.next(candidate.copy(enabled = true), System.currentTimeMillis()) != null
    val date = runCatching { LocalDate.parse(d.date) }.getOrElse { LocalDate.now() }
    fun hideKeyboard() { focus.clearFocus(); keyboard?.hide() }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = ink) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                // Actions live at the top so the keyboard can never cover them.
                Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onDismiss) { Text("Cancel") }
                    Text(if (isNew) "New departure" else "Edit departure", Modifier.weight(1f), textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = { onSave(candidate.copy(enabled = true)) }, enabled = valid) { Text("Save", fontWeight = FontWeight.Bold) }
                }
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Ready by", color = muted)
                        Text(clock(d.minute), fontSize = 60.sp, fontWeight = FontWeight.Bold, color = mint,
                            modifier = Modifier.clip(RoundedCornerShape(12.dp)).clickable {
                                hideKeyboard()
                                TimePickerDialog(context, { _, h, m -> d = d.copy(minute = h * 60 + m).let { if (dateChosen) it else it.copy(date = Policy.autoDate(it.minute).toString()) } }, d.minute / 60, d.minute % 60, true).show()
                            }.padding(horizontal = 12.dp))
                        Text("Climate starts at ${clock(((d.minute - Policy.CLIMATE_MINUTES) + 1440) % 1440)}", color = muted, fontSize = 13.sp)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = !repeat, onClick = { repeat = false }, label = { Text("Once") }, modifier = Modifier.weight(1f))
                        FilterChip(selected = repeat, onClick = { repeat = true; if (d.days.isEmpty()) d = d.copy(days = setOf(1, 2, 3, 4, 5)) },
                            label = { Text("Repeat") }, modifier = Modifier.weight(1f))
                    }
                    if (repeat) {
                        DayPicker(d.days) { d = d.copy(days = it) }
                        Row {
                            TextButton(onClick = { d = d.copy(days = setOf(1, 2, 3, 4, 5)) }) { Text("Weekdays") }
                            TextButton(onClick = { d = d.copy(days = (1..7).toSet()) }) { Text("Every day") }
                        }
                    } else OutlinedButton(onClick = {
                        hideKeyboard()
                        val initial = maxOf(date, LocalDate.now())
                        DatePickerDialog(context, { _, y, m, day -> dateChosen = true; d = d.copy(date = LocalDate.of(y, m + 1, day).toString()) },
                            initial.year, initial.monthValue - 1, initial.dayOfMonth).apply {
                            datePicker.minDate = LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
                        }.show()
                    }, modifier = Modifier.fillMaxWidth()) { Text(date.format(DateTimeFormatter.ofPattern("EEEE d MMMM"))) }
                    ClimateControls(d.climate) { d = d.copy(climate = it) }
                    OutlinedTextField(if (d.name == "Departure" && isNew) "" else d.name, { d = d.copy(name = it.take(40)) },
                        label = { Text("Label (optional)") }, placeholder = { Text("Work, school run…") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { hideKeyboard() }),
                        modifier = Modifier.fillMaxWidth())
                    if (!valid) Text(if (repeat && d.days.isEmpty()) "Pick at least one day." else
                        "Pick a time at least ${Policy.CLIMATE_MINUTES + 2} minutes from now.", color = MaterialTheme.colorScheme.error)
                    if (repeat && (s.evidence[d.vehicleVin.ifBlank { s.selected }]?.observedAt ?: 0L) == 0L)
                        Text("The first run checks the odometer to start tracking drives, so it will skip unless you confirm a recent drive on the Climate screen.",
                            color = muted, fontSize = 12.sp)
                    if (!isNew) TextButton(onClick = onDelete) { Text("Delete departure", color = MaterialTheme.colorScheme.error) }
                }
            }
        }
    }
}

@Composable private fun DayPicker(days: Set<Int>, onChange: (Set<Int>) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        (1..7).forEach { day ->
            val on = day in days
            Box(Modifier.size(40.dp).clip(CircleShape).background(if (on) mint else panelHi)
                .clickable { onChange(if (on) days - day else days + day) }, contentAlignment = Alignment.Center) {
                Text(DayOfWeek.of(day).getDisplayName(java.time.format.TextStyle.NARROW, Locale.getDefault()),
                    color = if (on) ink else Color(0xFFE9F1F7), fontWeight = FontWeight.Bold)
            }
        }
    }
}

// ---------------------------------------------------------------- Charging

@Composable private fun ChargingTab(g: QuickGraph, s: QuickState, busy: Boolean, now: Long) {
    val snap = s.snapshot
    val ev = snap?.evStatus
    Card(colors = CardDefaults.cardColors(containerColor = panel), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val battery = if (snap?.tractionReported == true) ev?.batteryStatus else null
            Row(verticalAlignment = Alignment.Bottom) {
                Text(battery?.let { "$it%" } ?: "—", fontSize = 44.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.width(10.dp))
                ev?.rangeMiles?.takeIf { it > 0 }?.let { Text("${it.roundToInt()} mi", fontSize = 20.sp, color = muted, modifier = Modifier.padding(bottom = 8.dp)) }
            }
            val charging = snap?.chargeReported == true && ev?.batteryCharge == true
            val carried = ev != null && s.evReceivedAt in 1 until s.receivedAt
            Text(when { ev == null -> "Charging state unknown. Refresh to read it."; charging -> "Charging"; else -> ev.plugStatusLabel } +
                if (carried) " · as of ${hm(s.evReceivedAt)}" else "")
            // EU remainTime2.atc is in minutes (unit 1). Anything else stays unknown.
            val atc = ev?.remainTime2?.currentCharge
            val old = ev?.remainChargeTime?.firstOrNull()?.time
            val mins = if (atc?.unit == 1 && atc.value > 0) atc.value else if (old?.unit == 1 && old.value > 0) old.value else null
            if (charging && mins != null && s.receivedAt > 0) {
                val target = s.chargeLimits()?.let { if (ev?.batteryPlugin == 1) it.dc else it.ac }
                Text("${target?.let { "$it% " } ?: ""}by about ${hm(s.receivedAt + mins * 60_000L)} (${duration(mins)} from the last status)", color = mint)
            } else if (charging) Text("No finish time reported", color = muted)
            ev?.chargingPowerKw?.takeIf { it > 0 }?.let { Text("$it kW", color = muted) }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 6.dp)) {
                Button(onClick = { g.launch { command("charge") } }, enabled = !busy && s.vehicle != null, modifier = Modifier.weight(1f)) { Text("Start", maxLines = 1) }
                OutlinedButton(onClick = { g.launch { command("stopcharge") } }, enabled = !busy && s.vehicle != null, modifier = Modifier.weight(1f)) { Text("Stop") }
            }
            StatusLine(g, g.message.collectAsState().value)
        }
    }
    val known = s.chargeLimits()
    val unconfirmed = s.limitsUnconfirmed()
    val progress by g.progress.collectAsState()
    var ac by remember(known) { mutableIntStateOf(known?.ac ?: 80) }
    var dc by remember(known) { mutableIntStateOf(known?.dc ?: 80) }
    Card(colors = CardDefaults.cardColors(containerColor = panel), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Charge limits", style = MaterialTheme.typography.titleMedium)
            if (known == null) Text("The car's current limits are unknown. Refresh to read them.", color = amber, fontSize = 13.sp)
            LimitRow("Home (AC)", ac, known?.ac, unconfirmed) { ac = it }
            LimitRow("Rapid (DC)", dc, known?.dc, unconfirmed) { dc = it }
            val changed = known == null || ac != known.ac || dc != known.dc
            Button(onClick = { g.launch { targets(ac, dc) } }, enabled = !busy && s.vehicle != null && changed, modifier = Modifier.fillMaxWidth()) {
                Text(when { progress != null -> progress!!.short; changed -> "Send limits to car"; unconfirmed -> "Sent · not yet confirmed"; else -> "Limits match the car" })
            }
        }
    }
}

@Composable private fun LimitRow(label: String, value: Int, reported: Int?, unconfirmed: Boolean, onChange: (Int) -> Unit) {
    Text("$label${reported?.let { if (unconfirmed) " · sent $it%, not yet confirmed" else " · car says $it%" } ?: ""}", color = muted, fontSize = 13.sp)
    Segmented(Policy.chargeLimits, value, { "$it" }, onChange)
}

private class Toggleable(val label: String, val on: Boolean, val enabled: Boolean, val onClick: () -> Unit)

/** Independent on/off segments in one bar, sized and styled like [Segmented]. */
@Composable private fun ToggleBar(items: List<Toggleable>) {
    val shape = RoundedCornerShape(12.dp)
    Row(Modifier.fillMaxWidth().height(44.dp).clip(shape).border(1.dp, muted.copy(alpha = 0.5f), shape)) {
        items.forEachIndexed { i, t ->
            if (i > 0) Box(Modifier.width(1.dp).fillMaxHeight().background(muted.copy(alpha = 0.3f)))
            Box(Modifier.weight(1f).fillMaxHeight().background(if (t.on) mint else Color.Transparent)
                .clickable(enabled = t.enabled, onClick = t.onClick), contentAlignment = Alignment.Center) {
                // Shrinks to fit (down to 10sp) so labels like "Rear & mirrors" never clip at large text sizes.
                androidx.compose.foundation.text.BasicText(t.label, maxLines = 1, softWrap = false,
                    autoSize = androidx.compose.foundation.text.TextAutoSize.StepBased(minFontSize = 10.sp, maxFontSize = 15.sp),
                    style = androidx.compose.ui.text.TextStyle(fontWeight = if (t.on) FontWeight.Bold else FontWeight.Normal,
                        color = when { t.on -> ink; t.enabled -> Color(0xFFE9F1F7); else -> muted.copy(alpha = 0.5f) }),
                    modifier = Modifier.padding(horizontal = 4.dp))
            }
        }
    }
}

/** One bar of equal segments. Unlike chips it has no inner padding, so "100" never wraps at large text sizes. */
@Composable private fun <T> Segmented(options: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Row(Modifier.fillMaxWidth().height(44.dp).clip(shape).border(1.dp, muted.copy(alpha = 0.5f), shape)) {
        options.forEachIndexed { i, o ->
            val on = o == selected
            if (i > 0) Box(Modifier.width(1.dp).fillMaxHeight().background(muted.copy(alpha = 0.3f)))
            Box(Modifier.weight(1f).fillMaxHeight().background(if (on) mint else Color.Transparent).clickable { onSelect(o) },
                contentAlignment = Alignment.Center) {
                Text(label(o), color = if (on) ink else Color(0xFFE9F1F7), maxLines = 1, softWrap = false,
                    fontWeight = if (on) FontWeight.Bold else FontWeight.Normal, fontSize = 15.sp)
            }
        }
    }
}

// ---------------------------------------------------------------- Settings

@Composable private fun SettingsTab(g: QuickGraph, s: QuickState, busy: Boolean, resumeTick: Int, onConfirm: (String) -> Unit) {
    val context = LocalContext.current
    val activity = context as ComponentActivity
    Section("After a command") {
        Text("Check with the car after", color = muted, fontSize = 13.sp)
        ChipRow(listOf(5, 8, 12, 20), s.checkDelaySeconds, { "$it s" }) { v -> g.scope.launch { g.update { it.copy(checkDelaySeconds = v) } } }
        Text("After a command, the app reads the car itself to confirm it worked, because Hyundai's saved " +
            "status lags behind. This sets the wait before that first reading. If the car is still busy it " +
            "refuses, so the app retries every 5 seconds, up to $CHECK_RETRIES times, then reports what it found. " +
            "Shorter confirms sooner when your car responds quickly; longer means fewer retries. " +
            "Charge limit changes always wait at least $LIMITS_MIN_DELAY_SECONDS seconds, as the car takes longer to apply them.", color = muted, fontSize = 12.sp)
    }
    Section("Departure checks") {
        Text("Minimum battery", color = muted, fontSize = 13.sp)
        ChipRow(listOf(10, 20, 30, 40, 50), s.minimumBattery, { "$it%" }) { v -> g.scope.launch { g.update { it.copy(minimumBattery = v) } } }
        Text("Repeating departures need a drive within", color = muted, fontSize = 13.sp)
        ChipRow(listOf(24, 36), s.recentHours, { "$it hours" }) { v -> g.scope.launch { g.update { it.copy(recentHours = v) } } }
        val evidence = s.evidence[s.selected]
        Text(evidence?.lastDriveAfter?.takeIf { it > 0 }?.let { "Last drive on record: after ${whenAt(it)}" } ?: "No drive on record yet", fontSize = 13.sp)
        OutlinedButton(onClick = { onConfirm("drive") }) { Text("Mark as recently driven") }
        Toggle("Also check the 12V battery", s.checkAux) { value -> g.scope.launch { g.update { it.copy(checkAux = value) } } }
        if (s.checkAux) ChipRow(listOf(40, 50, 60, 70), s.minimumAux, { "$it%" }) { v -> g.scope.launch { g.update { it.copy(minimumAux = v) } } }
    }
    Section("Daily connection check") {
        val on = contactCheckOn(s)
        fun save(change: (QuickState) -> QuickState) {
            g.scope.launch { g.update { change(it).copy(contactRetryAt = 0) }; Departures.reschedule(context, g.state.value) }
        }
        Toggle("Check the car can be reached", on) { value ->
            save { it.copy(contactCheck = value) }
            if (value && Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 10)
        }
        if (on) OutlinedButton(onClick = {
            TimePickerDialog(context, { _, h, m -> save { it.copy(contactCheckMinute = h * 60 + m) } }, s.contactCheckMinute / 60, s.contactCheckMinute % 60, true).show()
        }) { Text("Every day at ${clock(s.contactCheckMinute)}") }
        if (on && !remember(resumeTick) { Departures.allowed(context) })
            Text("This can't run until alarms are allowed for the app in Android's settings.", color = amber, fontSize = 13.sp)
        Text("Reads the car once a day, unless it has answered in the last 12 hours, and notifies you if it can't be reached. " +
            "Each reading wakes the car briefly. Until you change it, this is on only while a departure is set.", color = muted, fontSize = 12.sp)
    }
    Section("Quick Settings tile") {
        Text("Start or stop climate without opening the app: swipe down twice, tap the pencil, and drag Climate into your tiles. " +
            "It asks you to unlock the phone first.", fontSize = 14.sp)
    }
    val notificationsOk = remember(resumeTick) { Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED }
    val resultsOk = remember(resumeTick) { Departures.resultsVisible(context) }
    if (!notificationsOk) Banner("Notifications are off, so you won't hear how departures went.", "Allow") {
        activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 10)
    } else if (!resultsOk) Banner("Departure notifications are turned off, so you won't hear when scheduled climate starts or is skipped. " +
        "The \"Departure precheck\" one can stay off.", "Turn on") {
        context.startActivity(Departures.resultsSettings(context))
    }
    var howOpen by remember { mutableStateOf(false) }
    Section("How it works") {
        TextButton(onClick = { howOpen = !howOpen }, contentPadding = PaddingValues(0.dp)) { Text(if (howOpen) "Hide details" else "Show details") }
        if (howOpen) HowItWorks.forEach { Text("• $it", fontSize = 13.sp, color = muted) }
    }
    Section("Activity") {
        s.events.take(8).forEach { Text("${whenAt(it.at)} · ${it.text}", color = muted, fontSize = 12.sp) }
        OutlinedButton(onClick = { export(context, s) }) { Text("Export diagnostics") }
    }
    Section("About") {
        Text("${stringResource(R.string.app_name)} ${BuildConfig.VERSION_NAME}", fontSize = 15.sp, fontWeight = FontWeight.Medium)
        Text("Tested in Europe on a 2022 Hyundai Ioniq 5 (UK, European Hyundai account) with a Pixel 10. " +
            "Other models, regions and phones haven't been tried.", fontSize = 14.sp)
        Text("Connects directly to Hyundai's European Bluelink service. No other server is involved.", color = muted, fontSize = 13.sp)
        Text("Disclaimer: unofficial and not affiliated with or endorsed by Hyundai. It relies on Hyundai's " +
            "undocumented European service, which may change or stop working without notice. Commands can fail " +
            "or be delayed, so check the car before relying on it. Provided as is, without warranty; use at your own risk.",
            color = muted, fontSize = 13.sp)
        Text("Based on BlueDeck · Apache 2.0", color = muted, fontSize = 13.sp)
        TextButton(onClick = {
            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/ioniquick-dev/ioniquick"))) }
        }, contentPadding = PaddingValues(0.dp)) { Text("Project, releases and test status on GitHub") }
    }
    OutlinedButton(onClick = { onConfirm("logout") }, enabled = !busy) { Text("Sign out") }
}

private val HowItWorks = listOf(
    "The app talks to Hyundai directly. Your sign-in is stored encrypted on this phone, and passwords and tokens are never logged.",
    "Opening the app never wakes the car. Status comes from Hyundai's last saved copy until you tap Refresh.",
    "Each scheduled departure makes one status request, two minutes before climate is due to start. If one gets no answer, it is tried up to twice more.",
    "\"Sent to the car\" means Hyundai accepted the request. It doesn't prove the car carried it out.",
    "Failed or uncertain commands are never retried automatically, and a missed departure is never started late.",
    "Repeating departures need evidence of a recent drive: the odometer must have gone up since an earlier reading, or you confirm a drive yourself.",
    "A drive counts as recent if it was within your 24 or 36 hours, or since that departure's previous scheduled time. So a weekday departure still runs on Monday after a weekend at home.",
    "If Hyundai answers but the car doesn't for 10 minutes or more, its Bluelink connection has probably dropped. $RECONFIGURE_HINT Export diagnostics lists the dates.",
    "The daily connection check reads the car once, skipping days it has already answered in the last 12 hours. If that fails it tries again 15 minutes later, and notifies you once per outage. A connection that drops after the check won't be noticed until the next one.",
    "The 12V percentage is the charge Hyundai reports, not the battery's health.",
    "Phone departures don't change the car's own departure schedules. Turn those off if they overlap.",
    "Departures can't run if the phone is offline or the app has been force-stopped, or if alarm permission or Hyundai's service is unavailable.",
)

// ---------------------------------------------------------------- Sign-in

@Composable private fun Login(g: QuickGraph, busy: Boolean, message: String) {
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var showPassword by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val canSignIn = !busy && email.isNotBlank() && password.isNotBlank()
    val submit = {
        if (canSignIn) {
            val submittedEmail = email
            val submittedPassword = password
            showPassword = false
            focus.clearFocus(force = true)
            keyboard?.hide()
            g.launch { signIn(submittedEmail, submittedPassword) }
        }
    }
    Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.app_name).uppercase(), color = mint, letterSpacing = 4.sp, fontWeight = FontWeight.Bold)
        Text("A warm car,\none tap away.", fontSize = 36.sp, lineHeight = 42.sp, fontWeight = FontWeight.Bold)
        Text("Sign in with your European Hyundai account", color = muted)
        OutlinedTextField(email, { email = it }, enabled = !busy, label = { Text("Email") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next), modifier = Modifier.fillMaxWidth())
        OutlinedTextField(password, { password = it }, enabled = !busy, label = { Text("Password") }, singleLine = true,
            visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { submit() }), modifier = Modifier.fillMaxWidth(),
            trailingIcon = { TextButton(onClick = { showPassword = !showPassword }, enabled = !busy) { Text(if (showPassword) "Hide" else "Show") } })
        Button(onClick = submit, enabled = canSignIn, modifier = Modifier.fillMaxWidth().height(56.dp)) { Text(if (busy) "Signing in…" else "Sign in") }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth()) else Text(message, color = mint)
        Text("Connects directly to Hyundai. Your email and password are saved encrypted on this phone, so the app can sign in again by itself if Hyundai ends the session.", color = muted, fontSize = 13.sp)
        Text("Unofficial app, not affiliated with or endorsed by Hyundai. It uses Hyundai's European service, " +
            "which may change without notice. Use at your own risk.", color = muted, fontSize = 12.sp)
        TextButton(onClick = { g.launch { signIn("", "", true) } }, enabled = !busy) { Text("Try the demo (no car)") }
    }
}

// ---------------------------------------------------------------- Shared pieces

@Composable private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = panel), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable private fun Banner(text: String, action: String, onClick: () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF3A3020)), modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = 16.dp, end = 8.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(text, color = amber, fontSize = 14.sp, modifier = Modifier.weight(1f))
            TextButton(onClick = onClick) { Text(action, color = amber, fontWeight = FontWeight.Bold) }
        }
    }
}

@Composable private fun <T> ChipRow(options: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit) =
    Segmented(options, selected, label, onSelect)

@Composable private fun Toggle(label: String, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f)); Switch(checked = value, onCheckedChange = onChange)
    }
}

private fun statusLine(s: QuickState): String {
    val snap = s.snapshot ?: return "Tap Refresh to read the car"
    val ev = snap.evStatus
    val parts = mutableListOf<String>()
    if (snap.tractionReported) ev?.batteryStatus?.let { parts += "$it%" }
    ev?.rangeMiles?.takeIf { it > 0 }?.let { parts += "${it.roundToInt()} mi" }
    if (snap.chargeReported && ev?.batteryCharge == true) parts += "Charging" else ev?.plugStatusLabel?.let { parts += it }
    if (snap.lockReported) parts += if (snap.doorsLocked) "Locked" else "Unlocked"
    return parts.joinToString(" · ").ifBlank { "Status unavailable" }
}

private fun schedule(d: Departure): String = when {
    d.days.isEmpty() -> runCatching { LocalDate.parse(d.date).format(DateTimeFormatter.ofPattern("EEE d MMM")) }.getOrDefault("Once")
    d.days.size == 7 -> "Every day"
    d.days == setOf(1, 2, 3, 4, 5) -> "Weekdays"
    d.days == setOf(6, 7) -> "Weekends"
    else -> d.days.sorted().joinToString(" ") { DayOfWeek.of(it).getDisplayName(java.time.format.TextStyle.SHORT, Locale.getDefault()) }
}

/** A departure claimed by the departure service and not yet at its ready-by time. */
private fun underway(s: QuickState, now: Long): Pair<Departure, Occurrence>? =
    if (s.paused) null else s.departures.mapNotNull { d -> Policy.underway(d, now)?.let { d to it } }.minByOrNull { it.second.readyAt }

/** What a departure under way is doing, from local state only. */
private fun underwayText(s: QuickState, o: Occurrence, now: Long): String {
    val outcome = s.events.firstOrNull { it.at >= o.checkAt && (it.text.startsWith("Skipped") ||
        it.text.startsWith("Scheduled") || it.text.startsWith("Departure")) }?.text
    return when {
        s.climateRunning(now) -> "Climate on · ready by ${hm(o.readyAt)}"
        outcome != null -> outcome
        now < o.startAt -> "Checking the car · climate starts at ${hm(o.startAt)}"
        else -> "Starting climate…"
    }
}

private fun zoned(at: Long) =Instant.ofEpochMilli(at).atZone(ZoneId.systemDefault())
private fun hm(at: Long) = zoned(at).format(DateTimeFormatter.ofPattern("HH:mm"))
private fun clock(minute: Int) = "%02d:%02d".format(minute / 60, minute % 60)
private fun whenAt(at: Long): String = zoned(at).format(DateTimeFormatter.ofPattern("EEE d MMM, HH:mm"))
private fun fmtTemp(t: Double) = if (t % 1.0 == 0.0) "${t.toInt()}" else "$t"
private fun duration(mins: Int) = if (mins < 60) "$mins min" else "${mins / 60} h ${mins % 60} min"
private fun dayLabel(at: Long, now: Long): String {
    val day = zoned(at).toLocalDate(); val today = zoned(now).toLocalDate()
    return when {
        day == today -> "Today"
        day == today.plusDays(1) -> "Tomorrow"
        day.isBefore(today.plusDays(7)) -> day.format(DateTimeFormatter.ofPattern("EEEE"))
        else -> day.format(DateTimeFormatter.ofPattern("EEE d MMM"))
    }
}
private fun ago(at: Long, now: Long): String {
    val mins = (now - at) / 60_000
    return when {
        mins < 2 -> "just now"
        mins < 60 -> "$mins min ago"
        zoned(at).toLocalDate() == zoned(now).toLocalDate() -> "from ${hm(at)}"
        else -> "from ${whenAt(at)}"
    }
}

private fun export(context: android.content.Context, s: QuickState) {
    val dir = File(context.cacheDir, "diagnostics").apply { mkdirs() }
    val file = File(dir, "ioniquick-diagnostics.txt")
    val outages = outageLines(s)
    file.writeText("${context.getString(R.string.app_name)} ${BuildConfig.VERSION_NAME} — operational history\n" +
        (if (outages.isEmpty()) "" else "Car's Bluelink offline (times first noticed by this app)\n" +
            outages.joinToString("\n", postfix = "\n\n")) +
        s.events.joinToString("\n") { "${Instant.ofEpochMilli(it.at)} ${it.text}" })
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
        .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Export diagnostics"))
}

/**
 * The line under a command button: live progress while a command or reading is in flight
 * (counting down the waits), otherwise this session's latest result with its time.
 */
@Composable private fun StatusLine(g: QuickGraph, message: String) {
    val progress by g.progress.collectAsState()
    val at by g.messageAt.collectAsState()
    var tick by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(progress) {
        tick = System.currentTimeMillis()
        while (progress is Progress.Waiting) { delay(250); tick = System.currentTimeMillis() }
    }
    val text = progress?.text(tick) ?: message.takeIf { it.isNotEmpty() }?.let { if (at > 0) "$it · ${hm(at)}" else it }
    if (text != null) Text(text, color = if (progress != null) mint else muted, fontSize = 13.sp, modifier = Modifier.fillMaxWidth())
}
