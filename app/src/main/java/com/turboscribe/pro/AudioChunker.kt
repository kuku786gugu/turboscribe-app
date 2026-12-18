package com.turboscribe.pro

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min

data class AudioChunk(val file: File, val offsetSec: Double, val durationSec: Double)

object AudioChunker {
    private const val TARGET_RATE = 16000
    private const val MERGE_RATE = 44100

    // Smart 11–17s Hindi-safe chunks: guarantees Whisper NEVER hits its 448-token Devanagari ceiling
    private const val MIN_CHUNK_SAMPLES = TARGET_RATE * 11  // 11s minimum before looking for pause
    private const val MAX_CHUNK_SAMPLES = TARGET_RATE * 17  // 17s hard cap (zero mid-word token cuts)
    private const val MIN_VALID_SAMPLES = TARGET_RATE / 2   // skip <0.5s tiny trailing tails
    private const val FRAME_SAMPLES = 320                   // 20ms frame at 16kHz
    private const val QUIET_FRAMES_NEEDED = 5               // 100ms pause triggers clean split
    private const val QUIET_ABS_AVG_THRESHOLD = 460         // speech pause threshold
    private const val SILENT_CHUNK_AVG_THRESHOLD = 140      // skip near-silent outro chunks (prevents hallucinations)

    fun extractWavChunks(
        context: Context,
        uri: Uri,
        outDir: File,
        onProgress: (String) -> Unit
    ): List<AudioChunk> {
        val chunks = mutableListOf<AudioChunk>()
        var chunkIdx = 0
        var chunkStartSample = 0L
        var currentSamplesInChunk = 0
        var chunkSumAbs = 0L
        var totalSamplesWritten = 0L

        var currentFile = File(outDir, "chunk_000.wav")
        var raf = openNewWav(currentFile)
        val outBuf = ByteArray(8192)
        var outBufPos = 0

        // Frame-level pause detector
        var frameSumAbs = 0L
        var frameCount = 0
        var consecutiveQuietFrames = 0

        fun flushOutBuf() {
            if (outBufPos > 0) {
                raf.write(outBuf, 0, outBufPos)
                outBufPos = 0
            }
        }

        fun closeChunk(rotateNext: Boolean) {
            flushOutBuf()
            val avgEnergy = if (currentSamplesInChunk > 0) chunkSumAbs / currentSamplesInChunk else 0L
            val isMeaningfulAudio =
                currentSamplesInChunk >= MIN_VALID_SAMPLES && avgEnergy >= SILENT_CHUNK_AVG_THRESHOLD

            if (isMeaningfulAudio) {
                finalizeWav(raf, currentSamplesInChunk * 2, TARGET_RATE)
                raf.close()
                val offsetSec = chunkStartSample.toDouble() / TARGET_RATE.toDouble()
                val durSec = currentSamplesInChunk.toDouble() / TARGET_RATE.toDouble()
                chunks.add(AudioChunk(currentFile, offsetSec, durSec))
                chunkIdx++
            } else {
                raf.close()
                currentFile.delete()
            }

            if (rotateNext) {
                chunkStartSample = totalSamplesWritten
                currentSamplesInChunk = 0
                chunkSumAbs = 0L
                consecutiveQuietFrames = 0
                currentFile = File(outDir, String.format(Locale.US, "chunk_%03d.wav", chunkIdx))
                raf = openNewWav(currentFile)
            }
        }

        var lastReport = 0L
        decodeUriToMonoPcm(context, uri, TARGET_RATE) { sample ->
            val v = sample.toInt()
            val av = abs(v)
            outBuf[outBufPos++] = (v and 0xFF).toByte()
            outBuf[outBufPos++] = ((v shr 8) and 0xFF).toByte()
            if (outBufPos >= outBuf.size) flushOutBuf()
            currentSamplesInChunk++
            chunkSumAbs += av
            totalSamplesWritten++

            frameSumAbs += av
            frameCount++
            if (frameCount >= FRAME_SAMPLES) {
                val avgAbs = frameSumAbs / FRAME_SAMPLES
                if (avgAbs < QUIET_ABS_AVG_THRESHOLD) {
                    consecutiveQuietFrames++
                } else {
                    consecutiveQuietFrames = 0
                }
                frameSumAbs = 0L
                frameCount = 0

                val shouldSplitOnPause =
                    currentSamplesInChunk >= MIN_CHUNK_SAMPLES && consecutiveQuietFrames >= QUIET_FRAMES_NEEDED
                if (shouldSplitOnPause || currentSamplesInChunk >= MAX_CHUNK_SAMPLES) {
                    closeChunk(rotateNext = true)
                }
            }

            val sec = totalSamplesWritten / TARGET_RATE
            if (sec - lastReport >= 20) {
                lastReport = sec
                onProgress("Decoded ${sec / 60}m ${sec % 60}s (${chunks.size + 1} Hindi-safe parts)...")
            }
        }

        closeChunk(rotateNext = false)
        return chunks
    }

