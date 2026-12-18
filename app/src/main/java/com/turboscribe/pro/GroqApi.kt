package com.turboscribe.pro

import org.json.JSONArray
import org.json.JSONObject
import java.io.DataOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

data class Segment(var start: Double, var end: Double, var text: String)

object GroqApi {
    fun transcribeChunk(
        apiKey: String,
        wavFile: File,
        offsetSec: Double,
        isTranslate: Boolean,
        language: String?,
        modelName: String
    ): List<Segment> {
        val endpoint = if (isTranslate) {
            "https://api.groq.com/openai/v1/audio/translations"
        } else {
            "https://api.groq.com/openai/v1/audio/transcriptions"
        }
        val model = if (isTranslate) "whisper-large-v3" else modelName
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
            addField("temperature", "0")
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
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
        conn.disconnect()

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
                if (txt.isNotEmpty()) {
                    result.add(
                        Segment(
                            start = s.optDouble("start", 0.0) + offsetSec,
                            end = s.optDouble("end", 0.0) + offsetSec,
                            text = txt
                        )
                    )
                }
            }
        } else {
            val full = json.optString("text", "").trim()
            if (full.isNotEmpty()) {
                result.add(Segment(offsetSec, offsetSec + 300.0, full))
            }
        }
        return result
    }

    fun proofreadSegments(
        apiKey: String,
        segments: List<Segment>,
        isHindi: Boolean,
        onBatch: (Int, Int) -> Unit
    ): List<Segment> {
        if (segments.isEmpty()) return segments
        val fixed = segments.map { it.copy() }
        val batchSize = 25
        val totalBatches = (fixed.size + batchSize - 1) / batchSize
        val sysPrompt = if (isHindi) {
            "You are an expert Hindi & Sanskrit proofreader for story voiceover transcripts. " +
                "Fix ONLY spelling mistakes, matras, punctuation, and misheard Hindi/Sanskrit words " +
                "(e.g., अदभूती -> अद्भुत, आचारे देवदध -> आचार्य देवदत्त, काल त्वज -> काल ध्वज, कन्दे -> कंधे). " +
                "Keep pure Devanagari script. Do NOT translate, summarize, merge, or split items. " +
                "Return STRICT JSON ONLY: {\"fixes\": [\"fixed 0\", \"fixed 1\", ...]} with EXACT same array length."
        } else {
            "You are an expert transcript proofreader. Fix ONLY spelling, grammar, and punctuation. " +
                "Do NOT translate, merge, or split items. " +
                "Return STRICT JSON ONLY: {\"fixes\": [\"fixed 0\", \"fixed 1\", ...]} with EXACT same array length."
        }
        val models = listOf("llama-3.3-70b-versatile", "llama-3.1-8b-instant")

        for (b in 0 until totalBatches) {
            onBatch(b + 1, totalBatches)
            val startIdx = b * batchSize
            val endIdx = minOf(startIdx + batchSize, fixed.size)
            val itemsArr = JSONArray()
            for (i in startIdx until endIdx) {
                itemsArr.put(JSONObject().put("id", i - startIdx).put("text", fixed[i].text))
            }
            val userContent = JSONObject().put("items", itemsArr).toString()

            for (m in models) {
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
                    if (conn.responseCode !in 200..299) {
                        conn.disconnect()
                        continue
                    }
                    val respText = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    conn.disconnect()
                    val content = JSONObject(respText)
                        .getJSONArray("choices").getJSONObject(0)
                        .getJSONObject("message").getString("content")
                    val fixes = JSONObject(content).optJSONArray("fixes")
                    if (fixes != null && fixes.length() == (endIdx - startIdx)) {
                        for (i in 0 until fixes.length()) {
                            val c = fixes.optString(i, "").trim()
                            if (c.isNotEmpty()) fixed[startIdx + i].text = c
                        }
                        break
                    }
                } catch (_: Exception) {
                }
            }
        }
        return fixed
    }
}
