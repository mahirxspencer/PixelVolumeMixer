package com.mahirxspencer.pixelvolumemixer

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import android.widget.Toast
import androidx.core.net.toUri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Quick Settings tile that shows or hides the floating pill without opening the app.
 *
 * The tile writes the same preference as the in-app switch. MixerForegroundService watches
 * that preference and adds or removes the overlay window, so both controls stay in sync.
 */
class MixerTileService : TileService() {

    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    override fun onStartListening() {
        super.onStartListening()
        serviceScope.launch {
            val enabled = VolumePreferencesRepository.getInstance(this@MixerTileService)
                .isFloatingOverlayEnabled
                .first()
            renderTile(enabled)
        }
    }

    override fun onClick() {
        super.onClick()
        if (isLocked) {
            unlockAndRun { toggleOverlay() }
        } else {
            toggleOverlay()
        }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun toggleOverlay() {
        VolumeMixerManager.getInstance(this).toggleFloatingOverlay { enabled ->
            renderTile(enabled)
            // Turn the setting on first. OverlayController watches the overlay app-op, so the
            // pill appears as soon as the user grants permission; no second tap is needed.
            if (enabled && !Settings.canDrawOverlays(this)) {
                openOverlayPermission()
            }
        }
    }

    private fun renderTile(enabled: Boolean) {
        val tile = qsTile ?: return
        tile.state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.subtitle = getString(
            if (enabled) R.string.tile_subtitle_on else R.string.tile_subtitle_off
        )
        tile.updateTile()
    }

    // The Intent overload is the only one on API 29-33. Lint does not see the version guard
    // above and flags it anyway, so suppress just that check.
    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openOverlayPermission() {
        Toast.makeText(this, R.string.tile_permission_needed, Toast.LENGTH_LONG).show()

        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            "package:$packageName".toUri()
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pendingIntent = PendingIntent.getActivity(
                    this,
                    0,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                startActivityAndCollapse(pendingIntent)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Could not open overlay permission settings", t)
        }
    }

    companion object {
        private const val TAG = "MixerTileService"
    }
}
