package com.mahirxspencer.pixelvolumemixer

import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.content.ComponentCallbacks
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.graphics.PixelFormat
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.mahirxspencer.pixelvolumemixer.ui.theme.PixelVolumeMixerTheme
import kotlin.math.roundToInt

// Collapsed edge handle: a 12dp visible pill inside a 48dp touch window. The 36dp beside
// the pill is an invisible grab strip, so a drag can start well inside the screen edge.
private const val COLLAPSED_PILL_WIDTH_DP = 12
private const val COLLAPSED_TOUCH_WIDTH_DP = 48

/**
 * Two-state WindowManager overlay:
 *
 *  - Collapsed: a slim Material You pill docked to the right edge. Vertically draggable, tap to open.
 *  - Expanded: a compact quick-mixer card with master media volume + now-playing app sliders.
 *
 * The window is always [WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE] and uses
 * [WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH] so the app underneath (Chrome/YouTube)
 * stays RESUMED and never receives an Activity pause. Outside taps only collapse the card.
 */
class OverlayController(private val context: Context) {

    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mixerManager = VolumeMixerManager.getInstance(context)

    private val expanded = mutableStateOf(false)
    private var rootView: FrameLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var viewTreeOwner: OverlayViewTreeOwner? = null
    private var savedHandleY = 0

    @Volatile
    private var enabledByUser = false

    private val appOpsManager =
        context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager

    // App-op callbacks can arrive on a binder thread; WindowManager calls must run on main.
    private val mainHandler = Handler(Looper.getMainLooper())

    // Re-read density on every use: rotation or a display-size change must not leave stale dp math.
    private val density: Float
        get() = context.resources.displayMetrics.density

    /**
     * Android has no broadcast for SYSTEM_ALERT_WINDOW, so watch the app-op that backs it. The
     * permission can be revoked from Settings while the pill is already on screen.
     */
    private val overlayOpListener = object : AppOpsManager.OnOpChangedListener {
        override fun onOpChanged(op: String?, packageName: String?) {
            Log.d(TAG, "Overlay permission changed ($op/$packageName)")
            mainHandler.post { applyEnabledState() }
        }
    }

