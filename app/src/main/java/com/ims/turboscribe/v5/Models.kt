package com.ims.turboscribe.v5

import android.net.Uri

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
    val emotionTag: String = "🎬 Action",
    val wasSpellingFixed: Boolean = false
) {
    val durationSec: Double get() = (endMs - startMs).coerceAtLeast(100L) / 1000.0
}

data class MergeClipItem(
    val uri: Uri,
    val displayName: String,
    val durationMs: Long,
    val sampleRate: Int = 44100,
    val channelCount: Int = 2,
    val mimeType: String = ""
)

data class MergeResult(
    val outputFileName: String,
    val mimeType: String,
    val durationMs: Long,
    val qualityBadge: String
)

enum class SplitMode(
    val label: String,
    val maxCeilingSec: Double
) {
    EMOTION_FIRST("Emotion-First", 12.0),
    STEP_2("Step 2", 12.0),
    DEEP_MICRO("Deep Micro", 12.0)
}

data class FixReport(
    val beats: List<BeatItem>,
    val fixedWordCount: Int,
    val droppedHallucinations: Int,
    val emotionSplitsAdded: Int
)
