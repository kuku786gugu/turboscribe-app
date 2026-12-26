package com.ims.turboscribe.v5

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

object ScriptAlignerEngine {

    private val VISUAL_SHIFT_REGEX = Regex(
        "\\s+(?=(?:लेकिन|परंतु|परन्तु|मगर|किन्तु|तभी|अचानक|उसी पल|उसी क्षण|इतने में|जबकि|फिर भी|इतना सुनते ही|यह देखते ही|पलक झपकते ही|तुरंत ही|जैसे ही|जिसके बाद|उसने कहा|वह बोला|वह बोली|वह चिल्लाया|तब उसने|और वह|और उसने|और उसकी|और उसके|और उसका|और वे|और उन्होंने|और फिर|और तभी|और अचानक|जहाँ वह|जहां वह)(?=\\s|$))"
    )

    private val COMMA_SHIFT_REGEX = Regex(
        "(?<=,)\\s+(?=(?:और|लेकिन|मगर|तभी|अचानक|फिर|जहाँ|जहां|जब|क्योंकि|ताकि|पर|किंतु)(?=\\s|$))"
    )

    private val HINDI_CLAUSE_VERB_ENDINGS = listOf(
        "था", "थी", "थे", "है", "हैं", "हुआ", "हुई", "हुए",
        "गया", "गई", "गईं", "गए", "गिरा", "उठा", "उठी", "उठेगा",
        "कटेगी", "बहेगा", "डालेगा", "लगा", "लगी", "लगे", "बोला", "बोली",
        "चीखा", "हँसा", "रोया", "रुका", "भागा", "कूदा", "देखा", "सुना",
        "खुला", "खुली", "खुल गईं", "किया", "दिया", "लिया", "करके", "कहा", "सोचा"
    )

    private val GRAMMAR_SPLIT_WORDS = setOf(
        "कि", "तो", "और", "फिर", "जब", "जहाँ", "जहां", "क्योंकि", "ताकि", "जिसने", "जिससे", "मगर", "लेकिन", "पर"
    )

    private val ZONE_TWIST = listOf("लेकिन", "परंतु", "मगर", "तभी", "अचानक", "भूल गया", "उसी पल", "किन्तु", "पलक झपकते")
    private val ZONE_IMPACT = listOf("खून", "गर्दन", "कटार", "तलवार", "वार", "कलाई", "चीरता", "काट", "हमला", "बिजली", "टकरा", "प्रहार", "गिरा", "मौत", "धमाका")
    private val ZONE_EMOTION = listOf("पागलपन", "जीत", "यकीन", "डर", "क्रोध", "गुस्सा", "हँस", "रो", "दर्द", "खौफ", "चीख", "नफरत", "हैरान", "काँप", "आँसू", "मुस्कान")
    private val ZONE_REVEAL = listOf("आँखें", "खुल", "गलियारे", "दिखा", "प्रकट", "छत", "अंधेरे", "चमक", "साये", "जाग", "सुबह", "चेहरा", "रहस्य")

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

        // Collect real voice pauses: >= 80ms micro breath-dips for Step 2 (handles dead-silence-removed audio),
        // or >= 300ms natural breath pauses for Emotion-First / Deep Micro
        val minPauseGapMs = if (mode == SplitMode.STEP_2) 80L else 300L
        val breathPausesMs = mutableListOf<Long>()
        for (i in 0 until activeSegments.size - 1) {
            val gap = activeSegments[i + 1].startMs - activeSegments[i].endMs
            if (gap >= minPauseGapMs) {
                breathPausesMs.add(activeSegments[i + 1].startMs)
            }
        }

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

            var mappedStart = mapSpeechOffsetToAudioTime(startSpeechMs, activeSegments)
            var mappedEnd = mapSpeechOffsetToAudioTime(endSpeechMs, activeSegments)

            // Layer 2: Snap beat start to a real nearby audio breath-pause (+-450ms)
            if (i > 0 && breathPausesMs.isNotEmpty()) {
                val nearestPause = breathPausesMs.minByOrNull { abs(it - mappedStart) }
                if (nearestPause != null && abs(nearestPause - mappedStart) <= 450L) {
                    val prevStart = beats.last().startMs
                    if (nearestPause > prevStart + 400L && nearestPause < mappedEnd - 300L) {
                        mappedStart = nearestPause
                        val prev = beats.removeAt(beats.lastIndex)
                        beats.add(prev.copy(endMs = nearestPause))
                    }
                }
            }

            mappedEnd = mappedEnd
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

