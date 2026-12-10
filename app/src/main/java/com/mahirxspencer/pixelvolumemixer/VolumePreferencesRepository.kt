package com.mahirxspencer.pixelvolumemixer

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.IOException

private val Context.volumeDataStore: DataStore<Preferences> by preferencesDataStore(name = "volume_mixer_prefs")

data class PackageVolumePreset(
    val volume: Float = 1.0f,
    val isMuted: Boolean = false,
    val isExplicitlySaved: Boolean = false,
    val allowOverlap: Boolean = false,
) {
    val effectiveVolume: Float
        get() = if (isMuted) 0f else volume
}

class VolumePreferencesRepository private constructor(context: Context) {

    private val dataStore = context.applicationContext.volumeDataStore

    val isBackgroundServiceEnabled: Flow<Boolean> = dataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[KEY_BACKGROUND_SERVICE_ENABLED] ?: true
        }

    val isFloatingOverlayEnabled: Flow<Boolean> = dataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            preferences[KEY_FLOATING_OVERLAY_ENABLED] ?: false
        }

    /** Packages whose focus bypass was requested; each keeps `ignore` until it is restored. */
    val overlapPackages: Flow<Set<String>> = dataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences -> preferences[KEY_OVERLAP_PACKAGES] ?: emptySet() }

    val presets: Flow<Map<String, PackageVolumePreset>> = dataStore.data
        .catch { exception ->
            if (exception is IOException) emit(emptyPreferences()) else throw exception
        }
        .map { preferences ->
            val presetMap = mutableMapOf<String, PackageVolumePreset>()
            preferences.asMap().forEach { (key, value) ->
                val name = key.name
                when {
                    name.startsWith(PREFIX_VOLUME) && value is Float -> {
                        val pkg = name.removePrefix(PREFIX_VOLUME)
                        val current = presetMap[pkg] ?: PackageVolumePreset()
                        presetMap[pkg] = current.copy(volume = value)
                    }
                    name.startsWith(PREFIX_MUTE) && value is Boolean -> {
                        val pkg = name.removePrefix(PREFIX_MUTE)
                        val current = presetMap[pkg] ?: PackageVolumePreset()
                        presetMap[pkg] = current.copy(isMuted = value)
                    }
                    name.startsWith(PREFIX_EXPLICIT_SAVED) && value is Boolean -> {
                        val pkg = name.removePrefix(PREFIX_EXPLICIT_SAVED)
                        val current = presetMap[pkg] ?: PackageVolumePreset()
                        presetMap[pkg] = current.copy(isExplicitlySaved = value)
                    }
                    name.startsWith(PREFIX_ALLOW_OVERLAP) && value is Boolean -> {
                        val pkg = name.removePrefix(PREFIX_ALLOW_OVERLAP)
                        val current = presetMap[pkg] ?: PackageVolumePreset()
                        presetMap[pkg] = current.copy(allowOverlap = value)
                    }
                }
            }
            presetMap
        }

    suspend fun getInitialPresets(): Map<String, PackageVolumePreset> {
        return try {
            presets.first()
        } catch (_: Throwable) {
            emptyMap()
        }
    }

    suspend fun getOverlapPackages(): Set<String> {
        return try {
            overlapPackages.first()
        } catch (_: Throwable) {
            emptySet()
        }
    }

    suspend fun addOverlapPackage(packageName: String) {
        dataStore.edit { preferences ->
            val current = preferences[KEY_OVERLAP_PACKAGES] ?: emptySet()
            if (packageName !in current) {
                preferences[KEY_OVERLAP_PACKAGES] = current + packageName
            }
        }
    }

    suspend fun removeOverlapPackage(packageName: String) {
        dataStore.edit { preferences ->
            val current = preferences[KEY_OVERLAP_PACKAGES] ?: emptySet()
            if (packageName in current) {
                preferences[KEY_OVERLAP_PACKAGES] = current - packageName
            }
        }
    }

    suspend fun isFocusModeRepaired(): Boolean {
        return try {
            dataStore.data.first()[KEY_FOCUS_MODE_REPAIRED] ?: false
        } catch (_: Throwable) {
            false
        }
    }

    suspend fun markFocusModeRepaired() {
        dataStore.edit { preferences ->
            preferences[KEY_FOCUS_MODE_REPAIRED] = true
        }
    }

    suspend fun saveVolume(packageName: String, volume: Float) {
        val clamped = volume.coerceIn(0f, 1f)
        dataStore.edit { preferences ->
            preferences[floatPreferencesKey(PREFIX_VOLUME + packageName)] = clamped
            // Unmute when adjusting volume slider
            preferences[booleanPreferencesKey(PREFIX_MUTE + packageName)] = false
            // Mark as explicitly saved once modified
            preferences[booleanPreferencesKey(PREFIX_EXPLICIT_SAVED + packageName)] = true
        }
    }

    suspend fun saveMute(packageName: String, isMuted: Boolean) {
        dataStore.edit { preferences ->
            preferences[booleanPreferencesKey(PREFIX_MUTE + packageName)] = isMuted
            preferences[booleanPreferencesKey(PREFIX_EXPLICIT_SAVED + packageName)] = true
        }
    }

    suspend fun setAllowOverlap(packageName: String, allow: Boolean) {
        dataStore.edit { preferences ->
            preferences[booleanPreferencesKey(PREFIX_ALLOW_OVERLAP + packageName)] = allow
            preferences[booleanPreferencesKey(PREFIX_EXPLICIT_SAVED + packageName)] = true
        }
    }

    suspend fun addExplicitApp(packageName: String, initialVolume: Float = 1.0f) {
        dataStore.edit { preferences ->
            preferences[booleanPreferencesKey(PREFIX_EXPLICIT_SAVED + packageName)] = true
            if (!preferences.contains(floatPreferencesKey(PREFIX_VOLUME + packageName))) {
                preferences[floatPreferencesKey(PREFIX_VOLUME + packageName)] = initialVolume.coerceIn(0f, 1f)
            }
            if (!preferences.contains(booleanPreferencesKey(PREFIX_MUTE + packageName))) {
                preferences[booleanPreferencesKey(PREFIX_MUTE + packageName)] = false
            }
        }
    }

    suspend fun removePreset(packageName: String) {
        dataStore.edit { preferences ->
            preferences.remove(floatPreferencesKey(PREFIX_VOLUME + packageName))
            preferences.remove(booleanPreferencesKey(PREFIX_MUTE + packageName))
            preferences.remove(booleanPreferencesKey(PREFIX_EXPLICIT_SAVED + packageName))
            preferences.remove(booleanPreferencesKey(PREFIX_ALLOW_OVERLAP + packageName))
        }
    }

    suspend fun setBackgroundServiceEnabled(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[KEY_BACKGROUND_SERVICE_ENABLED] = enabled
        }
    }

    suspend fun setFloatingOverlayEnabled(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[KEY_FLOATING_OVERLAY_ENABLED] = enabled
        }
    }

    companion object {
        private const val PREFIX_VOLUME = "pkg_vol_"
        private const val PREFIX_MUTE = "pkg_mute_"
        private const val PREFIX_EXPLICIT_SAVED = "pkg_saved_"
        private const val PREFIX_ALLOW_OVERLAP = "pkg_overlap_"
        private val KEY_BACKGROUND_SERVICE_ENABLED = booleanPreferencesKey("key_background_service_enabled")
        private val KEY_FLOATING_OVERLAY_ENABLED = booleanPreferencesKey("key_floating_overlay_enabled")
        private val KEY_OVERLAP_PACKAGES = stringSetPreferencesKey("key_overlap_packages")
        private val KEY_FOCUS_MODE_REPAIRED = booleanPreferencesKey("key_focus_mode_repaired")

        @Volatile
        private var INSTANCE: VolumePreferencesRepository? = null

        fun getInstance(context: Context): VolumePreferencesRepository {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: VolumePreferencesRepository(context.applicationContext).also { INSTANCE = it }
            }
        }
    }
}
