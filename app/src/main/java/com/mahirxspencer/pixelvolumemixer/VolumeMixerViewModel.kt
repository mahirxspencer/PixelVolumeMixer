package com.mahirxspencer.pixelvolumemixer

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn

enum class ShizukuConnectionStatus {
    WAITING_FOR_SHIZUKU,
    SHIZUKU_OUTDATED,
    PERMISSION_REQUIRED,
    PERMISSION_DENIED,
    BINDING,
    CONNECTED,
    DISCONNECTED
}

data class AppVolumeItem(
    val uid: Int,
    val packageName: String,
    val appName: String,
    val activePlayerCount: Int,
    val sliderValue: Float,
    val isMuted: Boolean,
)

data class VolumeMixerUiState(
    val shizukuStatus: ShizukuConnectionStatus = ShizukuConnectionStatus.WAITING_FOR_SHIZUKU,
    val nowPlayingApps: List<AppVolumeItem> = emptyList(),
    val savedAppVolumes: List<SavedAppVolumeItem> = emptyList(),
    val launchableApps: List<InstalledAppInfo> = emptyList(),
    val isBackgroundServiceEnabled: Boolean = true,
    val isFloatingOverlayEnabled: Boolean = false,
    val isMasterVolumeAvailable: Boolean = false,
    val shizukuApiVersion: Int? = null,
    val errorMessage: String? = null,
) {
    // Convenience helper to check if an app is already saved
    val savedPackageNames: Set<String> by lazy {
        savedAppVolumes.mapTo(HashSet()) { it.packageName }
    }
}

private data class CombinedMixerData(
    val status: ShizukuConnectionStatus,
    val playing: List<AppVolumeItem>,
    val saved: List<SavedAppVolumeItem>,
    val launchable: List<InstalledAppInfo>,
)

private data class SecondaryMixerData(
    val backgroundServiceEnabled: Boolean,
    val floatingOverlayEnabled: Boolean,
    val masterVolumeAvailable: Boolean,
    val apiVersion: Int?,
    val error: String?,
)

class VolumeMixerViewModel(application: Application) : AndroidViewModel(application) {

    private val mixerManager = VolumeMixerManager.getInstance(application)

    private val primaryFlow = combine(
        mixerManager.shizukuStatus,
        mixerManager.nowPlayingApps,
        mixerManager.savedAppVolumes,
        mixerManager.launchableApps
    ) { status, playing, saved, launchable ->
        CombinedMixerData(status, playing, saved, launchable)
    }

    private val secondaryFlow = combine(
        mixerManager.isBackgroundServiceEnabled,
        mixerManager.isFloatingOverlayEnabled,
        mixerManager.shizukuApiVersion,
        mixerManager.errorMessage,
        mixerManager.isMasterVolumeAvailable
    ) { fgs, overlay, apiVer, error, masterAvailable ->
        SecondaryMixerData(fgs, overlay, masterAvailable, apiVer, error)
    }

    val uiState: StateFlow<VolumeMixerUiState> = combine(
        primaryFlow,
        secondaryFlow
    ) { primary, secondary ->
        VolumeMixerUiState(
            shizukuStatus = primary.status,
            nowPlayingApps = primary.playing,
            savedAppVolumes = primary.saved,
            launchableApps = primary.launchable,
            isBackgroundServiceEnabled = secondary.backgroundServiceEnabled,
            isFloatingOverlayEnabled = secondary.floatingOverlayEnabled,
            isMasterVolumeAvailable = secondary.masterVolumeAvailable,
            shizukuApiVersion = secondary.apiVersion,
            errorMessage = secondary.error
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = VolumeMixerUiState()
    )

    fun requestPermissionOrRebind() {
        mixerManager.requestPermissionOrRebind()
    }

    fun refreshActiveApps() {
        mixerManager.refreshActiveApps()
    }

    fun setAppVolume(packageName: String, uid: Int?, sliderValue: Float) {
        mixerManager.setAppVolume(packageName, uid, sliderValue)
    }

    fun toggleMute(packageName: String, uid: Int?) {
        mixerManager.toggleMute(packageName, uid)
    }

    fun setAllowOverlap(packageName: String, allow: Boolean) {
        mixerManager.setAllowOverlap(packageName, allow)
    }

    fun addAppToSaved(packageName: String, initialVolume: Float = 1.0f) {
        mixerManager.addAppToSaved(packageName, initialVolume)
    }

    fun removeSavedApp(packageName: String) {
        mixerManager.removeSavedApp(packageName)
    }

    fun setBackgroundServiceEnabled(enabled: Boolean) {
        mixerManager.setBackgroundServiceEnabled(enabled)
    }

    fun setFloatingOverlayEnabled(enabled: Boolean) {
        mixerManager.setFloatingOverlayEnabled(enabled)
    }
}