    /** Rotation / display-size changes do not reposition an existing WindowManager window. */
    private val configurationCallbacks = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) {
            relayout()
        }

        override fun onLowMemory() = Unit
    }

    init {
        startWatchingOverlayPermission()
    }

    /**
     * Single entry point for the host service: remembers the user's preference and reconciles the
     * window against both the preference and the current overlay permission.
     */
    fun setEnabled(enabled: Boolean) {
        enabledByUser = enabled
        applyEnabledState()
    }

    private fun applyEnabledState() {
        if (enabledByUser && Settings.canDrawOverlays(context)) {
            show()
        } else {
            hide()
        }
    }

    @Suppress("DEPRECATION")
    private fun startWatchingOverlayPermission() {
        try {
            appOpsManager.startWatchingMode(
                AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW,
                context.packageName,
                overlayOpListener
            )
        } catch (t: Throwable) {
            Log.d(TAG, "Could not watch overlay permission: ${t.message}")
        }
    }

    private fun stopWatchingOverlayPermission() {
        try {
            appOpsManager.stopWatchingMode(overlayOpListener)
        } catch (_: Throwable) {
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    fun show() {
        if (rootView != null) return
        if (!Settings.canDrawOverlays(context)) {
            Log.w(TAG, "Overlay requested without SYSTEM_ALERT_WINDOW permission")
            return
        }

        val owner = OverlayViewTreeOwner().also { it.onCreate() }
        val composeView = ComposeView(context).apply {
            setViewTreeLifecycleOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            setContent {
                CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                    PixelVolumeMixerTheme {
                        OverlayContent(
                            expanded = expanded.value,
                            mixerManager = mixerManager,
                            onExpand = ::expand,
                            onCollapse = ::collapse,
                            onDragHandle = ::dragHandleBy,
                            onOpenAllApps = ::openMainActivity
                        )
                    }
                }
            }
        }

        val root = FrameLayout(context).apply {
            // This window has no Activity, so nothing above it supplies view-tree owners. Compose
            // resolves its recomposer through the window's root view and throws
            // "ViewTreeLifecycleOwner not found" if the owner is only on the ComposeView, so tag
            // both the root and the ComposeView.
            setViewTreeLifecycleOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            addView(
                composeView,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
            setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                    // A touch landed on Chrome/whatever is underneath. Chrome already got it;
                    // we only fold the card back into the edge pill.
                    if (expanded.value) collapse()
                    true
                } else {
                    false
                }
            }
        }

        val params = buildCollapsedParams()
        try {
            windowManager.addView(root, params)
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to add overlay window", t)
            owner.onDestroy()
            return
        }

        rootView = root
        layoutParams = params
        viewTreeOwner = owner
        try {
            context.registerComponentCallbacks(configurationCallbacks)
        } catch (_: Throwable) {
        }
        owner.onStart()
        owner.onResume()
        mixerManager.refreshMasterVolume()
    }

    fun hide() {
        val root = rootView ?: return
        rootView = null
        layoutParams = null
        expanded.value = false

        try {
            windowManager.removeView(root)
        } catch (t: Throwable) {
            Log.d(TAG, "removeView ignored: ${t.message}")
        }

        viewTreeOwner?.onDestroy()
        try {
            context.unregisterComponentCallbacks(configurationCallbacks)
        } catch (_: Throwable) {
        }
        viewTreeOwner = null
    }

    fun destroy() {
        hide()
        stopWatchingOverlayPermission()
    }

    private fun expand() {
        if (expanded.value) return
        // The permission can be revoked from Settings while the pill is already on screen.
        if (!Settings.canDrawOverlays(context)) {
            Log.w(TAG, "Overlay permission revoked; hiding edge pill")
            hide()
            return
        }
        val root = rootView ?: return
        val params = layoutParams ?: return

        expanded.value = true
        savedHandleY = params.y

        mixerManager.refreshActiveApps()
        mixerManager.refreshMasterVolume()

        params.width = expandedWidth()
        params.height = WindowManager.LayoutParams.WRAP_CONTENT
        params.x = dp(EDGE_MARGIN_DP)
        params.y = params.y.coerceIn(minHandleY(), maxExpandedY())
        updateWindow(root, params)
    }

    private fun collapse() {
        if (!expanded.value) return
        val root = rootView ?: return
        val params = layoutParams ?: return

        expanded.value = false
        params.width = dp(COLLAPSED_TOUCH_WIDTH_DP)
        params.height = dp(COLLAPSED_HEIGHT_DP)
        params.x = 0
        params.y = clampHandleY(savedHandleY, params.height)
        updateWindow(root, params)
    }

    private fun dragHandleBy(deltaY: Float) {
        if (expanded.value) return
        val root = rootView ?: return
        val params = layoutParams ?: return

        val newY = (params.y + deltaY)
            .coerceIn(minHandleY().toFloat(), maxHandleY(params.height).toFloat())
        params.y = newY.roundToInt()
        savedHandleY = params.y
        updateWindow(root, params)
    }

    /**
     * Re-applies geometry after a configuration change. A window keeps the pixel position it was
     * given, so a pill docked on the right edge in portrait can land off-screen in landscape.
     */
    private fun relayout() {
        val root = rootView ?: return
        val params = layoutParams ?: return

        if (expanded.value) {
            params.width = expandedWidth()
            params.x = dp(EDGE_MARGIN_DP)
            params.y = params.y.coerceIn(minHandleY(), maxExpandedY())
        } else {
            params.width = dp(COLLAPSED_TOUCH_WIDTH_DP)
            params.height = dp(COLLAPSED_HEIGHT_DP)
            params.x = 0
            params.y = clampHandleY(savedHandleY, params.height)
            savedHandleY = params.y
        }
        updateWindow(root, params)
    }

    private fun expandedWidth(): Int =
        minOf(dp(EXPANDED_WIDTH_DP), screenWidth() - dp(16))

    private fun maxExpandedY(): Int =
        (screenHeight() - bottomInset() - dp(EXPANDED_MAX_HEIGHT_DP) - dp(8))
            .coerceAtLeast(minHandleY())

    private fun updateWindow(root: FrameLayout, params: WindowManager.LayoutParams) {
        try {
            windowManager.updateViewLayout(root, params)
        } catch (t: Throwable) {
            Log.d(TAG, "updateViewLayout ignored: ${t.message}")
        }
    }

    private fun buildCollapsedParams(): WindowManager.LayoutParams {
        val height = dp(COLLAPSED_HEIGHT_DP)
        val minY = minHandleY()
        val initialY = if (savedHandleY in minY..maxHandleY(height)) {
            savedHandleY
        } else {
            (screenHeight() * 0.32f).roundToInt().coerceIn(minY, maxHandleY(height))
        }
        savedHandleY = initialY

        return WindowManager.LayoutParams(
            dp(COLLAPSED_TOUCH_WIDTH_DP),
            height,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 0
            y = initialY
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    private fun clampHandleY(y: Int, height: Int): Int {
        return y.coerceIn(minHandleY(), maxHandleY(height))
    }

    private fun minHandleY(): Int = topInset() + dp(4)

    private fun maxHandleY(height: Int): Int {
        return (screenHeight() - bottomInset() - height - dp(4))
            .coerceAtLeast(minHandleY())
    }

    private fun topInset(): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return windowManager.currentWindowMetrics.windowInsets
                .getInsets(WindowInsets.Type.statusBars()).top
        }
        return dp(24)
    }

    private fun bottomInset(): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return windowManager.currentWindowMetrics.windowInsets
                .getInsets(WindowInsets.Type.navigationBars()).bottom
        }
        return dp(24)
    }

    private fun openMainActivity() {
        collapse()
        try {
            val intent = Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            context.startActivity(intent)
        } catch (t: Throwable) {
            Log.e(TAG, "Could not open MainActivity from overlay", t)
        }
    }

    private fun screenHeight(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            windowManager.currentWindowMetrics.bounds.height()
        } else {
            @Suppress("DEPRECATION")
            context.resources.displayMetrics.heightPixels
        }
    }

    private fun screenWidth(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            windowManager.currentWindowMetrics.bounds.width()
        } else {
            @Suppress("DEPRECATION")
            context.resources.displayMetrics.widthPixels
        }
    }

    private fun dp(value: Int): Int = (value * density).roundToInt()

    private class OverlayViewTreeOwner : LifecycleOwner, SavedStateRegistryOwner {
        private val lifecycleRegistry = LifecycleRegistry(this)
        private val savedStateController = SavedStateRegistryController.create(this)

        override val lifecycle: Lifecycle get() = lifecycleRegistry
        override val savedStateRegistry: SavedStateRegistry
            get() = savedStateController.savedStateRegistry

        fun onCreate() {
            savedStateController.performRestore(null)
            lifecycleRegistry.currentState = Lifecycle.State.CREATED
        }

        fun onStart() {
            lifecycleRegistry.currentState = Lifecycle.State.STARTED
        }

        fun onResume() {
            lifecycleRegistry.currentState = Lifecycle.State.RESUMED
        }

        fun onDestroy() {
            lifecycleRegistry.currentState = Lifecycle.State.DESTROYED
        }
    }

    companion object {
        private const val TAG = "OverlayController"

        private const val COLLAPSED_HEIGHT_DP = 64
        private const val EXPANDED_WIDTH_DP = 330
        private const val EXPANDED_MAX_HEIGHT_DP = 480
        private const val EDGE_MARGIN_DP = 8
    }
}