        // Exact Audio-End Lock: ensure final beat closes cleanly at exact audio duration
        if (beats.isNotEmpty() && analysis.durationMs > 0L) {
            val last = beats.last()
            if (last.endMs != analysis.durationMs && analysis.durationMs > last.startMs + 200L) {
                beats[beats.lastIndex] = last.copy(endMs = analysis.durationMs)
            }
        }

        // Layer 3: Grammar-Safe 12s Hard Ceiling Backup
        return enforceGrammarSafeCeiling(beats, mode.maxCeilingSec)
    }

    fun splitByEmotionAndAction(text: String, mode: SplitMode): List<String> {
        val rawSentences = Regex("[^।?!\\n]+[।?!]*")
            .findAll(text)
            .map { it.value.trim() }
            .filter { it.isNotEmpty() }
            .toList()

        if (rawSentences.isEmpty()) return listOf(text.trim())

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

        if (mode == SplitMode.STEP_2) {
            // Step 2: Direct Dialogue-First 3s-6s Short-Beat Pacing (max 12s ceiling)
            val step2Beats = mutableListOf<String>()
            val step2ClauseRegex = Regex(",\\s+(?=(?:और|लेकिन|पर|मगर|तभी|अचानक|जबकि|क्योंकि|फिर)(?=\\s|$))")
            val step2DashRegex = Regex("\\s*[—–]\\s*")
            val step2MidConnector = Regex("\\s+(?=(?:और|लेकिन|परंतु|मगर|तभी|अचानक)(?=\\s|$))")

            for (s in sentences) {
                val wc = wordCount(s)
                if (wc <= 16) {
                    // Clean 3s-6s visual beat as-is
                    step2Beats.add(s)
                    continue
                }
                // Split long sentences (>16 words, ~6s+) cleanly on natural comma/connector or dash
                val firstPass = s.split(step2ClauseRegex).map { it.trim() }.filter { it.isNotEmpty() }
                val balanced = mutableListOf<String>()
                for (part in firstPass) {
                    if (wordCount(part) > 16 && (part.contains("—") || part.contains("–"))) {
                        val dashParts = part.split(step2DashRegex).map { it.trim() }.filter { it.isNotEmpty() }
                        balanced.addAll(dashParts)
                    } else if (wordCount(part) > 16) {
                        val connParts = part.split(step2MidConnector).map { it.trim() }.filter { it.isNotEmpty() }
                        balanced.addAll(connParts)
                    } else {
                        balanced.add(part)
                    }
                }
                // Ensure no beat exceeds ~18 words (~6.5s) by splitting at nearest comma/midpoint
                val finalPass = mutableListOf<String>()
                for (seg in balanced) {
                    if (wordCount(seg) > 18) {
                        finalPass.addAll(splitOnActionComma(seg, aggressive = true))
                    } else {
                        finalPass.add(seg)
                    }
                }
                step2Beats.addAll(mergeTinyFragments(finalPass, minWords = 4))
            }
            return step2Beats.filter { it.isNotBlank() }
        }

        val finalBeats = mutableListOf<String>()
        for (sentence in sentences) {
            val stage1 = sentence.split(COMMA_SHIFT_REGEX).map { it.trim() }.filter { it.isNotEmpty() }

            val stage2 = mutableListOf<String>()
            for (part in stage1) {
                stage2.addAll(part.split(VISUAL_SHIFT_REGEX).map { it.trim() }.filter { it.isNotEmpty() })
            }

            val stage3 = mutableListOf<String>()
            for (part in stage2) {
                stage3.addAll(splitOnActionComma(part, aggressive = (mode == SplitMode.DEEP_MICRO)))
            }

            // Layer 1B: Mid-sentence emotion-zone flip on long unpunctuated dialogues (>= 15 words)
            val stage4 = mutableListOf<String>()
            for (part in stage3) {
                stage4.addAll(splitOnMidSentenceEmotionShift(part))
            }

            finalBeats.addAll(mergeTinyFragments(stage4, minWords = if (mode == SplitMode.DEEP_MICRO) 2 else 3))
        }

        return finalBeats.filter { it.isNotBlank() }
    }

    /**
     * Detects when a long unpunctuated dialogue (>= 15 words) transitions from one emotion zone
     * to another (e.g. Calm -> Shock/Rage, or Setup -> Reveal) and splits cleanly at the shift.
     */
    private fun splitOnMidSentenceEmotionShift(clause: String): List<String> {
        val words = clause.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.size < 15) return listOf(clause)

        var currentZone = 0
        var splitAt = -1
        for (i in words.indices) {
            val z = wordEmotionZone(words[i])
            if (z != 0) {
                if (currentZone == 0) {
                    currentZone = z
                } else if (z != currentZone && i >= 5 && (words.size - i) >= 5) {
                    // Prefer splitting right at a grammar connector just before the emotion shift
                    var best = i
                    for (back in max(4, i - 3)..i) {
                        if (words[back] in GRAMMAR_SPLIT_WORDS || endsWithActionVerb(words[back - 1])) {
                            best = back
                            break
                        }
                    }
                    splitAt = best
                    break
                }
            }
        }

        return if (splitAt in 4..(words.size - 4)) {
            val left = words.subList(0, splitAt).joinToString(" ")
            val right = words.subList(splitAt, words.size).joinToString(" ")
            listOf(left, right)
        } else {
            listOf(clause)
        }
    }

    private fun wordEmotionZone(word: String): Int {
        val w = word.lowercase()
        return when {
            ZONE_TWIST.any { w.contains(it) } -> 1
            ZONE_IMPACT.any { w.contains(it) } -> 2
            ZONE_EMOTION.any { w.contains(it) } -> 3
            ZONE_REVEAL.any { w.contains(it) } -> 4
            else -> 0
        }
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
            ZONE_TWIST.any { t.contains(it) } -> "⚡ Twist"
            ZONE_IMPACT.any { t.contains(it) } -> "⚔️ Impact"
            ZONE_EMOTION.any { t.contains(it) } -> "😈 Emotion"
            ZONE_REVEAL.any { t.contains(it) } -> "👁️ Reveal"
            else -> "🎬 Action"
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

    /**
     * Layer 3: Grammar-Safe 12s Hard Ceiling Backup.
     * Finds the nearest Hindi action verb or grammar connector around the target split point
     * so long narrations are NEVER cut mid-phrase.
     */
    private fun enforceGrammarSafeCeiling(beats: List<BeatItem>, maxCeilingSec: Double): List<BeatItem> {
        val out = mutableListOf<BeatItem>()
        val maxMs = (maxCeilingSec * 1000.0).toLong()
        var idx = 1
        for (b in beats) {
            val dur = b.endMs - b.startMs
            val words = b.text.split(Regex("\\s+")).filter { it.isNotEmpty() }
            if (dur > maxMs && words.size >= 8) {
                val parts = max(2, ceil(dur.toDouble() / maxMs).toInt())
                val splitIndices = mutableListOf(0)
                for (p in 1 until parts) {
                    val ideal = (words.size * p) / parts
                    val best = findBestGrammarSplit(words, ideal, splitIndices.last() + 3, words.size - 3)
                    splitIndices.add(best)
                }
                splitIndices.add(words.size)

                val totalW = words.size.toDouble().coerceAtLeast(1.0)
                var curStart = b.startMs
                for (p in 0 until splitIndices.size - 1) {
                    val ws = splitIndices[p]
                    val we = splitIndices[p + 1]
                    if (ws >= we) continue
                    val sliceText = words.subList(ws, we).joinToString(" ")
                    val frac = (we - ws).toDouble() / totalW
                    val pEnd = if (p == splitIndices.size - 2) b.endMs else (curStart + (dur * frac).toLong()).coerceAtLeast(curStart + 400L)
                    out.add(
                        BeatItem(
                            index = idx++,
                            startMs = curStart,
                            endMs = pEnd,
                            text = sliceText,
                            emotionTag = classifyEmotionTag(sliceText),
                            wasSpellingFixed = b.wasSpellingFixed
                        )
                    )
                    curStart = pEnd
                }
            } else {
                out.add(b.copy(index = idx++))
            }
        }
        return out
    }

    private fun findBestGrammarSplit(words: List<String>, ideal: Int, minIdx: Int, maxIdx: Int): Int {
        val lo = max(minIdx, ideal - 4)
        val hi = min(maxIdx, ideal + 4)
        var bestIdx = ideal.coerceIn(minIdx, maxIdx)
        var bestDist = Int.MAX_VALUE
        for (i in lo..hi) {
            val isGoodBoundary = words[i] in GRAMMAR_SPLIT_WORDS ||
                endsWithActionVerb(words[i - 1].trimEnd(',', '।')) ||
                words[i - 1].endsWith(",")
            if (isGoodBoundary && abs(i - ideal) < bestDist) {
                bestDist = abs(i - ideal)
                bestIdx = i
            }
        }
        return bestIdx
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
