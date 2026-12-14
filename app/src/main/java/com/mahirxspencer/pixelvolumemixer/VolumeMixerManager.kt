package com.mahirxspencer.pixelvolumemixer

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import java.util.concurrent.ConcurrentHashMap

class VolumeMixerManager private constructor(context: Context) {

    private val applicationContext = context.applicationContext
    private val repository = VolumePreferencesRepository.getInstance(applicationContext)
    private val installedAppsRepo = InstalledAppsRepository(applicationContext)
    private val packageManager: PackageManager = applicationContext.packageManager

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val volumeWriteDispatcher = Dispatchers.IO.limitedParallelism(1)

    private val _shizukuStatus = MutableStateFlow(ShizukuConnectionStatus.WAITING_FOR_SHIZUKU)
    val shizukuStatus: StateFlow<ShizukuConnectionStatus> = _shizukuStatus.asStateFlow()

    private val _rawActiveApps = MutableStateFlow<List<ActiveAudioApp>>(emptyList())

    private val _nowPlayingApps = MutableStateFlow<List<AppVolumeItem>>(emptyList())
    val nowPlayingApps: StateFlow<List<AppVolumeItem>> = _nowPlayingApps.asStateFlow()

    // Backwards compatibility alias for activeApps
    val activeApps: StateFlow<List<AppVolumeItem>> = _nowPlayingApps

    private val _savedAppVolumes = MutableStateFlow<List<SavedAppVolumeItem>>(emptyList())
    val savedAppVolumes: StateFlow<List<SavedAppVolumeItem>> = _savedAppVolumes.asStateFlow()

    private val _launchableApps = MutableStateFlow<List<InstalledAppInfo>>(emptyList())
    val launchableApps: StateFlow<List<InstalledAppInfo>> = _launchableApps.asStateFlow()

    private val _shizukuApiVersion = MutableStateFlow<Int?>(null)
    val shizukuApiVersion: StateFlow<Int?> = _shizukuApiVersion.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    val isBackgroundServiceEnabled: StateFlow<Boolean> = repository.isBackgroundServiceEnabled
        .stateIn(scope, SharingStarted.Eagerly, true)

    val isFloatingOverlayEnabled: StateFlow<Boolean> = repository.isFloatingOverlayEnabled
        .stateIn(scope, SharingStarted.Eagerly, false)

    // Local AudioManager: only used to seed the master slider with a truthful range before the
    // privileged UserService is bound. Every STREAM_MUSIC write stays in VolumeUserService.
    private val localAudioManager =
        applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    // Master STREAM_MUSIC volume, read/written through the privileged UserService.
    private val _masterVolume = MutableStateFlow(
        try {
            localAudioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        } catch (_: Throwable) {
            0
        }
    )
    val masterVolume: StateFlow<Int> = _masterVolume.asStateFlow()

    private val _masterMaxVolume = MutableStateFlow(
        try {
            localAudioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        } catch (_: Throwable) {
            25
        }
    )
    val masterMaxVolume: StateFlow<Int> = _masterMaxVolume.asStateFlow()

    /** False until the privileged UserService is bound and can actually move STREAM_MUSIC. */
    private val _isMasterVolumeAvailable = MutableStateFlow(false)
    val isMasterVolumeAvailable: StateFlow<Boolean> = _isMasterVolumeAvailable.asStateFlow()

    private var masterVolumeSyncJob: Job? = null

    @Volatile
    private var masterVolumeGeneration = 0

    // In-memory cache of presets (synced with DataStore)
    private val cachedPresets = ConcurrentHashMap<String, PackageVolumePreset>()
    private val appLabelCache = ConcurrentHashMap<String, String>()

    @Volatile
    private var mixerService: IVolumeMixerService? = null
    @Volatile
    private var isBinding = false
    @Volatile
    private var isBound = false
    private var hasAutoRequestedPermission = false

    private val userServiceArgs = Shizuku.UserServiceArgs(
        ComponentName(applicationContext, VolumeUserService::class.java)
    )
        .daemon(false)
        .processNameSuffix("volume_mixer")
        .tag("volume_mixer_service")
        .debuggable(BuildConfig.DEBUG)
        .version(5)