@Composable
private fun OverlayContent(
    expanded: Boolean,
    mixerManager: VolumeMixerManager,
    onExpand: () -> Unit,
    onCollapse: () -> Unit,
    onDragHandle: (Float) -> Unit,
    onOpenAllApps: () -> Unit
) {
    if (!expanded) {
        CollapsedEdgeHandle(onExpand = onExpand, onDragHandle = onDragHandle)
        return
    }

    val nowPlaying by mixerManager.nowPlayingApps.collectAsStateWithLifecycle()
    val masterVolume by mixerManager.masterVolume.collectAsStateWithLifecycle()
    val masterAvailable by mixerManager.isMasterVolumeAvailable.collectAsStateWithLifecycle()
    val masterMax by mixerManager.masterMaxVolume.collectAsStateWithLifecycle()
    val maxVolume = masterMax.coerceAtLeast(1)

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(4.dp),
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 6.dp,
        shadowElevation = 12.dp
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Quick Mixer",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = if (nowPlaying.isEmpty()) {
                            "No active streams"
                        } else {
                            "${nowPlaying.size} active app${if (nowPlaying.size == 1) "" else "s"}"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(onClick = onCollapse, modifier = Modifier.size(32.dp)) {
                    Icon(
                        painter = painterResource(R.drawable.ic_close),
                        contentDescription = "Collapse quick mixer",
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_volume_up),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Master Media",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = "${(masterVolume * 100f / maxVolume).roundToInt()}%",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Bold
                )
            }

            Slider(
                value = masterVolume.toFloat().coerceIn(0f, maxVolume.toFloat()),
                onValueChange = { mixerManager.setMasterVolume(it.roundToInt()) },
                valueRange = 0f..maxVolume.toFloat(),
                enabled = masterAvailable,
                modifier = Modifier.fillMaxWidth()
            )

            if (!masterAvailable) {
                Text(
                    text = "Waiting for the mixer service…",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            if (nowPlaying.isEmpty()) {
                Text(
                    text = "Play audio in any app and its slider will appear here.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 6.dp)
                )
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 200.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    nowPlaying.forEach { app ->
                        OverlayAppRow(
                            app = app,
                            onVolumeChange = { volume ->
                                mixerManager.setAppVolume(app.packageName, app.uid, volume)
                            },
                            onToggleMute = {
                                mixerManager.toggleMute(app.packageName, app.uid)
                            }
                        )
                    }
                }
            }

            FilledTonalButton(
                onClick = onOpenAllApps,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_tune),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text("All Apps")
            }
        }
    }
}

