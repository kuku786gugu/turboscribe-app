package com.ims.turboscribe.v5

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

object HindiAutoFixEngine {

    private val HALLUCINATION_PATTERNS = listOf(
        "प्रशान देखाया जाता है",
        "प्रशांत देखाया जाता है",
        "प्रसारण देखाया जाता है",
        "देखने के लिए धन्यवाद",
        "सब्सक्राइब करें",
        "लाइक और सब्सक्राइब",
        "चैनल को सब्सक्राइब",
        "thanks for watching",
        "thank you for watching",
        "please subscribe",
        "subtitles by",
        "amara.org"
    )

    fun fixAndReslice(
        rawTranscript: String,
        referenceScript13A: String,
        mode: SplitMode,
        enableOutroGuard: Boolean
    ): FixReport {
        val parsed = parseTranscript(rawTranscript)
        if (parsed.isEmpty()) {
            return FixReport(emptyList(), 0, 0, 0)
        }

        // 1. Drop outro hallucinations & consecutive duplicates
        val filtered = mutableListOf<BeatItem>()
        var dropped = 0
        for (b in parsed) {
            val lower = b.text.lowercase().trim()
            val isHallucination = enableOutroGuard && HALLUCINATION_PATTERNS.any { lower.contains(it) }
            val isDuplicate = filtered.isNotEmpty() &&
                normalizeDevanagariPhonetic(filtered.last().text) == normalizeDevanagariPhonetic(b.text)
            if (isHallucination || isDuplicate) {
                dropped++
            } else {
                filtered.add(b)
            }
        }

        // 2. Fix Hindi spelling against 13A reference script
        val refWords = extractRefTokens(referenceScript13A)
        val refNormalized = refWords.map { it to normalizeDevanagariPhonetic(it) }
        val refBigrams = mutableListOf<Pair<String, String>>()
        for (i in 0 until refWords.size - 1) {
            val combined = "${refWords[i]} ${refWords[i + 1]}"
            refBigrams.add(combined to normalizeDevanagariPhonetic(combined))
        }

        var fixedWords = 0
        val corrected = filtered.map { beat ->
            if (refWords.isEmpty()) {
                beat
            } else {
                val (newText, count) = applyReferenceSpelling(beat.text, refNormalized, refBigrams)
                fixedWords += count
                beat.copy(text = newText, wasSpellingFixed = count > 0)
            }
        }

        // 3. Apply Dialogue-First Emotion & Action splitting inside each timestamp block
        val outBeats = mutableListOf<BeatItem>()
        var splitsAdded = 0
        var idx = 1
        val maxMs = (mode.maxCeilingSec * 1000.0).toLong()

        for (b in corrected) {
            val subClauses = ScriptAlignerEngine.splitByEmotionAndAction(b.text, mode)
            val totalDur = (b.endMs - b.startMs).coerceAtLeast(600L)

            if (subClauses.size > 1) {
                splitsAdded += (subClauses.size - 1)
                val weights = subClauses.map { ScriptAlignerEngine.spokenWeight(it).toDouble() }
                val totalW = weights.sum().coerceAtLeast(1.0)
                var offsetMs = 0.0
                for (i in subClauses.indices) {
                    val sMs = b.startMs + offsetMs.toLong()
                    offsetMs += (weights[i] / totalW) * totalDur
                    val eMs = if (i == subClauses.lastIndex) b.endMs else (b.startMs + offsetMs.toLong()).coerceAtLeast(sMs + 300L)
                    outBeats.add(
                        BeatItem(
                            index = idx++,
                            startMs = sMs,
                            endMs = eMs,
                            text = subClauses[i],
                            emotionTag = ScriptAlignerEngine.classifyEmotionTag(subClauses[i]),
                            wasSpellingFixed = b.wasSpellingFixed
                        )
                    )
                }
            } else if (totalDur > maxMs) {
                // 12s Hard Ceiling Backup
                val words = b.text.split(Regex("\\s+")).filter { it.isNotEmpty() }
                val parts = max(2, ceil(totalDur.toDouble() / maxMs).toInt())
                val wpp = max(1, (words.size + parts - 1) / parts)
                val pDur = totalDur / parts
                splitsAdded += (parts - 1)
                for (p in 0 until parts) {
                    val ws = p * wpp
                    if (ws >= words.size) break
                    val we = min(words.size, ws + wpp)
                    val slice = words.subList(ws, we).joinToString(" ")
                    val pStart = b.startMs + p * pDur
                    val pEnd = if (p == parts - 1) b.endMs else b.startMs + (p + 1) * pDur
                    outBeats.add(
                        BeatItem(
                            index = idx++,
                            startMs = pStart,
                            endMs = pEnd,
                            text = slice,
                            emotionTag = ScriptAlignerEngine.classifyEmotionTag(slice),
                            wasSpellingFixed = b.wasSpellingFixed
                        )
                    )
                }
            } else {
                outBeats.add(
                    b.copy(
                        index = idx++,
                        emotionTag = ScriptAlignerEngine.classifyEmotionTag(b.text)
                    )
                )
            }
        }

        return FixReport(
            beats = outBeats,
            fixedWordCount = fixedWords,
            droppedHallucinations = dropped,
            emotionSplitsAdded = splitsAdded
        )
    }