    private val mixerCallback = object : IVolumeMixerCallback.Stub() {
        override fun onActiveAudioAppsChanged(apps: MutableList<ActiveAudioApp>?) {
            val safeList = apps?.toList() ?: emptyList()
            _rawActiveApps.value = safeList
            recalculateLists(safeList)
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            isBinding = false
            if (binder == null || !binder.pingBinder()) {
                isBound = false
                mixerService = null
                _shizukuStatus.value = ShizukuConnectionStatus.DISCONNECTED
                _errorMessage.value = "Received dead service binder from Shizuku"
                return
            }

            val service = IVolumeMixerService.Stub.asInterface(binder)
            mixerService = service
            isBound = true
            _isMasterVolumeAvailable.value = true
            startMasterVolumeSync()

            scope.launch(Dispatchers.IO) {
                try {
                    service.registerCallback(mixerCallback)

                    // 0. Read current master media volume from the privileged process
                    try {
                        val max = service.masterMaxVolume.coerceAtLeast(1)
                        _masterMaxVolume.value = max
                        _masterVolume.value = service.masterVolume.coerceIn(0, max)
                    } catch (t: Throwable) {
                        Log.d(TAG, "Failed to read master volume: ${t.message}")
                    }

                    // 1. Sync all stored presets into VolumeUserService
                    val initialPresets = repository.getInitialPresets()
                    cachedPresets.putAll(initialPresets)
                    // Older builds restored TAKE_AUDIO_FOCUS to "default", which Android 16
                    // treats as denied, so players like YouTube stopped right after starting.
                    // Repair every saved app once after the update; after that only apps with
                    // overlap turned on get a focus write on connect.
                    val repairFocusModes = !repository.isFocusModeRepaired()
                    var focusRepairComplete = true
                    for ((pkg, preset) in initialPresets) {
                        try {
                            service.setPackageVolume(pkg, preset.effectiveVolume)
                            if (preset.allowOverlap) {
                                service.setIgnoreAudioFocus(pkg, true)
                                repository.addOverlapPackage(pkg)
                            } else if (repairFocusModes) {
                                if (!service.setIgnoreAudioFocus(pkg, false)) {
                                    focusRepairComplete = false
                                }
                            }
                        } catch (t: Throwable) {
                            focusRepairComplete = false
                            Log.d(TAG, "Failed to sync initial settings for $pkg: ${t.message}")
                        }
                    }
                    // A preset can be removed while the service is down. The app-ops entry
                    // outlives the preset, so restore focus from the persisted overlap list.
                    for (pkg in repository.getOverlapPackages()) {
                        if (initialPresets[pkg]?.allowOverlap == true) continue
                        val installed = try {
                            packageManager.getApplicationInfo(pkg, 0)
                            true
                        } catch (_: Throwable) {
                            false
                        }
                        if (!installed) {
                            repository.removeOverlapPackage(pkg)
                            continue
                        }
                        try {
                            if (service.setIgnoreAudioFocus(pkg, false)) {
                                repository.removeOverlapPackage(pkg)
                            }
                        } catch (t: Throwable) {
                            Log.d(TAG, "Failed to restore focus for $pkg: ${t.message}")
                        }
                    }
                    if (repairFocusModes && focusRepairComplete) {
                        repository.markFocusModeRepaired()
                    }

                    // 2. Fetch current active audio apps
                    val apps = service.activeAudioApps ?: emptyList()
                    _rawActiveApps.value = apps
                    recalculateLists(apps)

                    _shizukuStatus.value = ShizukuConnectionStatus.CONNECTED
                    _shizukuApiVersion.value = safeShizukuVersion()
                    _errorMessage.value = null

                    // 3. Start foreground service if enabled
                    if (isBackgroundServiceEnabled.value) {
                        launch(Dispatchers.Main) {
                            try {
                                MixerForegroundService.start(applicationContext)
                            } catch (t: Throwable) {
                                Log.e(TAG, "Failed to start MixerForegroundService on connection", t)
                            }
                        }
                    }
                } catch (t: Throwable) {
                    Log.e(TAG, "Error initializing VolumeUserService connection", t)
                    _shizukuStatus.value = ShizukuConnectionStatus.DISCONNECTED
                    _errorMessage.value = t.message ?: "Failed to communicate with VolumeUserService"
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            isBound = false
            mixerService = null
            _isMasterVolumeAvailable.value = false
            stopMasterVolumeSync()
            if (!isBinding) {
                _shizukuStatus.value = ShizukuConnectionStatus.DISCONNECTED
                _rawActiveApps.value = emptyList()
                _nowPlayingApps.value = emptyList()
                recalculateLists(emptyList())
            }
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        Log.d(TAG, "Shizuku binder received")
        handleBinderAvailable()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        Log.w(TAG, "Shizuku binder dead")
        isBinding = false
        isBound = false
        mixerService = null
        _isMasterVolumeAvailable.value = false
        stopMasterVolumeSync()
        _shizukuStatus.value = ShizukuConnectionStatus.WAITING_FOR_SHIZUKU
        _shizukuApiVersion.value = null
        _rawActiveApps.value = emptyList()
        _nowPlayingApps.value = emptyList()
        _errorMessage.value = null
        recalculateLists(emptyList())
    }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode != REQUEST_CODE_SHIZUKU_PERMISSION) return@OnRequestPermissionResultListener
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                bindUserService()
            } else {
                _shizukuStatus.value = ShizukuConnectionStatus.PERMISSION_DENIED
                _errorMessage.value = "Shizuku permission was denied"
            }
        }