@Composable
private fun OverlayAppRow(
    app: AppVolumeItem,
    onVolumeChange: (Float) -> Unit,
    onToggleMute: () -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = app.appName,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = if (app.isMuted) {
                    "Muted"
                } else {
                    "${(app.sliderValue * 100f).roundToInt()}%"
                },
                style = MaterialTheme.typography.labelSmall,
                color = if (app.isMuted) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
            IconButton(onClick = onToggleMute, modifier = Modifier.size(28.dp)) {
                Icon(
                    painter = painterResource(
                        if (app.isMuted) R.drawable.ic_volume_off else R.drawable.ic_volume_up
                    ),
                    contentDescription = if (app.isMuted) {
                        "Unmute ${app.appName}"
                    } else {
                        "Mute ${app.appName}"
                    },
                    tint = if (app.isMuted) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                    modifier = Modifier.size(16.dp)
                )
            }
        }
        Slider(
            value = if (app.isMuted) 0f else app.sliderValue,
            onValueChange = onVolumeChange,
            valueRange = 0f..1f,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun CollapsedEdgeHandle(
    onExpand: () -> Unit,
    onDragHandle: (Float) -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                detectTapGestures(onTap = { onExpand() })
            }
            .pointerInput(Unit) {
                detectDragGestures(
                    onDrag = { change, dragAmount ->
                        change.consume()
                        onDragHandle(dragAmount.y)
                    }
                )
            },
        contentAlignment = Alignment.CenterEnd
    ) {
        Box(
            modifier = Modifier
                .width(COLLAPSED_PILL_WIDTH_DP.dp)
                .height(64.dp)
                .background(
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.72f),
                    shape = RoundedCornerShape(topStart = 8.dp, bottomStart = 8.dp)
                ),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .width(2.dp)
                    .height(28.dp)
                    .background(
                        color = MaterialTheme.colorScheme.onPrimary.copy(alpha = 0.85f),
                        shape = RoundedCornerShape(1.dp)
                    )
            )
        }
    }
}
