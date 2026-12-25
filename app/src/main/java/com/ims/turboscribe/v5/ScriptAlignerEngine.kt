package com.ims.turboscribe.v5

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

object ScriptAlignerEngine {

    // Visual/Emotion shift connectors where a new scene/camera shot begins inside a sentence
    private val VISUAL_SHIFT_REGEX = Regex(
        "\\s+(?=(?:लेकिन|परंतु|परन्तु|मगर|किन्तु|तभी|अचानक|उसी पल|इतने में|जबकि|फिर भी|और वह|और उसने|और उसकी|और उसके|और उसका|और वे|और उन्होंने|और फिर|और तभी|और अचानक|जहाँ वह|जहां वह)(?=\\s|$))"
    )

    // Comma + conjunction visual shift (e.g., "गरम खून बहेगा, और वह फिर से...")
    private val COMMA_SHIFT_REGEX = Regex(
        "(?<=,)\\s+(?=(?:और|लेकिन|मगर|तभी|अचानक|फिर|जहाँ|जहां|जब|क्योंकि|ताकि)(?=\\s|$))"
    )

    // Action/Verb endings in Hindi indicating a complete visual clause before a comma
    private val HINDI_CLAUSE_VERB_ENDINGS = listOf(
        "था", "थी", "थे", "है", "हैं", "हुआ", "हुई", "हुए",
        "गया", "गई", "गईं", "गए", "गिरा", "उठा", "उठी", "उठेगा",
        "कटेगी", "बहेगा", "डालेगा", "लगा", "लगी", "लगे", "बोला", "बोली",
        "चीखा", "हँसा", "रोया", "रुका", "भागा", "कूदा", "देखा", "सुना", "खुला", "खुली", "खुल गईं"
    )

    /**
     * 14A DIALOGUE-FIRST EMOTION & ACTION ENGINE:
     * Splits strictly by emotional/visual/action shifts — NOT fixed second timers.
     * - 1 continuous action/emotion -> stays 1 single timestamp (up to 12s ceiling).
     * - 2-3 emotions/actions in 0-7s -> splits into 2-3 exact sub-timestamps.
     * - Never merges two separate sentences together (except 1-2 word SFX like "सन्न!").
     */
    fun alignScriptToAudio(
        rawScript: String,
        analysis: AudioAnalysis,
        mode: SplitMode
    ): List<BeatItem> {
        val cleaned = cleanScriptText(rawScript)
        if (cleaned.isEmpty()) return emptyList()

        val activeSegments = analysis.speechSegments.ifEmpty {
            listOf(SpeechSegment(0L, analysis.durationMs.coerceAtLeast(1000L), 0.1f))
        }
        val totalSpeechMs = activeSegments.sumOf { it.durationMs }.coerceAtLeast(1000L)

        val visualBeats = splitByEmotionAndAction(cleaned, mode)
        if (visualBeats.isEmpty()) return emptyList()

        val weights = visualBeats.map { spokenWeight(it).toDouble() }
        val totalWeight = weights.sum().coerceAtLeast(1.0)

        val beats = mutableListOf<BeatItem>()
        var cumulativeSpeechMs = 0.0

        for (i in visualBeats.indices) {
            val startSpeechMs = cumulativeSpeechMs.toLong()
            val beatSpeechMs = (weights[i] / totalWeight) * totalSpeechMs
            cumulativeSpeechMs += beatSpeechMs
            val endSpeechMs = if (i == visualBeats.lastIndex) {
                totalSpeechMs
            } else {
                cumulativeSpeechMs.toLong().coerceIn(startSpeechMs + 300L, totalSpeechMs)
            }

            val mappedStart = mapSpeechOffsetToAudioTime(startSpeechMs, activeSegments)
            val mappedEnd = mapSpeechOffsetToAudioTime(endSpeechMs, activeSegments)
                .coerceAtLeast(mappedStart + 300L)
                .coerceAtMost(analysis.durationMs)

            beats.add(
                BeatItem(
                    index = i + 1,
                    startMs = mappedStart,
                    endMs = mappedEnd,
                    text = visualBeats[i],
                    emotionTag = classifyEmotionTag(visualBeats[i]),
                    wasSpellingFixed = false
                )
            )
        }

        // Strict 12-second hard ceiling backup ONLY if a single continuous beat exceeds 12s
        return enforceMaxCeiling(beats, mode.maxCeilingSec)
    }