    fun isOutroHallucination(text: String): Boolean {
        val lower = text.lowercase().trim()
        return HALLUCINATION_PATTERNS.any { lower.contains(it) }
    }

    private fun parseTranscript(raw: String): List<BeatItem> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptyList()

        val srtRegex = Regex("(\\d{2}):(\\d{2}):(\\d{2})[,.](\\d{3})\\s*-->\\s*(\\d{2}):(\\d{2}):(\\d{2})[,.](\\d{3})")
        if (srtRegex.containsMatchIn(trimmed)) {
            val blocks = trimmed.split(Regex("\\r?\\n\\s*\\r?\\n"))
            val out = mutableListOf<BeatItem>()
            var idx = 1
            for (block in blocks) {
                val lines = block.lines().map { it.trim() }.filter { it.isNotEmpty() }
                val timeLineIdx = lines.indexOfFirst { srtRegex.containsMatchIn(it) }
                if (timeLineIdx >= 0 && timeLineIdx + 1 < lines.size) {
                    val m = srtRegex.find(lines[timeLineIdx])!!
                    val sMs = toMs(m.groupValues[1], m.groupValues[2], m.groupValues[3], m.groupValues[4])
                    val eMs = toMs(m.groupValues[5], m.groupValues[6], m.groupValues[7], m.groupValues[8])
                    val text = lines.subList(timeLineIdx + 1, lines.size).joinToString(" ").trim()
                    if (text.isNotEmpty()) {
                        out.add(BeatItem(idx++, sMs, max(sMs + 500L, eMs), text))
                    }
                }
            }
            if (out.isNotEmpty()) return out
        }

        val inlineRegex = Regex("\\((\\d{1,3}):(\\d{2})\\)")
        val matches = inlineRegex.findAll(trimmed).toList()
        if (matches.isEmpty()) {
            return listOf(BeatItem(1, 0L, 5000L, trimmed))
        }

