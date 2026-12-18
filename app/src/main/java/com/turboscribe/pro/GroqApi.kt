package com.turboscribe.pro

import org.json.JSONArray
import org.json.JSONObject
import java.io.DataOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

data class Segment(var start: Double, var end: Double, var text: String)

data class ProofreadResult(val segments: List<Segment>, val fixedCount: Int, val note: String = "")

object GroqApi {

    // Known Whisper phantom outro/silence hallucinations (Hindi + English)
    private val hallucinationPatterns = listOf(
        "प्रशान देखाया जाता है",
        "प्रसारण दिखाया जाता है",
        "प्रशंसक दिखाया जाता है",
        "दिखाया जाता है।",
        "सब्सक्राइब करें",
        "सब्सक्राइब करना न भूलें",
        "चैनल को सब्सक्राइब",
        "वीडियो देखने के लिए धन्यवाद",
        "देखने के लिए धन्यवाद",
        "thanks for watching",
        "thank you for watching",
        "please subscribe",
        "amara.org",
        "subtitles by"
    )

    private fun isHallucination(text: String, noSpeechProb: Double, avgLogProb: Double, compressionRatio: Double): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return true
        // Whisper itself signals high probability of no speech or repetition loop
        if (noSpeechProb >= 0.65) return true
        if (compressionRatio >= 2.4) return true
        if (avgLogProb < -1.15 && noSpeechProb >= 0.35) return true

