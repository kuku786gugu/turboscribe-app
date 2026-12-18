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
import kotlin.math.min

data class AudioChunk(val file: File, val offsetSec: Double)

object AudioChunker {
    private const val TARGET_RATE = 16000
    private const val CHUNK_SECONDS = 300 // 5 minutes per WAV chunk (~9.6 MB)
    private const val MAX_SAMPLES_PER_CHUNK = TARGET_RATE * CHUNK_SECONDS

    fun extractWavChunks(
        context: Context,
        uri: Uri,
        outDir: File,
        onProgress: (String) -> Unit
    ): List<AudioChunk> {
        val extractor = MediaExtractor()
        extractor.setDataSource(context, uri, null)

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

        val chunks = mutableListOf<AudioChunk>()
        var chunkIdx = 0
        var currentSamplesInChunk = 0
        var totalSamplesWritten = 0L

        var currentFile = File(outDir, "chunk_000.wav")
        var raf = openNewWav(currentFile)

        fun rotateChunkIfNeeded() {
            if (currentSamplesInChunk >= MAX_SAMPLES_PER_CHUNK) {
                finalizeWav(raf, currentSamplesInChunk * 2)
                raf.close()
                chunks.add(AudioChunk(currentFile, (chunkIdx * CHUNK_SECONDS).toDouble()))
                chunkIdx++
                currentSamplesInChunk = 0
                currentFile = File(outDir, String.format("chunk_%03d.wav", chunkIdx))
                raf = openNewWav(currentFile)
            }
        }

        // Resampler state
        var fracPos = 0.0
        val outBuf = ByteArray(8192)
        var outBufPos = 0

        fun flushOutBuf() {
            if (outBufPos > 0) {
                raf.write(outBuf, 0, outBufPos)
                outBufPos = 0
            }
        }

        fun pushSample(s: Short) {
            val v = s.toInt()
            outBuf[outBufPos++] = (v and 0xFF).toByte()
            outBuf[outBufPos++] = ((v shr 8) and 0xFF).toByte()
            if (outBufPos >= outBuf.size) flushOutBuf()
            currentSamplesInChunk++
            totalSamplesWritten++
            if (currentSamplesInChunk >= MAX_SAMPLES_PER_CHUNK) {
                flushOutBuf()
                rotateChunkIfNeeded()
            }
        }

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

            val step = inRate.toDouble() / TARGET_RATE.toDouble()
            while (fracPos < frames.toDouble()) {
                val idx = fracPos.toInt()
                val nextIdx = min(idx + 1, frames - 1)
                val alpha = fracPos - idx
                val interpolated = (mono[idx] * (1.0 - alpha) + mono[nextIdx] * alpha).toInt()
                pushSample(interpolated.coerceIn(-32768, 32767).toShort())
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
            var lastReport = 0L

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
                            val sec = totalSamplesWritten / TARGET_RATE
                            if (sec - lastReport >= 30) {
                                lastReport = sec
                                onProgress("Decoded ${sec / 60}m ${sec % 60}s of audio...")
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
        flushOutBuf()
        if (currentSamplesInChunk > 0) {
            finalizeWav(raf, currentSamplesInChunk * 2)
            raf.close()
            chunks.add(AudioChunk(currentFile, (chunkIdx * CHUNK_SECONDS).toDouble()))
        } else {
            raf.close()
            currentFile.delete()
        }
        return chunks
    }

    private fun openNewWav(file: File): RandomAccessFile {
        val raf = RandomAccessFile(file, "rw")
        raf.setLength(0)
        raf.write(ByteArray(44))
        return raf
    }

    private fun finalizeWav(raf: RandomAccessFile, dataSize: Int) {
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(36 + dataSize)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16)
        header.putShort(1) // PCM
        header.putShort(1) // Mono
        header.putInt(TARGET_RATE)
        header.putInt(TARGET_RATE * 2)
        header.putShort(2)
        header.putShort(16)
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(dataSize)
        raf.seek(0)
        raf.write(header.array())
    }
}