        val out = mutableListOf<BeatItem>()
        for (i in matches.indices) {
            val m = matches[i]
            val mins = m.groupValues[1].toLongOrNull() ?: 0L
            val secs = m.groupValues[2].toLongOrNull() ?: 0L
            val startMs = (mins * 60L + secs) * 1000L
            val textStart = m.range.last + 1
            val textEnd = if (i + 1 < matches.size) matches[i + 1].range.first else trimmed.length
            val text = trimmed.substring(textStart, textEnd).trim()
            val endMs = if (i + 1 < matches.size) {
                val nm = matches[i + 1]
                ((nm.groupValues[1].toLongOrNull() ?: 0L) * 60L + (nm.groupValues[2].toLongOrNull() ?: 0L)) * 1000L
            } else {
                startMs + 5000L
            }
            if (text.isNotEmpty()) {
                out.add(BeatItem(out.size + 1, startMs, max(startMs + 500L, endMs), text))
            }
        }
        return out
    }

    private fun toMs(h: String, m: String, s: String, ms: String): Long {
        return (h.toLong() * 3600L + m.toLong() * 60L + s.toLong()) * 1000L + ms.toLong()
    }

    private fun extractRefTokens(script: String): List<String> {
        return script
            .replace(Regex("[।.,?!\"'()\\[\\]{}:;]"), " ")
            .split(Regex("\\s+"))
            .map { it.trim() }
            .filter { it.length >= 2 }
            .distinct()
    }

    private fun applyReferenceSpelling(
        line: String,
        refWords: List<Pair<String, String>>,
        refBigrams: List<Pair<String, String>>
    ): Pair<String, Int> {
        val tokens = line.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val result = mutableListOf<String>()
        var fixes = 0
        var i = 0

        while (i < tokens.size) {
            if (i + 1 < tokens.size) {
                val rawPair = "${tokens[i]} ${tokens[i + 1]}"
                val strippedPair = stripOuterPunct(rawPair)
                val normPair = normalizeDevanagariPhonetic(strippedPair.core)
                if (normPair.length >= 4) {
                    val bestSingle = findBestMatch(normPair, refWords, 0.74)
                    if (bestSingle != null && bestSingle != strippedPair.core) {
                        result.add("${strippedPair.prefix}$bestSingle${strippedPair.suffix}")
                        fixes++
                        i += 2
                        continue
                    }
                    val bestBigram = findBestMatch(normPair, refBigrams, 0.76)
                    if (bestBigram != null && bestBigram != strippedPair.core) {
                        result.add("${strippedPair.prefix}$bestBigram${strippedPair.suffix}")
                        fixes++
                        i += 2
                        continue
                    }
                }
            }

            val stripped = stripOuterPunct(tokens[i])
            val norm = normalizeDevanagariPhonetic(stripped.core)
            if (norm.length >= 3) {
                val best = findBestMatch(norm, refWords, 0.74)
                if (best != null && best != stripped.core) {
                    result.add("${stripped.prefix}$best${stripped.suffix}")
                    fixes++
                    i++
                    continue
                }
            }

            result.add(tokens[i])
            i++
        }

        return result.joinToString(" ") to fixes
    }

    private data class StrippedToken(val prefix: String, val core: String, val suffix: String)

    private fun stripOuterPunct(token: String): StrippedToken {
        val punct = setOf('।', '.', ',', '?', '!', '"', '\'', '(', ')', ':', ';')
        var s = 0
        var e = token.length
        while (s < e && token[s] in punct) s++
        while (e > s && token[e - 1] in punct) e--
        return StrippedToken(
            prefix = token.substring(0, s),
            core = token.substring(s, e),
            suffix = token.substring(e)
        )
    }

    private fun findBestMatch(
        normQuery: String,
        candidates: List<Pair<String, String>>,
        minScore: Double
    ): String? {
        var bestWord: String? = null
        var bestScore = minScore
        for ((orig, normCand) in candidates) {
            if (kotlin.math.abs(normCand.length - normQuery.length) > 3) continue
            val dist = levenshtein(normQuery, normCand)
            val maxLen = max(normQuery.length, normCand.length).coerceAtLeast(1)
            val sim = 1.0 - (dist.toDouble() / maxLen)
            if (sim > bestScore) {
                bestScore = sim
                bestWord = orig
            }
        }
        return bestWord
    }

    fun normalizeDevanagariPhonetic(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input.lowercase()) {
            when (ch) {
                ' ', '-', '_', '–', '—', '।', '.', ',', '?', '!', '\u094D', '\u093C' -> {
                }
                'ी', 'इ', 'ई' -> sb.append('ि')
                'ू', 'उ', 'ऊ' -> sb.append('ु')
                'ै', 'ए', 'ऐ' -> sb.append('े')
                'ौ', 'ओ', 'औ' -> sb.append('ो')
                'आ', 'ा' -> sb.append('ा')
                'श', 'ष' -> sb.append('स')
                'व' -> sb.append('ब')
                'ण', 'ं', 'ँ' -> sb.append('न')
                '\u095C', '\u095D' -> sb.append('ड')
                'फ' -> sb.append('प')
                'भ' -> sb.append('प')
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = min(min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[b.length]
    }
}