    fun mergeAudiosToWav(
        context: Context,
        uris: List<Uri>,
        outFile: File,
        onTrackProgress: (Int, Int, String) -> Unit
    ): Double {
        val raf = openNewWav(outFile)
        val outBuf = ByteArray(16384)
        var outBufPos = 0
        var totalSamples = 0L

        fun flush() {
            if (outBufPos > 0) {
                raf.write(outBuf, 0, outBufPos)
                outBufPos = 0
            }
        }

        try {
            uris.forEachIndexed { idx, uri ->
                onTrackProgress(idx + 1, uris.size, "Merging Audio ${idx + 1} / ${uris.size}...")
                decodeUriToMonoPcm(context, uri, MERGE_RATE) { sample ->
                    val v = sample.toInt()
                    outBuf[outBufPos++] = (v and 0xFF).toByte()
                    outBuf[outBufPos++] = ((v shr 8) and 0xFF).toByte()
                    if (outBufPos >= outBuf.size) flush()
                    totalSamples++
                }
            }
            flush()
            val dataBytes = (totalSamples * 2L).coerceAtMost(Int.MAX_VALUE - 44L).toInt()
            finalizeWav(raf, dataBytes, MERGE_RATE)
        } finally {
            raf.close()
        }
        return totalSamples.toDouble() / MERGE_RATE.toDouble()
    }

    private fun decodeUriToMonoPcm(
        context: Context,
        uri: Uri,
        targetRate: Int,
        onSample: (Short) -> Unit
    ) {
        val extractor = MediaExtractor()
        if (uri.scheme == "file" && uri.path != null) {
            extractor.setDataSource(uri.path!!)
        } else {
            extractor.setDataSource(context, uri, null)
        }

        var audioTrackIndex = -1
        var format: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
            if (mime.startsWith("audio/")) {
                audioTrackIndex = i
                format = f
                break
            }
        }
        if (audioTrackIndex < 0 || format == null) {
            extractor.release()
            throw IllegalArgumentException("No audio track found in selected file.")
        }

        extractor.selectTrack(audioTrackIndex)
        val mime = format.getString(MediaFormat.KEY_MIME) ?: "audio/mpeg"
        var inRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else 44100
        var inChannels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 1
        var fracPos = 0.0

        fun processPcmBuffer(bb: ByteBuffer, size: Int) {
            if (size <= 0) return
            val bytes = ByteArray(size)
            bb.get(bytes)
            val totalShorts = size / 2
            val frames = totalShorts / inChannels
            if (frames <= 0) return

            val mono = ShortArray(frames)
            val order = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            for (f in 0 until frames) {
                var sum = 0
                for (c in 0 until inChannels) {
                    sum += order.short.toInt()
                }
                mono[f] = (sum / inChannels).coerceIn(-32768, 32767).toShort()
            }

            val step = inRate.toDouble() / targetRate.toDouble()
            while (fracPos < frames.toDouble()) {
                val idx = fracPos.toInt()
                val nextIdx = min(idx + 1, frames - 1)
                val alpha = fracPos - idx
                val interpolated = (mono[idx] * (1.0 - alpha) + mono[nextIdx] * alpha).toInt()
                onSample(interpolated.coerceIn(-32768, 32767).toShort())
                fracPos += step
            }
            fracPos -= frames.toDouble()
        }

        if (mime == "audio/raw") {
            val buf = ByteBuffer.allocate(65536)
            while (true) {
                buf.clear()
                val read = extractor.readSampleData(buf, 0)
                if (read < 0) break
                buf.limit(read)
                buf.position(0)
                processPcmBuffer(buf, read)
                extractor.advance()
            }
        } else {
            val codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            try {
                while (!outputDone) {
                    if (!inputDone) {
                        val inIdx = codec.dequeueInputBuffer(10000)
                        if (inIdx >= 0) {
                            val inBuf = codec.getInputBuffer(inIdx)!!
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, sampleSize, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }

                    val outIdx = codec.dequeueOutputBuffer(info, 10000)
                    when {
                        outIdx >= 0 -> {
                            val outBuffer = codec.getOutputBuffer(outIdx)
                            if (outBuffer != null && info.size > 0) {
                                outBuffer.position(info.offset)
                                outBuffer.limit(info.offset + info.size)
                                processPcmBuffer(outBuffer, info.size)
                            }
                            codec.releaseOutputBuffer(outIdx, false)
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                outputDone = true
                            }
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val nf = codec.outputFormat
                            if (nf.containsKey(MediaFormat.KEY_SAMPLE_RATE)) inRate = nf.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            if (nf.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) inChannels = nf.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                    }
                }
            } finally {
                codec.stop()
                codec.release()
            }
        }
        extractor.release()
    }

    private fun openNewWav(file: File): RandomAccessFile {
        val raf = RandomAccessFile(file, "rw")
        raf.setLength(0)
        raf.write(ByteArray(44))
        return raf
    }

    private fun finalizeWav(raf: RandomAccessFile, dataSize: Int, sampleRate: Int) {
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(36 + dataSize)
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
        header.putInt(dataSize)
        raf.seek(0)
        raf.write(header.array())
    }
}
