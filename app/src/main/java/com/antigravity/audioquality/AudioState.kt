package com.antigravity.audioquality

data class AudioQualitySnapshot(
    val outputBadge: String,
    val deviceName: String,
    val primaryQuality: String,
    val secondaryDetails: String,
    val nowPlaying: String,
    val updatedTime: String
)
