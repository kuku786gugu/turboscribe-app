package com.ims.turboscribe.v5

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.provider.OpenableColumns
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

object AudioDecoderEngine {

    private const val FRAME_MS = 50L
    private const val WAVEFORM_BARS = 110

    fun resolveDisplayName(context: Context, uri: Uri): String {
        var name = "audio_clip"
        try {
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && cursor.moveToFirst()) {
                    name = cursor.getString(idx) ?: name
                }
            }
        } catch (_: Exception) {
        }
        return name
    }

    /**
     * Decodes any Android-supported audio/video file locally via MediaExtractor + MediaCodec
     * and computes adaptive RMS-energy speech segments (VAD) + waveform visualization bars.
     * Works 100% offline on long 1-2 hour files without loading the full raw PCM into RAM.
     */
    fun analyzeAudioOffline(
        context: Context,
        uri: Uri,
        trimOutroSilence: Boolean,
        onProgress: (Int) -> Unit
    ): AudioAnalysis {
        val displayName = resolveDisplayName(context, uri)
        val extractor = MediaExtractor()
        extractor.setDataSource(context, uri, null)

        var audioTrackIdx = -1
        var format: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
            if (mime.startsWith("audio/")) {
                audioTrackIdx = i
                format = f
                break
            }
        }
        if (audioTrackIdx < 0 || format == null) {
            extractor.release()
            throw IllegalArgumentException("Selected file me koi audio track nahi mila.")
        }

        extractor.selectTrack(audioTrackIdx)
        val mime = format.getString(MediaFormat.KEY_MIME)!!
        val expectedDurationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
            format.getLong(MediaFormat.KEY_DURATION)
        } else {
            0L
        }
        var sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
            format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        } else {
            16000
        }
        var channelCount = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
            format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        } else {
            1
        }

        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(format, null, null, 0)
        codec.start()

        val frameRmsList = ArrayList<Float>(4096)
        var samplesPerFrame = max(1, ((sampleRate * FRAME_MS) / 1000L).toInt())
        var sumSq = 0.0
        var frameSampleCount = 0
        var totalMonoSamples = 0L

        val bufferInfo = MediaCodec.BufferInfo()
        var sawInputEOS = false
        var sawOutputEOS = false
        var lastProgress = 0

        try {
            while (!sawOutputEOS) {
                if (!sawInputEOS) {
                    val inIdx = codec.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(
                                    inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                sawInputEOS = true
                            } else {
                                val pts = extractor.sampleTime
                                codec.queueInputBuffer(inIdx, 0, sampleSize, pts, 0)
                                extractor.advance()
                                if (expectedDurationUs > 0L) {
                                    val pct = ((pts * 85L) / expectedDurationUs).toInt().coerceIn(0, 85)
                                    if (pct >= lastProgress + 3) {
                                        lastProgress = pct
                                        onProgress(pct)
                                    }
                                }
                            }
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(bufferInfo, 10_000L)
                when {
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && bufferInfo.size > 0) {
                            outBuf.position(bufferInfo.offset)
                            outBuf.limit(bufferInfo.offset + bufferInfo.size)
                            val shortBuf = outBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                            val count = shortBuf.remaining()
                            val ch = channelCount.coerceAtLeast(1)
                            var i = 0
                            while (i < count) {
                                var mono = 0.0
                                val stepEnd = min(i + ch, count)
                                for (c in i until stepEnd) {
                                    mono += shortBuf.get(c).toDouble() / 32768.0
                                }
                                mono /= (stepEnd - i).coerceAtLeast(1)
                                sumSq += mono * mono
                                frameSampleCount++
                                totalMonoSamples++
                                if (frameSampleCount >= samplesPerFrame) {
                                    frameRmsList.add(sqrt(sumSq / frameSampleCount).toFloat())
                                    sumSq = 0.0
                                    frameSampleCount = 0
                                }
                                i += ch
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            sawOutputEOS = true
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = codec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                            sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                            channelCount = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                        samplesPerFrame = max(1, ((sampleRate * FRAME_MS) / 1000L).toInt())
                    }
                }
            }
            if (frameSampleCount > 0) {
                frameRmsList.add(sqrt(sumSq / frameSampleCount).toFloat())
            }
        } finally {
            try { codec.stop() } catch (_: Exception) {}
            try { codec.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
        }

        onProgress(92)
        val decodedDurationMs = if (totalMonoSamples > 0L && sampleRate > 0) {
            (totalMonoSamples * 1000L) / sampleRate
        } else {
            (expectedDurationUs / 1000L).coerceAtLeast(1000L)
        }

        val speechSegments = detectSpeechSegments(frameRmsList, decodedDurationMs, trimOutroSilence)
        val trimmedOutroMs = if (speechSegments.isNotEmpty()) {
            (decodedDurationMs - speechSegments.last().endMs).coerceAtLeast(0L)
        } else {
            0L
        }
        val peaks = downsampleWaveform(frameRmsList, WAVEFORM_BARS)
        onProgress(100)

        return AudioAnalysis(
            fileName = displayName,
            durationMs = decodedDurationMs,
            sampleRate = sampleRate,
            speechSegments = speechSegments,
            waveformPeaks = peaks,
            trimmedOutroMs = trimmedOutroMs
        )
    }

    private fun detectSpeechSegments(
        frames: List<Float>,
        totalDurationMs: Long,
        trimOutroSilence: Boolean
    ): List<SpeechSegment> {
        if (frames.isEmpty()) {
            return listOf(SpeechSegment(0L, totalDurationMs, 0.1f))
        }

        val sorted = frames.sorted()
        val noiseFloor = sorted[(sorted.size * 0.15).toInt().coerceIn(0, sorted.lastIndex)]
        val p85 = sorted[(sorted.size * 0.85).toInt().coerceIn(0, sorted.lastIndex)]
        val threshold = max(noiseFloor * 2.1f, (noiseFloor + (p85 - noiseFloor) * 0.18f)).coerceIn(0.008f, 0.12f)

        val rawActive = BooleanArray(frames.size) { frames[it] >= threshold }

        // Bridge short intra-word pauses <= 350ms (7 frames)
        val maxGapFrames = 7
        var i = 0
        while (i < rawActive.size) {
            if (!rawActive[i]) {
                val gapStart = i
                while (i < rawActive.size && !rawActive[i]) i++
                val gapLen = i - gapStart
                if (gapStart > 0 && i < rawActive.size && gapLen <= maxGapFrames) {
                    for (k in gapStart until i) rawActive[k] = true
                }
            } else {
                i++
            }
        }

        val segments = mutableListOf<SpeechSegment>()
        var idx = 0
        while (idx < rawActive.size) {
            if (rawActive[idx]) {
                val startIdx = idx
                var energySum = 0f
                while (idx < rawActive.size && rawActive[idx]) {
                    energySum += frames[idx]
                    idx++
                }
                val endIdx = idx
                val startMs = (startIdx * FRAME_MS).coerceAtMost(totalDurationMs)
                val endMs = (endIdx * FRAME_MS).coerceAtMost(totalDurationMs)
                val avgE = energySum / (endIdx - startIdx).coerceAtLeast(1)
                // Ignore micro clicks shorter than 180ms
                if (endMs - startMs >= 180L) {
                    segments.add(SpeechSegment(startMs, endMs, avgE))
                }
            } else {
                idx++
            }
        }

        // Outro Guard: drop very weak tail hum/music blips after a >= 2.0s pause at the end
        if (trimOutroSilence && segments.size > 1) {
            val medianEnergy = segments.map { it.avgEnergy }.sorted()[segments.size / 2]
            while (segments.size > 1) {
                val last = segments.last()
                val prev = segments[segments.size - 2]
                val gapBeforeLast = last.startMs - prev.endMs
                val isWeakOutroBlip = gapBeforeLast >= 2000L && last.durationMs <= 1600L && last.avgEnergy < medianEnergy * 0.65f
                if (isWeakOutroBlip) {
                    segments.removeAt(segments.lastIndex)
                } else {
                    break
                }
            }
        }

        return if (segments.isEmpty()) {
            listOf(SpeechSegment(0L, totalDurationMs, 0.1f))
        } else {
            segments
        }
    }

    private fun downsampleWaveform(frames: List<Float>, targetBars: Int): FloatArray {
        val result = FloatArray(targetBars)
        if (frames.isEmpty()) return result
        val maxVal = (frames.maxOrNull() ?: 1f).coerceAtLeast(0.01f)
        val bucketSize = frames.size.toFloat() / targetBars
        for (b in 0 until targetBars) {
            val s = (b * bucketSize).toInt().coerceIn(0, frames.lastIndex)
            val e = ((b + 1) * bucketSize).toInt().coerceIn(s + 1, frames.size)
            var peak = 0f
            for (k in s until e) {
                peak = max(peak, frames[k])
            }
            result[b] = (peak / maxVal).coerceIn(0.08f, 1.0f)
        }
        return result
    }

    /**
     * Exports 11-17s Hindi-safe natural-pause WAV chunks (16kHz mono PCM) for the optional
     * Whisper API mode so Whisper never hits the 448-token Hindi limit or 30s mid-word cut.
     */
    fun exportHindiSafeWavChunks(
        context: Context,
        uri: Uri,
        cacheDir: File
    ): List<Pair<File, Long>> {
        val extractor = MediaExtractor()
        extractor.setDataSource(context, uri, null)
        var trackIdx = -1
        var format: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            if ((f.getString(MediaFormat.KEY_MIME) ?: "").startsWith("audio/")) {
                trackIdx = i
                format = f
                break
            }
        }
        if (trackIdx < 0 || format == null) {
            extractor.release()
            throw IllegalArgumentException("Audio track nahi mila.")
        }
        extractor.selectTrack(trackIdx)
        val mime = format.getString(MediaFormat.KEY_MIME)!!
        var srcRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 16000
        var srcCh = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 1

        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(format, null, null, 0)
        codec.start()

        val pcm16k = ByteArrayOutputStream()
        val info = MediaCodec.BufferInfo()
        var inEos = false
        var outEos = false
        var resamplePos = 0.0

        try {
            while (!outEos) {
                if (!inEos) {
                    val inIdx = codec.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)!!
                        val sz = extractor.readSampleData(inBuf, 0)
                        if (sz < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inEos = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sz, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000L)
                if (outIdx >= 0) {
                    val outBuf = codec.getOutputBuffer(outIdx)
                    if (outBuf != null && info.size > 0) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        val sb = outBuf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                        val total = sb.remaining()
                        val ch = srcCh.coerceAtLeast(1)
                        val monoCount = total / ch
                        val ratio = srcRate.toDouble() / 16000.0
                        while (resamplePos < monoCount) {
                            val idx = resamplePos.toInt()
                            var acc = 0
                            for (c in 0 until ch) acc += sb.get(idx * ch + c).toInt()
                            val sample = (acc / ch).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                            pcm16k.write(sample.toInt() and 0xFF)
                            pcm16k.write((sample.toInt() shr 8) and 0xFF)
                            resamplePos += ratio
                        }
                        resamplePos -= monoCount
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outEos = true
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = codec.outputFormat
                    if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) srcRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) srcCh = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                }
            }
        } finally {
            try { codec.stop() } catch (_: Exception) {}
            try { codec.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
        }

        val allBytes = pcm16k.toByteArray()
        val bytesPerSec = 16000 * 2
        val minChunkBytes = 11 * bytesPerSec
        val targetChunkBytes = 14 * bytesPerSec
        val maxChunkBytes = 17 * bytesPerSec

        val outChunks = mutableListOf<Pair<File, Long>>()
        var offset = 0
        var chunkIdx = 0
        while (offset < allBytes.size) {
            val remaining = allBytes.size - offset
            val splitLen = if (remaining <= maxChunkBytes) {
                remaining
            } else {
                findQuietestSplit(allBytes, offset + minChunkBytes, min(allBytes.size, offset + maxChunkBytes), offset + targetChunkBytes) - offset
            }
            val safeLen = (splitLen / 2) * 2
            if (safeLen > bytesPerSec / 4) {
                val rms = computeBytesRms(allBytes, offset, safeLen)
                if (rms >= 0.007f) {
                    val wavFile = File(cacheDir, "ts_chunk_${chunkIdx++}.wav")
                    writeWavFile(wavFile, allBytes, offset, safeLen, 16000)
                    val startMs = (offset.toLong() * 1000L) / bytesPerSec
                    outChunks.add(wavFile to startMs)
                }
            }
            offset += max(safeLen, 2)
        }
        return outChunks
    }

    private fun findQuietestSplit(pcm: ByteArray, start: Int, end: Int, fallback: Int): Int {
        val window = 3200 // 100ms
        var bestPos = fallback
        var bestEnergy = Float.MAX_VALUE
        var p = (start / 2) * 2
        while (p + window < end) {
            val e = computeBytesRms(pcm, p, window)
            if (e < bestEnergy) {
                bestEnergy = e
                bestPos = p + window / 2
            }
            p += window
        }
        return (bestPos / 2) * 2
    }

    private fun computeBytesRms(pcm: ByteArray, offset: Int, len: Int): Float {
        var sumSq = 0.0
        var count = 0
        var i = offset
        val limit = min(pcm.size - 1, offset + len)
        while (i < limit) {
            val lo = pcm[i].toInt() and 0xFF
            val hi = pcm[i + 1].toInt()
            val sample = ((hi shl 8) or lo).toShort().toDouble() / 32768.0
            sumSq += sample * sample
            count++
            i += 2
        }
        return if (count > 0) sqrt(sumSq / count).toFloat() else 0f
    }

    private fun writeWavFile(file: File, pcm: ByteArray, offset: Int, length: Int, sampleRate: Int) {
        FileOutputStream(file).use { fos ->
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            header.put("RIFF".toByteArray(Charsets.US_ASCII))
            header.putInt(36 + length)
            header.put("WAVE".toByteArray(Charsets.US_ASCII))
            header.put("fmt ".toByteArray(Charsets.US_ASCII))
            header.putInt(16)
            header.putShort(1) // PCM
            header.putShort(1) // Mono
            header.putInt(sampleRate)
            header.putInt(sampleRate * 2)
            header.putShort(2)
            header.putShort(16)
            header.put("data".toByteArray(Charsets.US_ASCII))
            header.putInt(length)
            fos.write(header.array())
            fos.write(pcm, offset, length)
        }
    }
}
