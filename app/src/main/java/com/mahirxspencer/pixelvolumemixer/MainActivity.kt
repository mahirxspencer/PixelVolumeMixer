package com.mahirxspencer.pixelvolumemixer

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconToggleButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mahirxspencer.pixelvolumemixer.ui.theme.PixelVolumeMixerTheme
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    private val viewModel: VolumeMixerViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            PixelVolumeMixerTheme {
                val uiState by viewModel.uiState.collectAsStateWithLifecycle()
                VolumeMixerScreen(
                    uiState = uiState,
                    onRequestPermissionOrRebind = viewModel::requestPermissionOrRebind,
                    onRefresh = viewModel::refreshActiveApps,
                    onSetAppVolume = viewModel::setAppVolume,
                    onToggleMute = viewModel::toggleMute,
                    onSetAllowOverlap = viewModel::setAllowOverlap,
                    onAddAppToSaved = viewModel::addAppToSaved,
                    onRemoveSavedApp = viewModel::removeSavedApp,
                    onToggleBackgroundService = viewModel::setBackgroundServiceEnabled,
                    onToggleFloatingOverlay = viewModel::setFloatingOverlayEnabled
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VolumeMixerScreen(
    uiState: VolumeMixerUiState,
    onRequestPermissionOrRebind: () -> Unit,
    onRefresh: () -> Unit,
    onSetAppVolume: (packageName: String, uid: Int?, volume: Float) -> Unit,
    onToggleMute: (packageName: String, uid: Int?) -> Unit,
    onSetAllowOverlap: (packageName: String, allow: Boolean) -> Unit,
    onAddAppToSaved: (packageName: String, initialVolume: Float) -> Unit,
    onRemoveSavedApp: (packageName: String) -> Unit,
    onToggleBackgroundService: (Boolean) -> Unit,
    onToggleFloatingOverlay: (Boolean) -> Unit
) {
    val context = LocalContext.current
    var showAppPicker by remember { mutableStateOf(false) }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            onToggleBackgroundService(true)
        }
    }

    val handleToggleBackgroundService: (Boolean) -> Unit = { enabled ->
        if (enabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val hasPermission = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasPermission) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                onToggleBackgroundService(true)
            }
        } else {
            onToggleBackgroundService(enabled)
        }
    }

    val overlayPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        if (Settings.canDrawOverlays(context)) {
            onToggleFloatingOverlay(true)
        }
    }

    val handleToggleFloatingOverlay: (Boolean) -> Unit = { enabled ->
        when {
            !enabled -> onToggleFloatingOverlay(false)
            Settings.canDrawOverlays(context) -> onToggleFloatingOverlay(true)
            else -> {
                // Send the user straight to this app's "Display over other apps" screen.
                val permissionIntent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    "package:${context.packageName}".toUri()
                )
                try {
                    overlayPermissionLauncher.launch(permissionIntent)
                } catch (_: Throwable) {
                    try {
                        overlayPermissionLauncher.launch(
                            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
                        )
                    } catch (_: Throwable) {
                        // Device has no overlay settings screen; leave the toggle off.
                    }
                }
            }
        }
    }

    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                title = {
                    Text(
                        text = "Pixel Volume Mixer",
                        fontWeight = FontWeight.SemiBold
                    )
                },
                actions = {
                    if (uiState.shizukuStatus == ShizukuConnectionStatus.CONNECTED) {
                        IconButton(onClick = onRefresh) {
                            Icon(
                                painter = painterResource(R.drawable.ic_refresh),
                                contentDescription = "Refresh active audio apps"
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        },
        floatingActionButton = {
            // Show the FAB only when connected and the user already has saved apps
            // (when savedAppVolumes is empty, the empty card's button handles the action)
            if (uiState.shizukuStatus == ShizukuConnectionStatus.CONNECTED && uiState.savedAppVolumes.isNotEmpty()) {
                ExtendedFloatingActionButton(
                    onClick = { showAppPicker = true },
                    icon = {
                        Icon(
                            painter = painterResource(R.drawable.ic_add),
                            contentDescription = null
                        )
                    },
                    text = { Text("Add App") }
                )
            }
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            item(key = "status_banner") {
                ShizukuStatusCard(
                    status = uiState.shizukuStatus,
                    apiVersion = uiState.shizukuApiVersion,
                    activeCount = uiState.nowPlayingApps.size,
                    errorMessage = uiState.errorMessage,
                    onActionClick = onRequestPermissionOrRebind
                )
            }

            // The overlay needs the overlay permission plus the foreground service, not a live
            // Shizuku connection, so this card stays reachable while Shizuku is off.
            item(key = "floating_overlay_toggle") {
                FloatingOverlayCard(
                    isEnabled = uiState.isFloatingOverlayEnabled,
                    hasPermission = Settings.canDrawOverlays(context),
                    mixerConnected = uiState.shizukuStatus == ShizukuConnectionStatus.CONNECTED,
                    onToggle = handleToggleFloatingOverlay
                )
            }

            if (uiState.shizukuStatus == ShizukuConnectionStatus.CONNECTED) {
                item(key = "background_service_toggle") {
                    BackgroundServiceCard(
                        isEnabled = uiState.isBackgroundServiceEnabled,
                        onToggle = handleToggleBackgroundService
                    )
                }

                // Section 1: NOW PLAYING
                item(key = "header_now_playing") {
                    SectionHeader(
                        title = "Now Playing",
                        count = uiState.nowPlayingApps.size,
                        badgeColor = MaterialTheme.colorScheme.primaryContainer,
                        badgeTextColor = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }

                if (uiState.nowPlayingApps.isEmpty()) {
                    item(key = "empty_now_playing") {
                        EmptyNowPlayingCard(onRefresh = onRefresh)
                    }
                } else {
                    items(
                        items = uiState.nowPlayingApps,
                        key = { "playing_${it.uid}" }
                    ) { app ->
                        val isSaved = uiState.savedPackageNames.contains(app.packageName)
                        NowPlayingAppCard(
                            app = app,
                            isSaved = isSaved,
                            onVolumeChange = { volume ->
                                onSetAppVolume(app.packageName, app.uid, volume)
                            },
                            onToggleMute = {
                                onToggleMute(app.packageName, app.uid)
                            },
                            onSaveApp = {
                                onAddAppToSaved(app.packageName, app.sliderValue)
                            }
                        )
                    }
                }

                // Section 2: SAVED APP VOLUMES
                item(key = "header_saved_apps") {
                    SectionHeader(
                        title = "Saved App Volumes",
                        count = uiState.savedAppVolumes.size,
                        badgeColor = MaterialTheme.colorScheme.secondaryContainer,
                        badgeTextColor = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                }

                if (uiState.savedAppVolumes.isEmpty()) {
                    item(key = "empty_saved_apps") {
                        EmptySavedAppsCard(onAddClick = { showAppPicker = true })
                    }
                } else {
                    items(
                        items = uiState.savedAppVolumes,
                        key = { "saved_${it.packageName}" }
                    ) { app ->
                        SavedAppVolumeCard(
                            app = app,
                            onVolumeChange = { volume ->
                                onSetAppVolume(app.packageName, app.activeUid, volume)
                            },
                            onToggleMute = {
                                onToggleMute(app.packageName, app.activeUid)
                            },
                            onToggleOverlap = { allow ->
                                onSetAllowOverlap(app.packageName, allow)
                            },
                            onRemove = {
                                onRemoveSavedApp(app.packageName)
                            }
                        )
                    }
                }

                // Extra padding at bottom so FAB doesn't obscure content
                item(key = "bottom_spacer") {
                    Spacer(modifier = Modifier.height(72.dp))
                }
            }
        }
    }

    if (showAppPicker) {
        AppPickerDialog(
            launchableApps = uiState.launchableApps,
            savedPackageNames = uiState.savedPackageNames,
            onAppSelected = { app ->
                onAddAppToSaved(app.packageName, 1.0f)
            },
            onDismiss = { showAppPicker = false }
        )
    }
}

@Composable
private fun SectionHeader(
    title: String,
    count: Int,
    badgeColor: androidx.compose.ui.graphics.Color,
    badgeTextColor: androidx.compose.ui.graphics.Color
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface
        )
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = badgeColor
        ) {
            Text(
                text = "$count",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                color = badgeTextColor,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
            )
        }
    }
}

