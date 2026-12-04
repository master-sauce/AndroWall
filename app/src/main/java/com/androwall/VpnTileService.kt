package com.androwall

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Quick Settings tile — start/stop the firewall straight from the shade,
 * without opening the app.
 *
 * First tap on a fresh install needs VPN consent: [VpnService.prepare] returns
 * the system dialog, which is launched from the shade. [pendingStart] keeps the
 * intent to start once consent lands, so the user does not have to tap twice
 * (unless the process dies while the dialog is showing).
 */
class VpnTileService : TileService() {

    private var tileScope: CoroutineScope? = null
    private var stateJob: Job? = null

    override fun onStartListening() {
        super.onStartListening()

        val scope = CoroutineScope(Dispatchers.Main + SupervisorJob()).also { tileScope = it }
        stateJob = scope.launch {
            VpnTrackerService.isRunning.collect { running ->
                renderTile(running)
                // Consent was granted while the tile launched the dialog
                if (!running && pendingStart && VpnService.prepare(this@VpnTileService) == null) {
                    pendingStart = false
                    sendAction(VpnTrackerService.ACTION_START_VPN)
                }
            }
        }
        renderTile(VpnTrackerService.isRunning.value)
    }

    override fun onStopListening() {
        stateJob = null
        tileScope?.cancel()
        tileScope = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        unlockAndRun { toggle() }
    }

    private fun toggle() {
        if (VpnTrackerService.isRunning.value) {
            sendAction(VpnTrackerService.ACTION_STOP_VPN)
            return
        }

        val consent = VpnService.prepare(this)
        if (consent == null) {
            sendAction(VpnTrackerService.ACTION_START_VPN)
        } else {
            pendingStart = true
            requestConsent(consent)
        }
    }

    private fun requestConsent(consent: Intent) {
        val launched = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startActivityAndCollapse(
                    PendingIntent.getActivity(
                        this, 0, consent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                )
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(consent)
            }
        }.isSuccess
        if (!launched) pendingStart = false
    }

    private fun sendAction(action: String) {
        startService(
            Intent(this, VpnTrackerService::class.java).apply { this.action = action }
        )
    }

    private fun renderTile(running: Boolean) {
        val tile = qsTile ?: return
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(R.string.app_name)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (running) "Firewall active" else "Tap to start"
        }
        tile.icon = Icon.createWithResource(this, R.drawable.ic_shield)
        tile.updateTile()
    }

    companion object {
        /** Set when the shade launched the consent dialog; consumed once granted. */
        @Volatile
        private var pendingStart = false
    }
}
