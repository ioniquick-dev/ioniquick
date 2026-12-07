package com.ioniqquick

import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.combine
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * One-tap climate from the Quick Settings shade, without opening the app.
 * Only the system can bind this service (BIND_QUICK_SETTINGS_TILE), so unlike
 * BlueDeck's widgets no other app can trigger vehicle commands through it.
 * The phone must be unlocked before a command is sent.
 */
class ClimateTile : TileService() {
    private var listening: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        val g = graph
        listening?.cancel()
        listening = g.scope.launch {
            g.ready.await()
            combine(g.state, g.busy, g.checking) { s, busy, waiting -> Triple(s, busy, waiting) }.collect { (s, busy, waiting) ->
                withContext(Dispatchers.Main) { render(s, busy, waiting) }
            }
        }
    }

    override fun onStopListening() {
        listening?.cancel(); listening = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        unlockAndRun {
            val g = graph
            g.launch {
                val s = state.value
                if (!s.loggedIn || s.vehicle == null || s.carInUse(System.currentTimeMillis())) return@launch
                command(if (s.climateRunning(System.currentTimeMillis())) "stop" else "start")
            }
        }
    }

    private fun render(s: QuickState, busy: Boolean, waiting: Boolean) {
        val tile = qsTile ?: return
        val now = System.currentTimeMillis()
        val inUse = s.carInUse(now)
        val running = !inUse && s.climateRunning(now)
        tile.label = "Climate"
        tile.state = when {
            !s.loggedIn || s.vehicle == null || inUse -> Tile.STATE_UNAVAILABLE
            running -> Tile.STATE_ACTIVE
            else -> Tile.STATE_INACTIVE
        }
        val subtitle = when {
            !s.loggedIn -> "Sign in first"
            inUse -> "Car in use"
            waiting -> graph.checkRetry.value.let { if (it == 0) "Checking…" else "Retry $it of $CHECK_RETRIES…" }
            busy -> "Sending…"
            running -> s.climateFinish(now)?.let { "On until " + Instant.ofEpochMilli(it)
                .atZone(ZoneId.systemDefault()).format(DateTimeFormatter.ofPattern("HH:mm")) } ?: "On"
            else -> "${fmt(s.climate.temperature)}°C"
        }
        if (Build.VERSION.SDK_INT >= 29) tile.subtitle = subtitle
        tile.contentDescription = "Climate, $subtitle"
        tile.updateTile()
    }

    companion object {
        fun update(context: Context) {
            runCatching { requestListeningState(context, ComponentName(context, ClimateTile::class.java)) }
        }
        private fun fmt(t: Double) = if (t % 1.0 == 0.0) t.toInt().toString() else t.toString()
    }
}
