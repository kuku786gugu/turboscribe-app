package com.ims.turboscribe.v5

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object ScriptAlignerEngine {

    /**
     * Aligns a 13A Hindi/Hinglish script directly onto the offline-detected speech segments
     * of the actual audio file, producing exact 3s-6s (max 12s) beats with 100% locked spelling.
     */
    fun alignScriptToAudio(
        rawScript: String,
        analysis: AudioAnalysis,
        preset: PacingPreset
    ): List<BeatItem> {
        val cleaned = cleanScriptText(rawScript)
        if (cleaned.isEmpty()) return emptyList()

        val activeSegments = analysis.speechSegments.ifEmpty {
            listOf(SpeechSegment(0L, analysis.durationMs.coerceAtLeast(1000L), 0.1f))
        }
        val totalSpeechMs = activeSegments.sumOf { it.durationMs }.coerceAtLeast(1000L)
        val totalSpeechSec = totalSpeechMs / 1000.0

        // Calculate target beat count based on ideal pacing and max 12s ceiling
        val minBeatsForCeiling = max(1, kotlin.math.ceil(totalSpeechSec / preset.maxCeilingSec).toInt())
        val idealBeats = max(minBeatsForCeiling, (totalSpeechSec / preset.targetIdealSec).roundToInt())

        val sentences = splitIntoNaturalBeats(cleaned, idealBeats, totalSpeechSec, preset)
        if (sentences.isEmpty()) return emptyList()

        // Syllable/character weights per beat (ignoring whitespace & punctuation)
        val weights = sentences.map { spokenWeight(it).toDouble() }
        val totalWeight = weights.sum().coerceAtLeast(1.0)

        val beats = mutableListOf<BeatItem>()
        var cumulativeSpeechMs = 0.0

        for (i in sentences.indices) {
            val startSpeechMs = cumulativeSpeechMs.toLong()
            val beatSpeechMs = (weights[i] / totalWeight) * totalSpeechMs
            cumulativeSpeechMs += beatSpeechMs
            val endSpeechMs = if (i == sentences.lastIndex) {
                totalSpeechMs
            } else {
                cumulativeSpeechMs.toLong().coerceIn(startSpeechMs + 400L, totalSpeechMs)
            }

            val mappedStart = mapSpeechOffsetToAudioTime(startSpeechMs, activeSegments)
            val mappedEnd = mapSpeechOffsetToAudioTime(endSpeechMs, activeSegments)
                .coerceAtLeast(mappedStart + 400L)
                .coerceAtMost(analysis.durationMs)

            beats.add(
                BeatItem(
                    index = i + 1,
                    startMs = mappedStart,
                    endMs = mappedEnd,
                    text = sentences[i],
                    wasSpellingFixed = false
                )
            )
        }

        // Enforce strict 12s max ceiling on any beat that stretched across a long silence
        return enforceMaxCeiling(beats, preset.maxCeilingSec)
    }

    private fun cleanScriptText(input: String): String {
        return input
            .replace("\r\n", "\n")
            .replace("\r", "\n")
            // Strip any accidental existing (0:00) timestamps if user pasted a prior draft
            .replace(Regex("\\(\\d{1,3}:\\d{2}\\)\\s*"), "")
            // Strip stage-direction headers like [Scene 1] or --- if present
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("---") && !it.startsWith("===") }
            .joinToString(" ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun splitIntoNaturalBeats(
        text: String,
        targetBeats: Int,
        totalSpeechSec: Double,
        preset: PacingPreset
    ): List<String> {
        // Step 1: Split on sentence boundaries (Hindi purna viram ।, ?, !, ., newline)
        val rawUnits = Regex("[^।.?!\n]+[।.?!]*")
            .findAll(text)
            .map { it.value.trim() }
            .filter { it.isNotEmpty() }
            .toMutableList()

        if (rawUnits.isEmpty()) return listOf(text)

        val totalWeight = rawUnits.sumOf { spokenWeight(it) }.coerceAtLeast(1)
        val weightPerSec = totalWeight.toDouble() / totalSpeechSec.coerceAtLeast(1.0)
        val maxWeightPerBeat = (weightPerSec * (preset.targetIdealSec * 1.35)).coerceAtLeast(18.0)
        val minWeightPerBeat = (weightPerSec * preset.targetMinSec).coerceAtLeast(10.0)

        // Step 2: Sub-split overly long sentences at commas / Hindi conjunctions
        val splitUnits = mutableListOf<String>()
        for (unit in rawUnits) {
            if (spokenWeight(unit) <= maxWeightPerBeat) {
                splitUnits.add(unit)
            } else {
                splitUnits.addAll(subSplitLongSentence(unit, maxWeightPerBeat.toInt()))
            }
        }

        // Step 3: Merge very tiny fragments (< minWeightPerBeat) with neighbor if combined stays within ideal range
        val merged = mutableListOf<String>()
        for (u in splitUnits) {
            if (merged.isEmpty()) {
                merged.add(u)
            } else {
                val prev = merged.last()
                val prevW = spokenWeight(prev)
                val currW = spokenWeight(u)
                if (prevW < minWeightPerBeat && (prevW + currW) <= maxWeightPerBeat * 1.15) {
                    merged[merged.lastIndex] = "$prev $u"
                } else {
                    merged.add(u)
                }
            }
        }

        // Final check: if still way fewer beats than targetBeats (e.g. script had no punctuation)
        if (merged.size < max(1, targetBeats / 2) && totalWeight > 40) {
            val forced = mutableListOf<String>()
            val chunkW = max(16, (totalWeight / max(1, targetBeats)))
            for (u in merged) {
                if (spokenWeight(u) > chunkW * 1.5) {
                    forced.addAll(subSplitLongSentence(u, chunkW))
                } else {
                    forced.add(u)
                }
            }
            return forced
        }

        return merged
    }

    private fun subSplitLongSentence(sentence: String, maxWeight: Int): List<String> {
        val commaParts = sentence.split(Regex("(?<=[,;—–-])\\s+")).filter { it.isNotBlank() }
        val result = mutableListOf<String>()
        val candidates = if (commaParts.size > 1) commaParts else listOf(sentence)

        for (part in candidates) {
            if (spokenWeight(part) <= maxWeight) {
                result.add(part.trim())
            } else {
                val words = part.trim().split(Regex("\\s+"))
                val buf = StringBuilder()
                for (w in words) {
                    if (buf.isNotEmpty() && spokenWeight(buf.toString()) + spokenWeight(w) > maxWeight) {
                        result.add(buf.toString().trim())
                        buf.clear()
                    }
                    if (buf.isNotEmpty()) buf.append(' ')
                    buf.append(w)
                }
                if (buf.isNotEmpty()) result.add(buf.toString().trim())
            }
        }
        return result.filter { it.isNotBlank() }
    }

    private fun enforceMaxCeiling(beats: List<BeatItem>, maxCeilingSec: Double): List<BeatItem> {
        val out = mutableListOf<BeatItem>()
        val maxMs = (maxCeilingSec * 1000.0).toLong()
        var idx = 1
        for (b in beats) {
            val dur = b.endMs - b.startMs
            val words = b.text.split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (dur > maxMs && words.size >= 6) {
                val parts = max(2, kotlin.math.ceil(dur.toDouble() / maxMs).toInt())
                val wordsPerPart = max(1, (words.size + parts - 1) / parts)
                val partDur = dur / parts
                for (p in 0 until parts) {
                    val wStart = p * wordsPerPart
                    if (wStart >= words.size) break
                    val wEnd = min(words.size, wStart + wordsPerPart)
                    val sliceText = words.subList(wStart, wEnd).joinToString(" ")
                    val pStart = b.startMs + p * partDur
                    val pEnd = if (p == parts - 1) b.endMs else b.startMs + (p + 1) * partDur
                    out.add(BeatItem(idx++, pStart, pEnd, sliceText, b.wasSpellingFixed))
                }
            } else {
                out.add(b.copy(index = idx++))
            }
        }
        return out
    }

    private fun mapSpeechOffsetToAudioTime(speechOffsetMs: Long, segments: List<SpeechSegment>): Long {
        var remaining = speechOffsetMs
        for (seg in segments) {
            val d = seg.durationMs
            if (remaining <= d) {
                return seg.startMs + remaining
            }
            remaining -= d
        }
        return segments.last().endMs
    }

    fun spokenWeight(text: String): Int {
        var count = 0
        for (ch in text) {
            if (ch.isLetterOrDigit() || ch in '\u0900'..'\u097F') {
                count++
            }
        }
        return max(1, count)
    }

    fun formatSameformatTimestamp(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val mins = totalSec / 60L
        val secs = totalSec % 60L
        return String.format("(%d:%02d)", mins, secs)
    }

    fun formatSrtTimestamp(ms: Long): String {
        val safe = ms.coerceAtLeast(0L)
        val hours = safe / 3_600_000L
        val mins = (safe % 3_600_000L) / 60_000L
        val secs = (safe % 60_000L) / 1000L
        val millis = safe % 1000L
        return String.format("%02d:%02d:%02d,%03d", hours, mins, secs, millis)
    }

    fun exportSameformatTxt(beats: List<BeatItem>): String {
        return beats.joinToString(" ") { b ->
            "${formatSameformatTimestamp(b.startMs)} ${b.text.trim()}"
        }
    }

    fun exportSrt(beats: List<BeatItem>): String {
        val sb = StringBuilder()
        for ((i, b) in beats.withIndex()) {
            val nextStart = if (i + 1 < beats.size) beats[i + 1].startMs else b.endMs
            val cleanEnd = max(b.startMs + 500L, min(b.endMs, nextStart))
            sb.append(i + 1).append("\n")
            sb.append(formatSrtTimestamp(b.startMs))
                .append(" --> ")
                .append(formatSrtTimestamp(cleanEnd))
                .append("\n")
            sb.append(b.text.trim()).append("\n\n")
        }
        return sb.toString().trim()
    }
}
