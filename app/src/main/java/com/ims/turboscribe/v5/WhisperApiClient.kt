package com.ims.turboscribe.v5

import org.json.JSONObject
import java.io.BufferedReader
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

object WhisperApiClient {

    fun transcribeChunk(wavFile: File, offsetMs: Long, apiKey: String): List<BeatItem> {
        val isGroq = apiKey.trim().startsWith("gsk_")
        val endpoint = if (isGroq) {
            "https://api.groq.com/openai/v1/audio/transcriptions"
        } else {
            "https://api.openai.com/v1/audio/transcriptions"
        }
        val model = if (isGroq) "whisper-large-v3-turbo" else "whisper-1"

        val boundary = "----TurboScribeV5Boundary${System.currentTimeMillis()}"
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 25_000
            readTimeout = 60_000
            setRequestProperty("Authorization", "Bearer ${apiKey.trim()}")
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        }

        DataOutputStream(conn.outputStream).use { out ->
            writeFormField(out, boundary, "model", model)
            writeFormField(out, boundary, "language", "hi")
            writeFormField(out, boundary, "response_format", "verbose_json")
            writeFormField(out, boundary, "temperature", "0")

            out.writeBytes("--$boundary\r\n")
            out.writeBytes("Content-Disposition: form-data; name=\"file\"; filename=\"${wavFile.name}\"\r\n")
            out.writeBytes("Content-Type: audio/wav\r\n\r\n")
            FileInputStream(wavFile).use { fis ->
                val buf = ByteArray(8192)
                var r: Int
                while (fis.read(buf).also { r = it } != -1) {
                    out.write(buf, 0, r)
                }
            }
            out.writeBytes("\r\n--$boundary--\r\n")
            out.flush()
        }

        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val responseBody = BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
        conn.disconnect()

        if (code !in 200..299) {
            throw RuntimeException("Whisper API Error ($code): ${responseBody.take(180)}")
        }

        val root = JSONObject(responseBody)
        val outBeats = mutableListOf<BeatItem>()
        val segments = root.optJSONArray("segments")
        if (segments != null && segments.length() > 0) {
            for (i in 0 until segments.length()) {
                val seg = segments.getJSONObject(i)
                val text = seg.optString("text", "").trim()
                val noSpeech = seg.optDouble("no_speech_prob", 0.0)
                val compRatio = seg.optDouble("compression_ratio", 1.0)
                if (text.isEmpty() || noSpeech > 0.65 || compRatio > 2.4 || HindiAutoFixEngine.isOutroHallucination(text)) {
                    continue
                }
                val sMs = offsetMs + (seg.optDouble("start", 0.0) * 1000.0).toLong()
                val eMs = offsetMs + (seg.optDouble("end", 3.0) * 1000.0).toLong()
                outBeats.add(
                    BeatItem(
                        index = outBeats.size + 1,
                        startMs = sMs,
                        endMs = maxOf(sMs + 500L, eMs),
                        text = text,
                        emotionTag = ScriptAlignerEngine.classifyEmotionTag(text)
                    )
                )
            }
        } else {
            val fullText = root.optString("text", "").trim()
            if (fullText.isNotEmpty() && !HindiAutoFixEngine.isOutroHallucination(fullText)) {
                outBeats.add(
                    BeatItem(
                        index = 1,
                        startMs = offsetMs,
                        endMs = offsetMs + 5000L,
                        text = fullText,
                        emotionTag = ScriptAlignerEngine.classifyEmotionTag(fullText)
                    )
                )
            }
        }
        return outBeats
    }

    private fun writeFormField(out: DataOutputStream, boundary: String, name: String, value: String) {
        out.writeBytes("--$boundary\r\n")
        out.writeBytes("Content-Disposition: form-data; name=\"$name\"\r\n\r\n")
        out.write(value.toByteArray(Charsets.UTF_8))
        out.writeBytes("\r\n")
    }
}