        val lower = clean.lowercase()
        // Short phantom outro phrase
        if (clean.length <= 45) {
            for (pat in hallucinationPatterns) {
                if (lower.contains(pat.lowercase())) return true
            }
            if (clean == "धन्यवाद।" || clean == "धन्यवाद" || clean == "शुक्रिया।" || clean == "शुक्रिया") {
                if (noSpeechProb >= 0.25) return true
            }
        }
        return false
    }

    fun transcribeChunkWithGuard(
        apiKey: String,
        chunk: AudioChunk,
        isTranslate: Boolean,
        language: String?,
        modelName: String
    ): List<Segment> {
        return transcribeChunkRaw(
            apiKey = apiKey,
            wavFile = chunk.file,
            offsetSec = chunk.offsetSec,
            chunkDurSec = chunk.durationSec,
            isTranslate = isTranslate,
            language = language,
            modelName = modelName,
            temperature = "0"
        )
    }

    private fun transcribeChunkRaw(
        apiKey: String,
        wavFile: File,
        offsetSec: Double,
        chunkDurSec: Double,
        isTranslate: Boolean,
        language: String?,
        modelName: String,
        temperature: String
    ): List<Segment> {
        val endpoint = if (isTranslate) {
            "https://api.groq.com/openai/v1/audio/translations"
        } else {
            "https://api.groq.com/openai/v1/audio/transcriptions"
        }
        val model = if (isTranslate) "whisper-large-v3" else modelName

        var lastError = ""
        for (attempt in 1..6) {
            val boundary = "----TSPro" + UUID.randomUUID().toString().replace("-", "")
            val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 30000
                readTimeout = 180000
                setRequestProperty("Authorization", "Bearer $apiKey")
                setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            }

            DataOutputStream(conn.outputStream).use { out ->
                fun addField(name: String, value: String) {
                    out.writeBytes("--$boundary\r\n")
                    out.writeBytes("Content-Disposition: form-data; name=\"$name\"\r\n\r\n")
                    out.write(value.toByteArray(Charsets.UTF_8))
                    out.writeBytes("\r\n")
                }
                addField("model", model)
                addField("response_format", "verbose_json")
                addField("timestamp_granularities[]", "segment")
                addField("temperature", temperature)
                if (!isTranslate && !language.isNullOrBlank() && language != "auto") {
                    addField("language", language)
                }
                out.writeBytes("--$boundary\r\n")
                out.writeBytes("Content-Disposition: form-data; name=\"file\"; filename=\"${wavFile.name}\"\r\n")
                out.writeBytes("Content-Type: audio/wav\r\n\r\n")
                wavFile.inputStream().use { it.copyTo(out) }
                out.writeBytes("\r\n--$boundary--\r\n")
                out.flush()
            }

            val code = conn.responseCode
            val retryAfterHdr = conn.getHeaderField("Retry-After")
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            conn.disconnect()

            if (code == 429 || code in 500..599) {
                val waitSec = retryAfterHdr?.toLongOrNull()?.coerceIn(2L, 35L) ?: (attempt * 4L)
                lastError = "Groq API ($code): rate-limited/server busy"
                if (attempt < 6) {
                    try { Thread.sleep(waitSec * 1000L) } catch (_: InterruptedException) {}
                    continue
                }
                throw RuntimeException(lastError)
            }

            if (code !in 200..299) {
                val msg = try {
                    JSONObject(body).optJSONObject("error")?.optString("message") ?: body
                } catch (_: Exception) { body }
                throw RuntimeException("Groq API ($code): $msg")
            }

            val json = JSONObject(body)
            val result = mutableListOf<Segment>()
            val segs = json.optJSONArray("segments")
            if (segs != null && segs.length() > 0) {
                for (i in 0 until segs.length()) {
                    val s = segs.getJSONObject(i)
                    val txt = s.optString("text", "").trim()
                    val noSpeech = s.optDouble("no_speech_prob", 0.0)
                    val avgLogProb = s.optDouble("avg_logprob", -0.2)
                    val compRatio = s.optDouble("compression_ratio", 1.0)
                    if (!isHallucination(txt, noSpeech, avgLogProb, compRatio)) {
                        val st = s.optDouble("start", 0.0).coerceIn(0.0, chunkDurSec)
                        val en = s.optDouble("end", st + 2.0).coerceIn(st, chunkDurSec + 2.0)
                        result.add(Segment(start = st + offsetSec, end = en + offsetSec, text = txt))
                    }
                }
            } else {
                val full = json.optString("text", "").trim()
                if (!isHallucination(full, 0.0, -0.2, 1.0)) {
                    result.add(Segment(offsetSec, offsetSec + chunkDurSec, full))
                }
            }
            return result
        }
        throw RuntimeException(lastError.ifEmpty { "Groq transcription failed" })
    }

    fun proofreadSegments(
        apiKey: String,
        segments: List<Segment>,
        isHindi: Boolean,
        onBatch: (Int, Int) -> Unit
    ): ProofreadResult {
        if (segments.isEmpty()) return ProofreadResult(segments, 0)
        val fixed = segments.map { it.copy() }
        val batchSize = 15
        val totalBatches = (fixed.size + batchSize - 1) / batchSize
        var fixedCount = 0
        var lastErr = ""

        val sysPrompt = if (isHindi) {
            "You are an expert Hindi & Sanskrit proofreader for Indian fantasy/story voiceover transcripts. " +
                "Fix ONLY Hindi spelling mistakes, wrong matras, punctuation, and phonetically misheard Hindi/Sanskrit words " +
                "(examples: आस्मान भटने->आसमान फटने, बलकि->बल्कि, धर्ती->धरती, उपनते->उफनते, राक->राख, महरशी->महर्षि, रागव->राघव, मेगनाद->मेघनाद, भमर->भंवर, दमगोटू->दमघोंटू, आचारे देवदत->आचार्य देवदत्त, समराठ कालद्वज->सम्राट कालध्वज, भ्रमांड->ब्रह्मांड). " +
                "Keep 100% pure Devanagari Hindi. Do NOT translate, shorten, summarize, merge, or drop any line. " +
                "Return STRICT JSON ONLY: {\"fixes\": {\"0\": \"corrected line\", \"1\": \"corrected line\", ...}} preserving EVERY ID."
        } else {
            "You are an expert transcript proofreader. Fix ONLY spelling, grammar, and punctuation. " +
                "Do NOT translate, shorten, merge, or drop any line. " +
                "Return STRICT JSON ONLY: {\"fixes\": {\"0\": \"corrected line\", \"1\": \"corrected line\", ...}} preserving EVERY ID."
        }
        val models = listOf("llama-3.3-70b-versatile", "llama-3.1-8b-instant")

        for (b in 0 until totalBatches) {
            onBatch(b + 1, totalBatches)
            val startIdx = b * batchSize
            val endIdx = minOf(startIdx + batchSize, fixed.size)
            val itemsObj = JSONObject()
            for (i in startIdx until endIdx) {
                itemsObj.put((i - startIdx).toString(), fixed[i].text)
            }
            val userContent = JSONObject().put("items", itemsObj).toString()

            var batchSuccess = false
            for (m in models) {
                if (batchSuccess) break
                for (attempt in 1..3) {
                    try {
                        val payload = JSONObject()
                            .put("model", m)
                            .put("temperature", 0.1)
                            .put("response_format", JSONObject().put("type", "json_object"))
                            .put(
                                "messages",
                                JSONArray()
                                    .put(JSONObject().put("role", "system").put("content", sysPrompt))
                                    .put(JSONObject().put("role", "user").put("content", userContent))
                            )
                        val conn = (URL("https://api.groq.com/openai/v1/chat/completions").openConnection() as HttpURLConnection).apply {
                            requestMethod = "POST"
                            doOutput = true
                            connectTimeout = 25000
                            readTimeout = 120000
                            setRequestProperty("Authorization", "Bearer $apiKey")
                            setRequestProperty("Content-Type", "application/json")
                        }
                        conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
                        val code = conn.responseCode
                        val retryAfterHdr = conn.getHeaderField("Retry-After")
                        if (code == 429 || code in 500..599) {
                            conn.disconnect()
                            lastErr = "HTTP $code"
                            val waitSec = retryAfterHdr?.toLongOrNull()?.coerceIn(2L, 25L) ?: (attempt * 3L)
                            try { Thread.sleep(waitSec * 1000L) } catch (_: InterruptedException) {}
                            continue
                        }
                        if (code !in 200..299) {
                            lastErr = "HTTP $code"
                            conn.disconnect()
                            break
                        }
                        val respText = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                        conn.disconnect()

                        val content = JSONObject(respText)
                            .getJSONArray("choices").getJSONObject(0)
                            .getJSONObject("message").getString("content")
                        val parsed = JSONObject(content)
                        val fixesObj = parsed.optJSONObject("fixes") ?: parsed
                        val fixesArr = parsed.optJSONArray("fixes")

                        if (fixesArr != null && fixesArr.length() == (endIdx - startIdx)) {
                            for (i in 0 until fixesArr.length()) {
                                val cand = fixesArr.optString(i, "").trim()
                                val orig = fixed[startIdx + i].text
                                if (cand.isNotEmpty() && cand.length <= orig.length * 3 + 20 && cand.length >= (orig.length * 0.35).toInt()) {
                                    if (cand != orig) fixedCount++
                                    fixed[startIdx + i].text = cand
                                }
                            }
                            batchSuccess = true
                            break
                        } else {
                            var applied = 0
                            for (i in startIdx until endIdx) {
                                val key = (i - startIdx).toString()
                                val cand = fixesObj.optString(key, "").trim()
                                val orig = fixed[i].text
                                if (cand.isNotEmpty() && cand.length <= orig.length * 3 + 20 && cand.length >= (orig.length * 0.35).toInt()) {
                                    if (cand != orig) fixedCount++
                                    fixed[i].text = cand
                                    applied++
                                }
                            }
                            if (applied > 0) {
                                batchSuccess = true
                                break
                            }
                        }
                    } catch (e: Exception) {
                        lastErr = e.message ?: "parse error"
                        if (attempt < 3) {
                            try { Thread.sleep(1500L) } catch (_: InterruptedException) {}
                        }
                    }
                }
            }
            if (b + 1 < totalBatches) {
                try { Thread.sleep(500L) } catch (_: InterruptedException) {}
            }
        }
        return ProofreadResult(fixed, fixedCount, if (fixedCount == 0 && lastErr.isNotEmpty()) lastErr else "")
    }
}