    init {
        // Load launchable apps for app picker
        scope.launch {
            try {
                _launchableApps.value = installedAppsRepo.getLaunchableApps()
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to load launchable apps", t)
            }
        }

        // Collect continuous DataStore preset changes
        scope.launch {
            repository.presets.collectLatest { presets ->
                cachedPresets.putAll(presets)
                recalculateLists(_rawActiveApps.value)
            }
        }

        // Control foreground service lifecycle based on toggle
        scope.launch {
            isBackgroundServiceEnabled.collectLatest { enabled ->
                if (enabled && _shizukuStatus.value == ShizukuConnectionStatus.CONNECTED) {
                    try {
                        MixerForegroundService.start(applicationContext)
                    } catch (t: Throwable) {
                        Log.e(TAG, "Could not start MixerForegroundService", t)
                    }
                } else if (!enabled) {
                    try {
                        MixerForegroundService.stop(applicationContext)
                    } catch (t: Throwable) {
                        Log.e(TAG, "Could not stop MixerForegroundService", t)
                    }
                }
            }
        }

        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(permissionResultListener)
    }

    fun ensureConnected() {
        if (!isBound && !isBinding) {
            handleBinderAvailable()
        }
    }

    private fun handleBinderAvailable() {
        if (!Shizuku.pingBinder()) {
            _shizukuStatus.value = ShizukuConnectionStatus.WAITING_FOR_SHIZUKU
            return
        }

        if (Shizuku.isPreV11()) {
            _shizukuStatus.value = ShizukuConnectionStatus.SHIZUKU_OUTDATED
            _shizukuApiVersion.value = safeShizukuVersion()
            _errorMessage.value = "Shizuku v11 or higher is required"
            return
        }

        val granted = try {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }

        if (granted) {
            bindUserService()
        } else {
            _shizukuStatus.value = ShizukuConnectionStatus.PERMISSION_REQUIRED
            _shizukuApiVersion.value = safeShizukuVersion()
            _errorMessage.value = null
            if (!hasAutoRequestedPermission) {
                hasAutoRequestedPermission = true
                requestShizukuPermission()
            }
        }
    }

    fun requestPermissionOrRebind() {
        if (!Shizuku.pingBinder()) {
            _shizukuStatus.value = ShizukuConnectionStatus.WAITING_FOR_SHIZUKU
            _errorMessage.value = "Shizuku service is not running yet. Start Shizuku and tap Retry."
            return
        }

        if (Shizuku.isPreV11()) {
            _shizukuStatus.value = ShizukuConnectionStatus.SHIZUKU_OUTDATED
            return
        }

        val granted = try {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }

        if (!granted) {
            requestShizukuPermission()
        } else {
            rebindUserService()
        }
    }