@Composable
private fun NowPlayingAppCard(
    app: AppVolumeItem,
    isSaved: Boolean,
    onVolumeChange: (Float) -> Unit,
    onToggleMute: () -> Unit,
    onSaveApp: () -> Unit
) {
    val iconBitmap = rememberAppIcon(app.packageName)
    val effectivePercent = if (app.isMuted) 0 else (app.sliderValue * 100f).roundToInt()

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                AppIconBox(iconBitmap = iconBitmap)

                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = app.appName,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (app.activePlayerCount > 1) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.secondaryContainer
                            ) {
                                Text(
                                    text = "${app.activePlayerCount} players",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }
                    Text(
                        text = app.packageName,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                if (!isSaved) {
                    FilledTonalButton(
                        onClick = onSaveApp,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_push_pin),
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Save", style = MaterialTheme.typography.labelSmall)
                    }
                }

                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = if (app.isMuted) {
                        MaterialTheme.colorScheme.errorContainer
                    } else {
                        MaterialTheme.colorScheme.primaryContainer
                    }
                ) {
                    Text(
                        text = if (app.isMuted) "Muted" else "$effectivePercent%",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = if (app.isMuted) {
                            MaterialTheme.colorScheme.onErrorContainer
                        } else {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        },
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FilledTonalIconToggleButton(
                    checked = app.isMuted,
                    onCheckedChange = { onToggleMute() }
                ) {
                    Icon(
                        painter = painterResource(
                            if (app.isMuted) R.drawable.ic_volume_off else R.drawable.ic_volume_up
                        ),
                        contentDescription = if (app.isMuted) "Unmute ${app.appName}" else "Mute ${app.appName}"
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

                Slider(
                    value = if (app.isMuted) 0f else app.sliderValue,
                    onValueChange = onVolumeChange,
                    valueRange = 0f..1f,
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun SavedAppVolumeCard(
    app: SavedAppVolumeItem,
    onVolumeChange: (Float) -> Unit,
    onToggleMute: () -> Unit,
    onToggleOverlap: (Boolean) -> Unit,
    onRemove: () -> Unit
) {
    val iconBitmap = rememberAppIcon(app.packageName)
    val effectivePercent = if (app.isMuted) 0 else (app.sliderValue * 100f).roundToInt()

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Header Row: Icon, App Name/Status, Percentage, Delete
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                AppIconBox(iconBitmap = iconBitmap)

                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = app.appName,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        if (app.isCurrentlyPlaying) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.primaryContainer
                            ) {
                                Text(
                                    text = "Playing",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }
                    Text(
                        text = app.packageName,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = if (app.isMuted) {
                        MaterialTheme.colorScheme.errorContainer
                    } else {
                        MaterialTheme.colorScheme.primaryContainer
                    }
                ) {
                    Text(
                        text = if (app.isMuted) "Muted" else "$effectivePercent%",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = if (app.isMuted) {
                            MaterialTheme.colorScheme.onErrorContainer
                        } else {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        },
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }

                IconButton(
                    onClick = onRemove,
                    modifier = Modifier.size(36.dp)
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_delete),
                        contentDescription = "Remove saved app",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            // Slider Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FilledTonalIconToggleButton(
                    checked = app.isMuted,
                    onCheckedChange = { onToggleMute() }
                ) {
                    Icon(
                        painter = painterResource(
                            if (app.isMuted) R.drawable.ic_volume_off else R.drawable.ic_volume_up
                        ),
                        contentDescription = if (app.isMuted) "Unmute ${app.appName}" else "Mute ${app.appName}"
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

                Slider(
                    value = if (app.isMuted) 0f else app.sliderValue,
                    onValueChange = onVolumeChange,
                    valueRange = 0f..1f,
                    modifier = Modifier.weight(1f)
                )
            }

            // Audio Focus Overlap / Mixing Row
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Allow Overlap / Mixing",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "Stops this app from pausing other audio. Apps that need audio focus, such as YouTube, can stop playing: turn this off for those.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = app.allowOverlap,
                        onCheckedChange = onToggleOverlap
                    )
                }
            }
        }
    }
}

@Composable
private fun AppIconBox(iconBitmap: ImageBitmap?) {
    if (iconBitmap != null) {
        Image(
            bitmap = iconBitmap,
            contentDescription = null,
            modifier = Modifier
                .size(44.dp)
                .clip(RoundedCornerShape(12.dp))
        )
    } else {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(MaterialTheme.colorScheme.secondaryContainer),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_music_note),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSecondaryContainer
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AppPickerDialog(
    launchableApps: List<InstalledAppInfo>,
    savedPackageNames: Set<String>,
    onAppSelected: (InstalledAppInfo) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var searchQuery by remember { mutableStateOf("") }

    val filteredApps = remember(launchableApps, searchQuery) {
        if (searchQuery.isBlank()) {
            launchableApps
        } else {
            launchableApps.filter {
                it.appName.contains(searchQuery, ignoreCase = true) ||
                    it.packageName.contains(searchQuery, ignoreCase = true)
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Add App to Volume Mixer",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
                IconButton(onClick = onDismiss) {
                    Icon(
                        painter = painterResource(R.drawable.ic_close),
                        contentDescription = "Close"
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("Search installed apps…") },
                leadingIcon = {
                    Icon(
                        painter = painterResource(R.drawable.ic_search),
                        contentDescription = null
                    )
                },
                singleLine = true,
                shape = RoundedCornerShape(16.dp)
            )

            Spacer(modifier = Modifier.height(12.dp))

            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(420.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                items(
                    items = filteredApps,
                    key = { it.packageName }
                ) { app ->
                    val isAlreadyAdded = savedPackageNames.contains(app.packageName)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable(enabled = !isAlreadyAdded) {
                                onAppSelected(app)
                                onDismiss()
                            }
                            .padding(horizontal = 8.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        val iconBitmap = rememberAppIcon(app.packageName)
                        AppIconBox(iconBitmap = iconBitmap)

                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = app.appName,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = app.packageName,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        if (isAlreadyAdded) {
                            Text(
                                text = "Added",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.SemiBold
                            )
                        } else {
                            TextButton(
                                onClick = {
                                    onAppSelected(app)
                                    onDismiss()
                                }
                            ) {
                                Text("Add")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyNowPlayingCard(onRefresh: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "No Audio Playing",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = "Audio players will automatically show up here as soon as they output sound.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(2.dp))
            FilledTonalButton(onClick = onRefresh) {
                Text("Refresh")
            }
        }
    }
}

@Composable
private fun EmptySavedAppsCard(onAddClick: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "No Saved Apps Yet",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = "Tap '+ Add App' or 'Save' on an active player to pin persistent volume levels and toggle audio overlap mixing.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(4.dp))
            Button(onClick = onAddClick) {
                Icon(
                    painter = painterResource(R.drawable.ic_add),
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text("Add Your First App")
            }
        }
    }
}

@Composable
private fun BackgroundServiceCard(
    isEnabled: Boolean,
    onToggle: (Boolean) -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(
                        if (isEnabled) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHighest
                        }
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_tune),
                    contentDescription = null,
                    tint = if (isEnabled) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.size(20.dp)
                )
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Background Mixer Service",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = if (isEnabled) {
                        "Enforcing volume levels in background and track changes"
                    } else {
                        "Disabled • Sliders only active when app is open"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Switch(
                checked = isEnabled,
                onCheckedChange = onToggle
            )
        }
    }
}

@Composable
private fun FloatingOverlayCard(
    isEnabled: Boolean,
    hasPermission: Boolean,
    mixerConnected: Boolean,
    onToggle: (Boolean) -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .background(
                        if (isEnabled) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHighest
                        }
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_tune),
                    contentDescription = null,
                    tint = if (isEnabled) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.size(20.dp)
                )
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Floating Edge Overlay",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = when {
                        !isEnabled && !hasPermission -> "Needs \"Display over other apps\" permission"
                        !isEnabled -> "Quick mixer over Chrome without pausing video"
                        !hasPermission -> "Enabled • grant \"Display over other apps\" to show it"
                        !mixerConnected -> "Enabled • pill appears once Shizuku connects"
                        else -> "Edge pill active • tap it for the quick mixer"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Switch(
                checked = isEnabled,
                onCheckedChange = onToggle
            )
        }
    }
}

