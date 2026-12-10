package com.mahirxspencer.pixelvolumemixer

import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Handler
import android.os.HandlerThread
import android.os.RemoteCallbackList
import android.util.Log
import androidx.annotation.Keep
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.io.BufferedReader
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Pattern
import kotlin.system.exitProcess

@Keep
class VolumeUserService @Keep constructor(
    context: Context
) : IVolumeMixerService.Stub() {

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val packageManager: PackageManager = context.packageManager

    private val handlerThread = HandlerThread("VolumeUserServicePlayback").apply { start() }
    private val callbackHandler = Handler(handlerThread.looper)

    private val callbacks = RemoteCallbackList<IVolumeMixerCallback>()
    private val callbackBroadcastLock = Any()

    // Slider values in [0f..1f] (source of truth for enforcing volume on new players)
    private val uidVolumes = ConcurrentHashMap<Int, Float>()
    private val packageVolumes = ConcurrentHashMap<String, Float>()
    private val uidPackageCache = ConcurrentHashMap<Int, String>()
    private val packageLabelCache = ConcurrentHashMap<String, String>()

    private var getClientUidMethod: Method? = null
    private var getPlayerProxyMethod: Method? = null
    private var getPlayerStateMethod: Method? = null
    @Volatile
    private var playerProxySetVolumeMethod: Method? = null

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            val currentConfigs = configs ?: audioManager.activePlaybackConfigurations
            enforceStoredVolumes(currentConfigs)
            notifyCallbacks(buildActiveAudioApps(currentConfigs))
        }
    }

    init {
        try {
            HiddenApiBypass.addHiddenApiExemptions(
                "Landroid/media/AudioPlaybackConfiguration;",
                "Landroid/media/PlayerProxy;"
            )
        } catch (t: Throwable) {
            Log.w(TAG, "HiddenApiBypass exemption failed", t)
        }

        try {
            val configClass = AudioPlaybackConfiguration::class.java
            getClientUidMethod = configClass.getDeclaredMethod("getClientUid").apply {
                isAccessible = true
            }
            getPlayerProxyMethod = configClass.getDeclaredMethod("getPlayerProxy").apply {
                isAccessible = true
            }
            getPlayerStateMethod = try {
                configClass.getDeclaredMethod("getPlayerState").apply {
                    isAccessible = true
                }
            } catch (_: Throwable) {
                null
            }
            playerProxySetVolumeMethod = try {
                Class.forName("android.media.PlayerProxy")
                    .getDeclaredMethod("setVolume", Float::class.javaPrimitiveType)
                    .apply { isAccessible = true }
            } catch (_: Throwable) {
                null
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to resolve AudioPlaybackConfiguration reflection methods", t)
        }

        audioManager.registerAudioPlaybackCallback(playbackCallback, callbackHandler)
    }

    override fun destroy() {
        try {
            audioManager.unregisterAudioPlaybackCallback(playbackCallback)
        } catch (_: Throwable) {
        }
        callbacks.kill()
        handlerThread.quitSafely()
        exitProcess(0)
    }

    override fun getActiveAudioApps(): List<ActiveAudioApp> {
        return try {
            buildActiveAudioApps(audioManager.activePlaybackConfigurations)
        } catch (t: Throwable) {
            Log.e(TAG, "getActiveAudioApps failed", t)
            emptyList()
        }
    }

    override fun setUidVolume(uid: Int, volume: Float) {
        val clamped = volume.coerceIn(0f, 1f)
        uidVolumes[uid] = clamped
        resolvePackagesForUid(uid).forEach { pkg ->
            packageVolumes[pkg] = clamped
        }

        val configs = try {
            audioManager.activePlaybackConfigurations
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to read activePlaybackConfigurations", t)
            return
        }

        for (config in configs) {
            if (getUid(config) == uid) {
                applyVolumeToConfig(config, clamped)
            }
        }
    }

    override fun setPackageVolume(packageName: String?, volume: Float) {
        if (packageName.isNullOrBlank()) return
        val clamped = volume.coerceIn(0f, 1f)
        packageVolumes[packageName] = clamped

        val configs = try {
            audioManager.activePlaybackConfigurations
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to read activePlaybackConfigurations for package", t)
            return
        }

        for (config in configs) {
            val uid = getUid(config)
            if (uid < 0) continue
            val pkgs = resolvePackagesForUid(uid)
            if (packageName in pkgs) {
                uidVolumes[uid] = clamped
                applyVolumeToConfig(config, clamped)
            }
        }
    }

    override fun registerCallback(callback: IVolumeMixerCallback?) {
        if (callback != null) {
            callbacks.register(callback)
        }
    }

    override fun unregisterCallback(callback: IVolumeMixerCallback?) {
        if (callback != null) {
            callbacks.unregister(callback)
        }
    }

    override fun setIgnoreAudioFocus(packageName: String?, ignore: Boolean): Boolean {
        if (packageName.isNullOrBlank() || !PACKAGE_NAME_PATTERN.matcher(packageName).matches()) {
            Log.w(TAG, "Invalid packageName for setIgnoreAudioFocus: $packageName")
            return false
        }
        // "allow" (not "default") is the safe restore: Android 16 evaluates a stored
        // "default" as a denied focus request, so players like YouTube never start.
        val mode = if (ignore) "ignore" else "allow"
        return try {
            val process = ProcessBuilder("cmd", "appops", "set", packageName, "TAKE_AUDIO_FOCUS", mode)
                .redirectErrorStream(true)
                .start()
            val exitCode = process.waitFor()
            if (exitCode != 0) {
                val output = process.inputStream.bufferedReader().use(BufferedReader::readText)
                Log.e(TAG, "appops set returned $exitCode: $output")
                false
            } else {
                Log.d(TAG, "appops set TAKE_AUDIO_FOCUS $mode succeeded for $packageName")
                true
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Error executing appops set for $packageName", t)
            false
        }
    }

    override fun getMasterVolume(): Int {
        return try {
            audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        } catch (t: Throwable) {
            Log.e(TAG, "getMasterVolume failed", t)
            0
        }
    }

    override fun getMasterMaxVolume(): Int {
        return try {
            audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        } catch (t: Throwable) {
            Log.e(TAG, "getMasterMaxVolume failed", t)
            1
        }
    }

    override fun setMasterVolume(index: Int) {
        try {
            val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            audioManager.setStreamVolume(
                AudioManager.STREAM_MUSIC,
                index.coerceIn(0, max),
                0
            )
        } catch (t: Throwable) {
            Log.e(TAG, "setMasterVolume failed", t)
        }
    }

    override fun isAudioFocusIgnored(packageName: String?): Boolean {
        if (packageName.isNullOrBlank() || !PACKAGE_NAME_PATTERN.matcher(packageName).matches()) {
            return false
        }
        return try {
            val process = ProcessBuilder("cmd", "appops", "get", packageName, "TAKE_AUDIO_FOCUS")
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().use(BufferedReader::readText)
            process.waitFor()
            output.contains("ignore", ignoreCase = true)
        } catch (t: Throwable) {
            Log.e(TAG, "Error executing appops get for $packageName", t)
            false
        }
    }

    private fun enforceStoredVolumes(configs: List<AudioPlaybackConfiguration>) {
        for (config in configs) {
            if (!isConfigRelevant(config)) continue
            val uid = getUid(config)
            if (uid < 0) continue

            val pkg = resolvePrimaryPackage(uid)
            val storedVolume = if (pkg != null) {
                val pkgVol = packageVolumes[pkg]
                if (pkgVol != null) {
                    uidVolumes[uid] = pkgVol
                    pkgVol
                } else {
                    uidVolumes[uid]
                }
            } else {
                uidVolumes[uid]
            }

            if (storedVolume != null && (storedVolume < 0.999f)) {
                applyVolumeToConfig(config, storedVolume)
            }
        }
    }

    private fun applyVolumeToConfig(config: AudioPlaybackConfiguration, sliderVolume: Float) {
        // Perceptual quadratic curve (applied in ONE place only) so slider feels natural to human hearing
        val curvedVolume = (sliderVolume * sliderVolume).coerceIn(0f, 1f)
        try {
            val proxy = getPlayerProxyMethod?.invoke(config) ?: return
            val setVolMethod = playerProxySetVolumeMethod ?: proxy.javaClass
                .getDeclaredMethod("setVolume", Float::class.javaPrimitiveType)
                .apply { isAccessible = true }
                .also { playerProxySetVolumeMethod = it }
            setVolMethod.invoke(proxy, curvedVolume)
        } catch (t: Throwable) {
            // PlayerProxy throws IllegalStateException if track was released mid-call
            Log.d(TAG, "applyVolumeToConfig ignored error: ${t.message}")
        }
    }

    private fun buildActiveAudioApps(configs: List<AudioPlaybackConfiguration>): List<ActiveAudioApp> {
        val groupedCounts = LinkedHashMap<Int, Int>()
        for (config in configs) {
            if (!isConfigRelevant(config)) continue
            val uid = getUid(config)
            if (uid < 0) continue
            groupedCounts[uid] = (groupedCounts[uid] ?: 0) + 1
        }

        val apps = ArrayList<ActiveAudioApp>(groupedCounts.size)
        for ((uid, count) in groupedCounts) {
            val packageName = resolvePrimaryPackage(uid) ?: continue
            val appName = resolveAppLabel(packageName)
            apps.add(
                ActiveAudioApp(
                    uid = uid,
                    packageName = packageName,
                    appName = appName,
                    activePlayerCount = count
                )
            )
        }
        apps.sortWith(compareBy({ it.appName.lowercase() }, { it.uid }))
        return apps
    }

    private fun notifyCallbacks(apps: List<ActiveAudioApp>) {
        synchronized(callbackBroadcastLock) {
            val count = callbacks.beginBroadcast()
            try {
                for (i in 0 until count) {
                    try {
                        callbacks.getBroadcastItem(i).onActiveAudioAppsChanged(apps)
                    } catch (t: Throwable) {
                        Log.d(TAG, "Callback broadcast failed for item $i", t)
                    }
                }
            } finally {
                callbacks.finishBroadcast()
            }
        }
    }

    private fun isConfigRelevant(config: AudioPlaybackConfiguration): Boolean {
        val uid = getUid(config)
        if (uid < 10000) return false

        val pkg = resolvePrimaryPackage(uid) ?: return false
        if (EXCLUDED_SYSTEM_PACKAGES.contains(pkg)) {
            return false
        }

        val state = getPlayerState(config)
        // If state could be determined, only allow started/active (1) or paused (2)
        // Discard released (0), stopped (4), and idle (3)
        if (state != PLAYER_STATE_UNKNOWN && state != PLAYER_STATE_STARTED && state != PLAYER_STATE_PAUSED) {
            return false
        }
        return true
    }

    private fun getUid(config: AudioPlaybackConfiguration): Int {
        return try {
            getClientUidMethod?.invoke(config) as? Int ?: -1
        } catch (_: Throwable) {
            -1
        }
    }

    private fun getPlayerState(config: AudioPlaybackConfiguration): Int {
        val method = getPlayerStateMethod ?: return PLAYER_STATE_UNKNOWN
        return try {
            method.invoke(config) as? Int ?: PLAYER_STATE_UNKNOWN
        } catch (_: Throwable) {
            PLAYER_STATE_UNKNOWN
        }
    }

    private fun resolvePrimaryPackage(uid: Int): String? {
        uidPackageCache[uid]?.let { return it }
        val pkg = resolvePackagesForUid(uid).firstOrNull() ?: return null
        uidPackageCache[uid] = pkg
        return pkg
    }

    private fun resolvePackagesForUid(uid: Int): Array<String> {
        return try {
            packageManager.getPackagesForUid(uid) ?: emptyArray()
        } catch (_: Throwable) {
            emptyArray()
        }
    }

    private fun resolveAppLabel(packageName: String): String {
        packageLabelCache[packageName]?.let { return it }
        val label = try {
            val info = packageManager.getApplicationInfo(packageName, 0)
            packageManager.getApplicationLabel(info).toString()
        } catch (_: Throwable) {
            packageName
        }
        packageLabelCache[packageName] = label
        return label
    }

    companion object {
        private const val TAG = "VolumeUserService"
        private const val PLAYER_STATE_UNKNOWN = -1
        private const val PLAYER_STATE_RELEASED = 0
        private const val PLAYER_STATE_STARTED = 1
        private const val PLAYER_STATE_PAUSED = 2
        private const val PLAYER_STATE_IDLE = 3
        private const val PLAYER_STATE_STOPPED = 4
        private val PACKAGE_NAME_PATTERN = Pattern.compile("^[a-zA-Z0-9_.]+$")

        private val EXCLUDED_SYSTEM_PACKAGES = setOf(
            "com.android.systemui",
            "com.android.keychain",
            "android",
            "com.android.providers.settings",
            "com.android.server.telecom",
            "com.android.settings"
        )
    }
}