    private fun requestShizukuPermission() {
        try {
            Shizuku.requestPermission(REQUEST_CODE_SHIZUKU_PERMISSION)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to request Shizuku permission", t)
            _shizukuStatus.value = ShizukuConnectionStatus.WAITING_FOR_SHIZUKU
            _errorMessage.value = t.message
        }
    }

    private fun bindUserService() {
        if (isBound || isBinding) return
        isBinding = true
        _shizukuStatus.value = ShizukuConnectionStatus.BINDING
        _shizukuApiVersion.value = safeShizukuVersion()
        _errorMessage.value = null

        try {
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
        } catch (t: Throwable) {
            isBinding = false
            Log.e(TAG, "bindUserService failed", t)
            _shizukuStatus.value = ShizukuConnectionStatus.DISCONNECTED
            _errorMessage.value = t.message ?: "Failed to bind Shizuku UserService"
        }
    }

    private fun rebindUserService() {
        val wasConnected = isBound || isBinding
        isBinding = true
        _shizukuStatus.value = ShizukuConnectionStatus.BINDING
        _errorMessage.value = null

        try {
            if (wasConnected) {
                Shizuku.unbindUserService(userServiceArgs, serviceConnection, true)
            }
        } catch (_: Throwable) {
        }
        isBound = false
        mixerService = null

        if (wasConnected) {
            scope.launch {
                kotlinx.coroutines.delay(200)
                try {
                    Shizuku.bindUserService(userServiceArgs, serviceConnection)
                } catch (t: Throwable) {
                    isBinding = false
                    Log.e(TAG, "bindUserService failed during rebind", t)
                    _shizukuStatus.value = ShizukuConnectionStatus.DISCONNECTED
                    _errorMessage.value = t.message ?: "Failed to rebind Shizuku UserService"
                }
            }
        } else {
            bindUserService()
        }
    }

    fun refreshActiveApps() {
        val service = mixerService ?: return
        scope.launch(Dispatchers.IO) {
            try {
                val apps = service.activeAudioApps ?: emptyList()
                _rawActiveApps.value = apps
                recalculateLists(apps)
            } catch (t: Throwable) {
                Log.e(TAG, "refreshActiveApps failed", t)
            }
        }
    }