@Composable
private fun ShizukuStatusCard(
    status: ShizukuConnectionStatus,
    apiVersion: Int?,
    activeCount: Int,
    errorMessage: String?,
    onActionClick: () -> Unit
) {
    val isConnected = status == ShizukuConnectionStatus.CONNECTED
    val isBusy = status == ShizukuConnectionStatus.BINDING
    val isWarning = !isConnected && !isBusy

    val containerColor by animateColorAsState(
        targetValue = when {
            isConnected -> MaterialTheme.colorScheme.primaryContainer
            isBusy -> MaterialTheme.colorScheme.secondaryContainer
            else -> MaterialTheme.colorScheme.errorContainer
        },
        label = "status_container"
    )
    val contentColor by animateColorAsState(
        targetValue = when {
            isConnected -> MaterialTheme.colorScheme.onPrimaryContainer
            isBusy -> MaterialTheme.colorScheme.onSecondaryContainer
            else -> MaterialTheme.colorScheme.onErrorContainer
        },
        label = "status_content"
    )

    val title = when (status) {
        ShizukuConnectionStatus.WAITING_FOR_SHIZUKU -> "Waiting for Shizuku"
        ShizukuConnectionStatus.SHIZUKU_OUTDATED -> "Shizuku Update Required"
        ShizukuConnectionStatus.PERMISSION_REQUIRED -> "Shizuku Permission Needed"
        ShizukuConnectionStatus.PERMISSION_DENIED -> "Shizuku Permission Denied"
        ShizukuConnectionStatus.BINDING -> "Connecting Mixer Service…"
        ShizukuConnectionStatus.CONNECTED -> "Shizuku Connected"
        ShizukuConnectionStatus.DISCONNECTED -> "Mixer Service Disconnected"
    }

    val subtitle = when (status) {
        ShizukuConnectionStatus.WAITING_FOR_SHIZUKU ->
            errorMessage ?: "Start the Shizuku service on your device to enable per-app volume control."
        ShizukuConnectionStatus.SHIZUKU_OUTDATED ->
            errorMessage ?: "Please update Shizuku to v11 or newer."
        ShizukuConnectionStatus.PERMISSION_REQUIRED ->
            "Grant Shizuku access so PixelVolumeMixer can inspect and scale active audio streams."
        ShizukuConnectionStatus.PERMISSION_DENIED ->
            "Permission was denied. Tap below to grant Shizuku access."
        ShizukuConnectionStatus.BINDING ->
            "Starting privileged AudioManager UserService…"
        ShizukuConnectionStatus.CONNECTED -> {
            val apiText = apiVersion?.let { "Shizuku API v$it" } ?: "UserService active"
            val streamText = if (activeCount == 1) "1 active app" else "$activeCount active apps"
            "$apiText • $streamText"
        }
        ShizukuConnectionStatus.DISCONNECTED ->
            errorMessage ?: "The Shizuku UserService stopped. Tap Rebind to reconnect."
    }

    val buttonText = when (status) {
        ShizukuConnectionStatus.PERMISSION_REQUIRED,
        ShizukuConnectionStatus.PERMISSION_DENIED -> "Grant Permission"
        ShizukuConnectionStatus.WAITING_FOR_SHIZUKU -> "Retry"
        ShizukuConnectionStatus.DISCONNECTED -> "Rebind"
        else -> null
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(
            containerColor = containerColor,
            contentColor = contentColor
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (isBusy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(24.dp),
                        strokeWidth = 2.5.dp,
                        color = contentColor
                    )
                } else {
                    Icon(
                        painter = painterResource(
                            if (isConnected) R.drawable.ic_check_circle else R.drawable.ic_warning
                        ),
                        contentDescription = null,
                        tint = contentColor,
                        modifier = Modifier.size(24.dp)
                    )
                }

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = contentColor.copy(alpha = 0.85f)
                    )
                }

                if (isConnected) {
                    FilledTonalButton(onClick = onActionClick) {
                        Text("Rebind")
                    }
                }
            }

            if (isWarning && buttonText != null) {
                Button(
                    onClick = onActionClick,
                    modifier = Modifier.align(Alignment.End)
                ) {
                    Text(buttonText)
                }
            }
        }
    }
}

@Composable
private fun rememberAppIcon(packageName: String): ImageBitmap? {
    val context = LocalContext.current
    return remember(packageName) {
        try {
            val drawable = context.packageManager.getApplicationIcon(packageName)
            drawable.toBitmap(width = 128, height = 128).asImageBitmap()
        } catch (_: Throwable) {
            null
        }
    }
}