    /**
     * Core Dialogue-First Emotion & Action Splitter (reusable for both Sync 13A and Fix Text).
     */
    fun splitByEmotionAndAction(text: String, mode: SplitMode): List<String> {
        // Step 1: Hard sentence boundaries (।, ?, !) — NEVER merge two separate sentences!
        val rawSentences = Regex("[^।?!\\n]+[।?!]*")
            .findAll(text)
            .map { it.value.trim() }
            .filter { it.isNotEmpty() }
            .toList()

        if (rawSentences.isEmpty()) return listOf(text.trim())

        // Attach tiny 1-2 word SFX/interjections (e.g. "सन्न!", "खटाक!") to the next visual action
        val sentences = mutableListOf<String>()
        var idx = 0
        while (idx < rawSentences.size) {
            val cur = rawSentences[idx]
            val wc = wordCount(cur)
            if (wc <= 2 && idx + 1 < rawSentences.size && (cur.endsWith("!") || cur.endsWith("।"))) {
                sentences.add("$cur ${rawSentences[idx + 1]}")
                idx += 2
            } else {
                sentences.add(cur)
                idx++
            }
        }

        if (mode == SplitMode.SENTENCE_ONLY) {
            // Only split on sentences + strong twist words (लेकिन/तभी/अचानक)
            val out = mutableListOf<String>()
            val twistRegex = Regex("\\s+(?=(?:लेकिन|परंतु|मगर|तभी|अचानक)(?=\\s|$))")
            for (s in sentences) {
                val parts = s.split(twistRegex).map { it.trim() }.filter { it.isNotEmpty() }
                out.addAll(mergeTinyFragments(parts, minWords = 3))
            }
            return out
        }

        // EMOTION_FIRST & DEEP_MICRO: Split inside each sentence on genuine visual/emotion shifts
        val finalBeats = mutableListOf<String>()
        for (sentence in sentences) {
            // 1. Split on comma + shift connector (", और", ", लेकिन", ", फिर", ", जहाँ")
            val stage1 = sentence.split(COMMA_SHIFT_REGEX).map { it.trim() }.filter { it.isNotEmpty() }

            // 2. Split on visual/subject shift connectors ("और उसकी", "और वह", "लेकिन", "तभी", "अचानक")
            val stage2 = mutableListOf<String>()
            for (part in stage1) {
                stage2.addAll(part.split(VISUAL_SHIFT_REGEX).map { it.trim() }.filter { it.isNotEmpty() })
            }

            // 3. Split on dual-clause commas ONLY when the left side ends with an action/verb
            //    (preserves descriptive commas like "ऊँची, अंधेरी छत" or "बिना एक भी आवाज़ किए, कबीर...")
            val stage3 = mutableListOf<String>()
            for (part in stage2) {
                stage3.addAll(splitOnActionComma(part, aggressive = (mode == SplitMode.DEEP_MICRO)))
            }

            finalBeats.addAll(mergeTinyFragments(stage3, minWords = if (mode == SplitMode.DEEP_MICRO) 2 else 3))
        }

        return finalBeats.filter { it.isNotBlank() }
    }

