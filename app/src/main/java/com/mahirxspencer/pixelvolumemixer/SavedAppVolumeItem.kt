package com.mahirxspencer.pixelvolumemixer

data class SavedAppVolumeItem(
    val packageName: String,
    val appName: String,
    val sliderValue: Float,
    val isMuted: Boolean,
    val allowOverlap: Boolean,
    val isCurrentlyPlaying: Boolean,
    val activeUid: Int? = null,
    val activePlayerCount: Int = 0,
)