    fun setAppVolume(packageName: String, uid: Int?, sliderValue: Float) {
        val clamped = sliderValue.coerceIn(0f, 1f)
        val current = cachedPresets[packageName] ?: PackageVolumePreset()
        val updated = current.copy(volume = clamped, isMuted = false, isExplicitlySaved = true)
        cachedPresets[packageName] = updated

        // Immediate UI feedback
        updateItemInState(packageName, clamped, isMuted = false)

        // Persist to DataStore
        scope.launch(Dispatchers.IO) {
            try {
                repository.saveVolume(packageName, clamped)
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to persist volume for $packageName", t)
            }
        }

        // Apply via UserService
        val service = mixerService ?: return
        scope.launch(volumeWriteDispatcher) {
            try {
                if (uid != null && uid >= 0) {
                    service.setUidVolume(uid, clamped)
                } else {
                    service.setPackageVolume(packageName, clamped)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to set volume for $packageName", t)
            }
        }
    }

    fun toggleMute(packageName: String, uid: Int?) {
        val current = cachedPresets[packageName] ?: PackageVolumePreset()
        val newMuted = !current.isMuted
        val updated = current.copy(isMuted = newMuted, isExplicitlySaved = true)
        cachedPresets[packageName] = updated

        // Immediate UI feedback
        updateItemInState(packageName, current.volume, isMuted = newMuted)

        // Persist to DataStore
        scope.launch(Dispatchers.IO) {
            try {
                repository.saveMute(packageName, newMuted)
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to persist mute for $packageName", t)
            }
        }

        // Apply via UserService
        val service = mixerService ?: return
        val targetVolume = updated.effectiveVolume
        scope.launch(volumeWriteDispatcher) {
            try {
                if (uid != null && uid >= 0) {
                    service.setUidVolume(uid, targetVolume)
                } else {
                    service.setPackageVolume(packageName, targetVolume)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to toggle mute for $packageName", t)
            }
        }
    }

    fun setAllowOverlap(packageName: String, allow: Boolean) {
        val current = cachedPresets[packageName] ?: PackageVolumePreset()
        val updated = current.copy(allowOverlap = allow, isExplicitlySaved = true)
        cachedPresets[packageName] = updated
        recalculateLists(_rawActiveApps.value)

        scope.launch(Dispatchers.IO) {
            try {
                repository.setAllowOverlap(packageName, allow)
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to save allowOverlap for $packageName", t)
            }
        }

        // Persist the request first: if the service is down the next connect applies it,
        // and a later removal still has a record to restore from.
        if (allow) {
            scope.launch(Dispatchers.IO) {
                try {
                    repository.addOverlapPackage(packageName)
                } catch (t: Throwable) {
                    Log.d(TAG, "Failed to track overlap for $packageName", t)
                }
            }
        }

        val service = mixerService ?: return
        scope.launch(Dispatchers.IO) {
            try {
                val applied = service.setIgnoreAudioFocus(packageName, allow)
                if (applied && !allow) {
                    repository.removeOverlapPackage(packageName)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to setIgnoreAudioFocus for $packageName", t)
            }
        }
    }

    fun addAppToSaved(packageName: String, initialVolume: Float = 1.0f) {
        val current = cachedPresets[packageName] ?: PackageVolumePreset(volume = initialVolume)
        cachedPresets[packageName] = current.copy(isExplicitlySaved = true, volume = initialVolume)
        recalculateLists(_rawActiveApps.value)

        scope.launch(Dispatchers.IO) {
            try {
                repository.addExplicitApp(packageName, initialVolume)
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to add explicit app $packageName", t)
            }
        }
    }

    fun removeSavedApp(packageName: String) {
        val current = cachedPresets[packageName] ?: return
        cachedPresets[packageName] = current.copy(isExplicitlySaved = false)
        recalculateLists(_rawActiveApps.value)

        scope.launch(Dispatchers.IO) {
            try {
                repository.removePreset(packageName)
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to remove preset $packageName", t)
            }
        }

        // Restore normal audio focus mode if overlap was enabled. If the service is down,
        // the package stays in the persisted overlap list and the next connect restores it.
        if (current.allowOverlap) {
            val service = mixerService
            if (service != null) {
                scope.launch(Dispatchers.IO) {
                    try {
                        if (service.setIgnoreAudioFocus(packageName, false)) {
                            repository.removeOverlapPackage(packageName)
                        }
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }

    fun setBackgroundServiceEnabled(enabled: Boolean) {
        scope.launch {
            repository.setBackgroundServiceEnabled(enabled)
        }
    }

    fun setFloatingOverlayEnabled(enabled: Boolean) {
        scope.launch(Dispatchers.IO) {
            try {
                repository.setFloatingOverlayEnabled(enabled)
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to persist floating overlay state", t)
            }
        }
        // The overlay is hosted by the foreground service, so make sure it is running.
        if (enabled) {
            setBackgroundServiceEnabled(true)
        }
    }

    /**
     * Flips the floating overlay setting on the app-lifetime scope. A Quick Settings tile can
     * be unbound right after a click, so the read and the write must not live in the tile.
     */
    fun toggleFloatingOverlay(onResult: (enabled: Boolean) -> Unit = {}) {
        scope.launch {
            val currentlyEnabled = try {
                repository.isFloatingOverlayEnabled.first()
            } catch (_: Throwable) {
                false
            }
            val enabled = !currentlyEnabled
            setFloatingOverlayEnabled(enabled)
            onResult(enabled)
        }
    }

    /**
     * Hardware volume keys change STREAM_MUSIC behind our back and there is no public callback for
     * it, so poll while the service is bound. refreshMasterVolume() is generation-guarded, so a
     * poll can never yank the slider out from under a drag.
     */
    private fun startMasterVolumeSync() {
        if (masterVolumeSyncJob?.isActive == true) return
        masterVolumeSyncJob = scope.launch {
            while (isActive) {
                delay(MASTER_VOLUME_SYNC_INTERVAL_MS)
                refreshMasterVolume()
            }
        }
    }

    private fun stopMasterVolumeSync() {
        masterVolumeSyncJob?.cancel()
        masterVolumeSyncJob = null
    }

    fun refreshMasterVolume() {
        val service = mixerService ?: return
        val generation = masterVolumeGeneration
        scope.launch(Dispatchers.IO) {
            try {
                val max = service.masterMaxVolume.coerceAtLeast(1)
                val current = service.masterVolume.coerceIn(0, max)
                _masterMaxVolume.value = max
                // Don't let a slow read overwrite a slider value the user just changed.
                if (masterVolumeGeneration == generation) {
                    _masterVolume.value = current
                }
            } catch (t: Throwable) {
                Log.d(TAG, "refreshMasterVolume failed: ${t.message}")
            }
        }
    }

    fun setMasterVolume(index: Int) {
        masterVolumeGeneration++
        val clamped = index.coerceIn(0, _masterMaxVolume.value.coerceAtLeast(1))
        _masterVolume.value = clamped

        val service = mixerService ?: return
        scope.launch(volumeWriteDispatcher) {
            try {
                service.setMasterVolume(clamped)
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to set master volume", t)
            }
        }
    }

    private fun updateItemInState(packageName: String, volume: Float, isMuted: Boolean) {
        _nowPlayingApps.update { list ->
            list.map { item ->
                if (item.packageName == packageName) {
                    item.copy(sliderValue = volume, isMuted = isMuted)
                } else {
                    item
                }
            }
        }
        _savedAppVolumes.update { list ->
            list.map { item ->
                if (item.packageName == packageName) {
                    item.copy(sliderValue = volume, isMuted = isMuted)
                } else {
                    item
                }
            }
        }
    }

    private fun recalculateLists(rawApps: List<ActiveAudioApp>) {
        val activeMap = rawApps.associateBy { it.packageName }

        // 1. Now Playing Apps
        val playingItems = rawApps.map { app ->
            val preset = cachedPresets[app.packageName] ?: PackageVolumePreset()
            AppVolumeItem(
                uid = app.uid,
                packageName = app.packageName,
                appName = app.appName,
                activePlayerCount = app.activePlayerCount,
                sliderValue = preset.volume,
                isMuted = preset.isMuted
            )
        }
        _nowPlayingApps.value = playingItems

        // 2. Saved App Volumes (explicitly saved or customized apps)
        val savedPackages = cachedPresets.filter { it.value.isExplicitlySaved }.keys.toMutableSet()
        val savedList = savedPackages.map { pkg ->
            val preset = cachedPresets[pkg] ?: PackageVolumePreset()
            val active = activeMap[pkg]
            SavedAppVolumeItem(
                packageName = pkg,
                appName = resolveAppLabel(pkg),
                sliderValue = preset.volume,
                isMuted = preset.isMuted,
                allowOverlap = preset.allowOverlap,
                isCurrentlyPlaying = active != null,
                activeUid = active?.uid,
                activePlayerCount = active?.activePlayerCount ?: 0
            )
        }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.appName })

        _savedAppVolumes.value = savedList
    }

    private fun resolveAppLabel(packageName: String): String {
        appLabelCache[packageName]?.let { return it }
        val label = try {
            val info = packageManager.getApplicationInfo(packageName, 0)
            packageManager.getApplicationLabel(info).toString()
        } catch (_: Throwable) {
            packageName
        }
        appLabelCache[packageName] = label
        return label
    }

    private fun safeShizukuVersion(): Int? {
        return try {
            if (Shizuku.pingBinder()) Shizuku.getVersion() else null
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        private const val TAG = "VolumeMixerManager"
        private const val REQUEST_CODE_SHIZUKU_PERMISSION = 1001
        private const val MASTER_VOLUME_SYNC_INTERVAL_MS = 1_500L

        @Volatile
        private var INSTANCE: VolumeMixerManager? = null

        fun getInstance(context: Context): VolumeMixerManager {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: VolumeMixerManager(context.applicationContext).also { INSTANCE = it }
            }
        }
    }
}
