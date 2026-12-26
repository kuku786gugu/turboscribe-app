package com.ims.turboscribe.v5

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

object AudioMergerEngine {

    const val TARGET_SAMPLE_RATE = 44100
    private const val TARGET_CHANNELS = 1
    private const val BITS_PER_SAMPLE = 16

    fun probeClipMetadata(context: Context, uri: Uri): MergeClipItem {
        val name = AudioDecoderEngine.resolveDisplayName(context, uri)
        var durMs = 0L
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            durMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: Exception) {
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }
        return MergeClipItem(uri = uri, displayName = name, durationMs = durMs)
    }

    /**
     * Streams multiple audio/video clips (any mix of MP3, WAV, M4A, AAC, OGG, MP4, any sample rate)
     * directly to a single lossless 44.1kHz 16-bit Studio Mono WAV file on disk.
     * Zero RAM overflow even on 60-120 minute merged episodes.
     */
    fun mergeClipsToStudioWav(
        context: Context,
        clips: List<MergeClipItem>,
        gapMs: Long,
        outputFile: File,
        onProgress: (Int, String) -> Unit
    ): Long {
        if (clips.isEmpty()) throw IllegalArgumentException("Kam se kam 1 audio clip add karein.")
        if (outputFile.exists()) outputFile.delete()

        var totalDataBytes = 0L
        val silenceBytesCount = if (gapMs > 0L) {
            ((TARGET_SAMPLE_RATE.toLong() * gapMs / 1000L) * 2L).toInt()
        } else {
            0
        }
        val silenceChunk = if (silenceBytesCount > 0) ByteArray(min(silenceBytesCount, 16384)) else ByteArray(0)

        BufferedOutputStream(FileOutputStream(outputFile), 65536).use { out ->
            // Write 44-byte placeholder WAV header
            out.write(buildWavHeader(0L))

            for ((index, clip) in clips.withIndex()) {
                val basePct = (index * 95) / clips.size
                onProgress(basePct.coerceAtLeast(2), "Merging clip ${index + 1}/${clips.size}: ${clip.displayName}")
                totalDataBytes += decodeAndStreamClipToPcm44k(context, clip.uri, out)

                // Insert optional breath/pause silence between clips (not after last clip)
                if (silenceBytesCount > 0 && index < clips.lastIndex) {
                    var rem = silenceBytesCount
                    while (rem > 0) {
                        val toWrite = min(rem, silenceChunk.size)
                        out.write(silenceChunk, 0, toWrite)
                        totalDataBytes += toWrite
                        rem -= toWrite
                    }
                }
            }
            out.flush()
        }

        // Patch exact RIFF and data chunk sizes in the 44-byte header
        RandomAccessFile(outputFile, "rw").use { raf ->
            raf.seek(0L)
            raf.write(buildWavHeader(totalDataBytes))
        }

        onProgress(100, "Merge complete!")
        val bytesPerSec = TARGET_SAMPLE_RATE.toLong() * TARGET_CHANNELS * (BITS_PER_SAMPLE / 8)
        return (totalDataBytes * 1000L) / bytesPerSec.coerceAtLeast(1L)
    }

    private fun decodeAndStreamClipToPcm44k(
        context: Context,
        uri: Uri,
        out: BufferedOutputStream
    ): Long {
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
            throw IllegalArgumentException("Clip me audio track nahi mila.")
        }

        extractor.selectTrack(trackIdx)
        val mime = format.getString(MediaFormat.KEY_MIME)!!
        var srcRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else TARGET_SAMPLE_RATE
        var srcCh = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 1

        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(format, null, null, 0)
        codec.start()

        val info = MediaCodec.BufferInfo()
        var inEos = false
        var outEos = false
        var resamplePos = 0.0
        var writtenBytes = 0L

        try {
            while (!outEos) {
                if (!inEos) {
                    val inIdx = codec.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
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
                        val monoFrames = total / ch
                        val ratio = srcRate.toDouble() / TARGET_SAMPLE_RATE.toDouble()

                        while (resamplePos < monoFrames) {
                            val idx = resamplePos.toInt()
                            val nextIdx = min(idx + 1, monoFrames - 1)
                            val frac = resamplePos - idx

                            var s0 = 0.0
                            var s1 = 0.0
                            for (c in 0 until ch) {
                                s0 += sb.get(idx * ch + c).toDouble()
                                s1 += sb.get(nextIdx * ch + c).toDouble()
                            }
                            s0 /= ch
                            s1 /= ch
                            val interp = (s0 + (s1 - s0) * frac)
                                .toInt()
                                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())

                            out.write(interp and 0xFF)
                            out.write((interp shr 8) and 0xFF)
                            writtenBytes += 2L
                            resamplePos += ratio
                        }
                        resamplePos -= monoFrames
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outEos = true
                    }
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

        return writtenBytes
    }

    private fun buildWavHeader(dataSize: Long): ByteArray {
        val safeData = dataSize.coerceAtMost(Int.MAX_VALUE.toLong() - 36L).toInt()
        val byteRate = TARGET_SAMPLE_RATE * TARGET_CHANNELS * (BITS_PER_SAMPLE / 8)
        val blockAlign = (TARGET_CHANNELS * (BITS_PER_SAMPLE / 8)).toShort()
        val buf = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray(Charsets.US_ASCII))
        buf.putInt(36 + safeData)
        buf.put("WAVE".toByteArray(Charsets.US_ASCII))
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putInt(16)
        buf.putShort(1) // PCM
        buf.putShort(TARGET_CHANNELS.toShort())
        buf.putInt(TARGET_SAMPLE_RATE)
        buf.putInt(byteRate)
        buf.putShort(blockAlign)
        buf.putShort(BITS_PER_SAMPLE.toShort())
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putInt(safeData)
        return buf.array()
    }
}
