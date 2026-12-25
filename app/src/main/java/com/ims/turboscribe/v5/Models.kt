package com.ims.turboscribe.v5

data class SpeechSegment(
    val startMs: Long,
    val endMs: Long,
    val avgEnergy: Float
) {
    val durationMs: Long get() = (endMs - startMs).coerceAtLeast(0L)
}

data class AudioAnalysis(
    val fileName: String,
    val durationMs: Long,
    val sampleRate: Int,
    val speechSegments: List<SpeechSegment>,
    val waveformPeaks: FloatArray,
    val trimmedOutroMs: Long
)

data class BeatItem(
    val index: Int,
    val startMs: Long,
    val endMs: Long,
    var text: String,
    val wasSpellingFixed: Boolean = false
) {
    val durationSec: Double get() = (endMs - startMs).coerceAtLeast(100L) / 1000.0
}

enum class PacingPreset(
    val label: String,
    val targetMinSec: Double,
    val targetIdealSec: Double,
    val maxCeilingSec: Double
) {
    FAST_14A("3–6s (14A)", 2.8, 4.8, 12.0),
    BALANCED("4–8s", 3.8, 6.2, 12.0),
    CINEMA("6–12s", 5.5, 8.5, 12.0)
}

data class FixReport(
    val beats: List<BeatItem>,
    val fixedWordCount: Int,
    val droppedHallucinations: Int,
    val reslicedCount: Int
)