    private fun splitOnActionComma(clause: String, aggressive: Boolean): List<String> {
        if (!clause.contains(",")) return listOf(clause)
        val rawParts = clause.split(Regex("(?<=,)\\s+")).map { it.trim() }.filter { it.isNotEmpty() }
        if (rawParts.size <= 1) return listOf(clause)

        val result = mutableListOf<String>()
        val buffer = StringBuilder()

        for (i in rawParts.indices) {
            val part = rawParts[i]
            if (buffer.isNotEmpty()) buffer.append(' ')
            buffer.append(part)

            val currentText = buffer.toString().trim()
            val hasNext = i < rawParts.lastIndex
            if (hasNext) {
                val leftWords = wordCount(currentText)
                val rightWords = wordCount(rawParts[i + 1])
                val endsWithVerb = endsWithActionVerb(currentText.removeSuffix(",").trim())
                val shouldSplit = if (aggressive) {
                    leftWords >= 3 && rightWords >= 3 && (endsWithVerb || leftWords >= 6)
                } else {
                    leftWords >= 3 && rightWords >= 3 && endsWithVerb
                }
                if (shouldSplit) {
                    result.add(currentText)
                    buffer.clear()
                }
            }
        }
        if (buffer.isNotEmpty()) result.add(buffer.toString().trim())
        return result
    }

    private fun endsWithActionVerb(text: String): Boolean {
        return HINDI_CLAUSE_VERB_ENDINGS.any { text.endsWith(it) }
    }

    private fun mergeTinyFragments(parts: List<String>, minWords: Int): List<String> {
        if (parts.size <= 1) return parts
        val merged = mutableListOf<String>()
        for (p in parts) {
            if (merged.isNotEmpty() && wordCount(p) < minWords) {
                merged[merged.lastIndex] = "${merged.last()} $p"
            } else {
                merged.add(p)
            }
        }
        return merged
    }

    fun classifyEmotionTag(text: String): String {
        val t = text.lowercase()
        return when {
            listOf("लेकिन", "परंतु", "मगर", "तभी", "अचानक", "भूल गया", "उसी पल", "किन्तु").any { t.contains(it) } ->
                "⚡ Twist"
            listOf("खून", "गर्दन", "कटार", "तलवार", "वार", "कलाई", "चीरता", "काट", "हमला", "बिजली", "टकरा", "प्रहार", "गिरा", "मौत").any { t.contains(it) } ->
                "⚔️ Impact"
            listOf("पागलपन", "जीत", "यकीन", "डर", "क्रोध", "गुस्सा", "हँस", "रो", "दर्द", "खौफ", "चीख", "नफरत", "हैरान", "काँप").any { t.contains(it) } ->
                "😈 Emotion"
            listOf("आँखें", "खुल", "गलियारे", "दिखा", "प्रकट", "छत", "अंधेरे", "चमक", "साये", "जाग", "सुबह", "चेहरा").any { t.contains(it) } ->
                "👁️ Reveal"
            else ->
                "🎬 Action"
        }
    }

    private fun cleanScriptText(input: String): String {
        return input
            .replace("\r\n", "\n")
            .replace("\r", "\n")
            .replace(Regex("\\(\\d{1,3}:\\d{2}\\)\\s*"), "")
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("---") && !it.startsWith("===") }
            .joinToString(" ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun enforceMaxCeiling(beats: List<BeatItem>, maxCeilingSec: Double): List<BeatItem> {
        val out = mutableListOf<BeatItem>()
        val maxMs = (maxCeilingSec * 1000.0).toLong()
        var idx = 1
        for (b in beats) {
            val dur = b.endMs - b.startMs
            val words = b.text.split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (dur > maxMs && words.size >= 6) {
                val parts = max(2, ceil(dur.toDouble() / maxMs).toInt())
                val wordsPerPart = max(1, (words.size + parts - 1) / parts)
                val partDur = dur / parts
                for (p in 0 until parts) {
                    val wStart = p * wordsPerPart
                    if (wStart >= words.size) break
                    val wEnd = min(words.size, wStart + wordsPerPart)
                    val sliceText = words.subList(wStart, wEnd).joinToString(" ")
                    val pStart = b.startMs + p * partDur
                    val pEnd = if (p == parts - 1) b.endMs else b.startMs + (p + 1) * partDur
                    out.add(
                        BeatItem(
                            index = idx++,
                            startMs = pStart,
                            endMs = pEnd,
                            text = sliceText,
                            emotionTag = classifyEmotionTag(sliceText),
                            wasSpellingFixed = b.wasSpellingFixed
                        )
                    )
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

    private fun wordCount(text: String): Int {
        return text.trim().split(Regex("\\s+")).count { it.isNotBlank() }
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
