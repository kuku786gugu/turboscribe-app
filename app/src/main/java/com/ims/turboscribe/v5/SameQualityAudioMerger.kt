package com.ims.turboscribe.v5

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class MergeResult(
    val success: Boolean,
    val fileName: String = "",
    val formatLabel: String = "",
    val sizeBytes: Long = 0L,
    val error: String = ""
)

object SameQualityAudioMerger {

    fun getDisplayName(context: Context, uri: Uri): String {
        var name = "audio"
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) name = c.getString(idx) ?: name
            }
        }
        return name
    }

    private fun detectExt(name: String, mime: String?): String {
        val lower = name.lowercase(Locale.US)
        return when {
            lower.endsWith(".mp3") || mime == "audio/mpeg" -> "mp3"
            lower.endsWith(".m4a") || lower.endsWith(".mp4") || lower.endsWith(".aac") ||
                mime == "audio/mp4" || mime == "audio/mp4a-latm" -> "m4a"
            lower.endsWith(".wav") || mime == "audio/wav" || mime == "audio/x-wav" -> "wav"
            else -> lower.substringAfterLast('.', "other")
        }
    }

    fun merge(context: Context, uris: List<Uri>, customName: String?): MergeResult {
        if (uris.size < 2) {
            return MergeResult(false, error = "Select at least 2 audio files to merge.")
        }
        return try {
            val exts = uris.map { uri ->
                val name = getDisplayName(context, uri)
                val mime = context.contentResolver.getType(uri)
                detectExt(name, mime)
            }
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val baseName = (customName?.trim()?.replace(Regex("[^a-zA-Z0-9_\-]"), "_")
                ?.takeIf { it.isNotEmpty() } ?: "IMS_Merged_$stamp")

            val allSame = exts.distinct().size == 1
            val kind = if (allSame) exts.first() else "mixed"

            when (kind) {
                "mp3" -> mergeMp3Direct(context, uris, "$baseName.mp3")
                "m4a" -> mergeM4aDirect(context, uris, "$baseName.m4a")
                "wav" -> mergeWavDirect(context, uris, "$baseName.wav")
                else -> mergeMixedLosslessWav(context, uris, "$baseName.wav")
            }
        } catch (e: Exception) {
            MergeResult(false, error = e.message ?: "Merge failed")
        }
    }

    private fun saveFileToDownloads(context: Context, tempFile: File, fileName: String, mimeType: String): Long {
        val size = tempFile.length()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
            val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Could not create Downloads entry")
            context.contentResolver.openOutputStream(uri)?.use { out ->
                FileInputStream(tempFile).use { inp -> inp.copyTo(out) }
            } ?: throw IllegalStateException("Could not open Downloads output stream")
        } else {
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            dir.mkdirs()
            val dest = File(dir, fileName)
            FileInputStream(tempFile).use { inp ->
                FileOutputStream(dest).use { out -> inp.copyTo(out) }
            }
        }
        return size
    }

    /** Direct bit-for-bit MP3 frame join (0% quality drop, strips ID3v2/ID3v1 tags). */
    private fun mergeMp3Direct(context: Context, uris: List<Uri>, outName: String): MergeResult {
        val tmp = File(context.cacheDir, outName)
        FileOutputStream(tmp).use { out ->
            for (uri in uris) {
                val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IllegalStateException("Cannot read MP3 input")
                var start = 0
                var end = bytes.size
                // Strip ID3v2 header
                if (end > 10 && bytes[0] == 'I'.code.toByte() && bytes[1] == 'D'.code.toByte() && bytes[2] == '3'.code.toByte()) {
                    val tagSize = ((bytes[6].toInt() and 0x7F) shl 21) or
                        ((bytes[7].toInt() and 0x7F) shl 14) or
                        ((bytes[8].toInt() and 0x7F) shl 7) or
                        (bytes[9].toInt() and 0x7F)
                    start = minOf(end, 10 + tagSize)
                }
                // Strip ID3v1 footer (128 bytes starting with TAG)
                if (end - start > 128 &&
                    bytes[end - 128] == 'T'.code.toByte() &&
                    bytes[end - 127] == 'A'.code.toByte() &&
                    bytes[end - 126] == 'G'.code.toByte()
                ) {
                    end -= 128
                }
                // Align to first MPEG sync frame (0xFF 0xE0)
                while (start + 1 < end && !((bytes[start].toInt() and 0xFF) == 0xFF && (bytes[start + 1].toInt() and 0xE0) == 0xE0)) {
                    start++
                }
                if (end > start) {
                    out.write(bytes, start, end - start)
                }
            }
        }
        val size = saveFileToDownloads(context, tmp, outName, "audio/mpeg")
        tmp.delete()
        return MergeResult(true, outName, "MP3 Bit-for-Bit (0% Quality Drop)", size)
    }

    /** Direct bit-for-bit M4A/AAC join via MediaExtractor + MediaMuxer (no re-encoding). */
    private fun mergeM4aDirect(context: Context, uris: List<Uri>, outName: String): MergeResult {
        val tmp = File(context.cacheDir, outName)
        if (tmp.exists()) tmp.delete()
        var muxer: MediaMuxer? = null
        try {
            var trackIndex = -1
            var ptsOffsetUs = 0L
            val buf = ByteBuffer.allocate(512 * 1024)
            val info = MediaCodec.BufferInfo()

            for (uri in uris) {
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(context, uri, null)
                    var audioTrack = -1
                    var format: MediaFormat? = null
                    for (i in 0 until extractor.trackCount) {
                        val f = extractor.getTrackFormat(i)
                        val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
                        if (mime.startsWith("audio/")) {
                            audioTrack = i
                            format = f
                            break
                        }
                    }
                    if (audioTrack < 0 || format == null) {
                        throw IllegalStateException("No audio track found in M4A file")
                    }
                    extractor.selectTrack(audioTrack)
                    if (muxer == null) {
                        muxer = MediaMuxer(tmp.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                        trackIndex = muxer.addTrack(format)
                        muxer.start()
                    }
                    var lastSampleUs = 0L
                    var sampleStepUs = 21333L
                    var prevUs = -1L
                    while (true) {
                        val size = extractor.readSampleData(buf, 0)
                        if (size < 0) break
                        val sampleTime = extractor.sampleTime
                        if (prevUs >= 0 && sampleTime > prevUs) {
                            sampleStepUs = sampleTime - prevUs
                        }
                        prevUs = sampleTime
                        lastSampleUs = maxOf(lastSampleUs, sampleTime)
                        info.offset = 0
                        info.size = size
                        info.presentationTimeUs = ptsOffsetUs + sampleTime
                        info.flags = extractor.sampleFlags
                        muxer.writeSampleData(trackIndex, buf, info)
                        extractor.advance()
                    }
                    ptsOffsetUs += lastSampleUs + sampleStepUs
                } finally {
                    extractor.release()
                }
            }
            muxer?.stop()
        } catch (e: Exception) {
            tmp.delete()
            // Fallback to lossless WAV if M4A codecs differ across files
            return mergeMixedLosslessWav(context, uris, outName.replace(".m4a", ".wav"))
        } finally {
            try { muxer?.release() } catch (_: Exception) {}
        }
        val size = saveFileToDownloads(context, tmp, outName, "audio/mp4")
        tmp.delete()
        return MergeResult(true, outName, "M4A/AAC Direct Mux (0% Quality Drop)", size)
    }

    private data class WavInfo(val sampleRate: Int, val channels: Int, val bitsPerSample: Int, val dataOffset: Int, val dataSize: Int)

    private fun parseWavHeader(bytes: ByteArray): WavInfo? {
        if (bytes.size < 44) return null
        if (String(bytes, 0, 4) != "RIFF" || String(bytes, 8, 4) != "WAVE") return null
        var pos = 12
        var sampleRate = 44100
        var channels = 2
        var bits = 16
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4)
            val sz = ByteBuffer.wrap(bytes, pos + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
            if (id == "fmt " && pos + 8 + 16 <= bytes.size) {
                val bb = ByteBuffer.wrap(bytes, pos + 8, 16).order(ByteOrder.LITTLE_ENDIAN)
                bb.short // format
                channels = bb.short.toInt()
                sampleRate = bb.int
                bb.int // byteRate
                bb.short // blockAlign
                bits = bb.short.toInt()
            } else if (id == "data") {
                val dataSize = minOf(sz, bytes.size - (pos + 8))
                return WavInfo(sampleRate, channels, bits, pos + 8, dataSize)
            }
            pos += 8 + sz + (sz and 1)
        }
        return null
    }

    private fun writeWavHeader(out: OutputStream, dataSize: Long, sampleRate: Int, channels: Int, bits: Int) {
        val byteRate = sampleRate * channels * bits / 8
        val blockAlign = channels * bits / 8
        val bb = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray())
        bb.putInt((36 + dataSize).toInt())
        bb.put("WAVE".toByteArray())
        bb.put("fmt ".toByteArray())
        bb.putInt(16)
        bb.putShort(1)
        bb.putShort(channels.toShort())
        bb.putInt(sampleRate)
        bb.putInt(byteRate)
        bb.putShort(blockAlign.toShort())
        bb.putShort(bits.toShort())
        bb.put("data".toByteArray())
        bb.putInt(dataSize.toInt())
        out.write(bb.array())
    }

    /** Direct bit-for-bit WAV join keeping exact original Hz & channels. */
    private fun mergeWavDirect(context: Context, uris: List<Uri>, outName: String): MergeResult {
        val parsed = mutableListOf<Pair<ByteArray, WavInfo>>()
        for (uri in uris) {
            val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: throw IllegalStateException("Cannot read WAV input")
            val info = parseWavHeader(bytes) ?: return mergeMixedLosslessWav(context, uris, outName)
            parsed.add(bytes to info)
        }
        val first = parsed.first().second
        val sameSpec = parsed.all { (_, info) ->
            info.sampleRate == first.sampleRate && info.channels == first.channels && info.bitsPerSample == first.bitsPerSample
        }
        if (!sameSpec) {
            return mergeMixedLosslessWav(context, uris, outName)
        }
        val totalData = parsed.sumOf { it.second.dataSize.toLong() }
        val tmp = File(context.cacheDir, outName)
        FileOutputStream(tmp).use { out ->
            writeWavHeader(out, totalData, first.sampleRate, first.channels, first.bitsPerSample)
            for ((bytes, info) in parsed) {
                out.write(bytes, info.dataOffset, info.dataSize)
            }
        }
        val size = saveFileToDownloads(context, tmp, outName, "audio/wav")
        tmp.delete()
        val chLabel = if (first.channels == 2) "Stereo" else "Mono"
        return MergeResult(true, outName, "WAV ${first.sampleRate}Hz $chLabel (0% Quality Drop)", size)
    }

    /** Mixed-format fallback: decode to highest original sample rate & channels lossless WAV. */
    private fun mergeMixedLosslessWav(context: Context, uris: List<Uri>, outName: String): MergeResult {
        data class DecodedPcm(val pcm: ByteArray, val sampleRate: Int, val channels: Int)
        val clips = mutableListOf<DecodedPcm>()
        var targetRate = 44100
        var targetChannels = 1

        for (uri in uris) {
            val dec = decodeToPcm16(context, uri)
            clips.add(DecodedPcm(dec.first, dec.second, dec.third))
            if (dec.second > targetRate) targetRate = dec.second
            if (dec.third > targetChannels) targetChannels = dec.third
        }
        targetChannels = minOf(2, maxOf(1, targetChannels))

        val pcmAll = ByteArrayOutputStream()
        for (clip in clips) {
            val converted = convertPcm16(clip.pcm, clip.sampleRate, clip.channels, targetRate, targetChannels)
            pcmAll.write(converted)
        }
        val finalPcm = pcmAll.toByteArray()
        val tmp = File(context.cacheDir, outName)
        FileOutputStream(tmp).use { out ->
            writeWavHeader(out, finalPcm.size.toLong(), targetRate, targetChannels, 16)
            out.write(finalPcm)
        }
        val size = saveFileToDownloads(context, tmp, outName, "audio/wav")
        tmp.delete()
        val chLabel = if (targetChannels == 2) "Stereo" else "Mono"
        return MergeResult(true, outName, "Mixed Lossless WAV (${targetRate}Hz $chLabel)", size)
    }

    private fun decodeToPcm16(context: Context, uri: Uri): Triple<ByteArray, Int, Int> {
        val extractor = MediaExtractor()
        val out = ByteArrayOutputStream()
        var sampleRate = 44100
        var channels = 2
        try {
            extractor.setDataSource(context, uri, null)
            var trackIdx = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("audio/")) {
                    trackIdx = i
                    format = f
                    break
                }
            }
            if (trackIdx < 0 || format == null) throw IllegalStateException("Unsupported audio file")
            extractor.selectTrack(trackIdx)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)

            val codec = MediaCodec.createDecoderByType(mime)
            try {
                codec.configure(format, null, null, 0)
                codec.start()
                val info = MediaCodec.BufferInfo()
                var inputDone = false
                var outputDone = false
                while (!outputDone) {
                    if (!inputDone) {
                        val inIdx = codec.dequeueInputBuffer(10000)
                        if (inIdx >= 0) {
                            val inBuf = codec.getInputBuffer(inIdx)!!
                            val sz = extractor.readSampleData(inBuf, 0)
                            if (sz < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(inIdx, 0, sz, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                    val outIdx = codec.dequeueOutputBuffer(info, 10000)
                    when {
                        outIdx >= 0 -> {
                            val outBuf = codec.getOutputBuffer(outIdx)!!
                            val chunk = ByteArray(info.size)
                            outBuf.position(info.offset)
                            outBuf.get(chunk)
                            out.write(chunk)
                            codec.releaseOutputBuffer(outIdx, false)
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                outputDone = true
                            }
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val nf = codec.outputFormat
                            if (nf.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sampleRate = nf.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            if (nf.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = nf.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        }
                    }
                }
            } finally {
                codec.stop()
                codec.release()
            }
        } finally {
            extractor.release()
        }
        return Triple(out.toByteArray(), sampleRate, channels)
    }

    private fun convertPcm16(src: ByteArray, srcRate: Int, srcCh: Int, dstRate: Int, dstCh: Int): ByteArray {
        if (srcRate == dstRate && srcCh == dstCh) return src
        val srcSamples = src.size / (2 * srcCh)
        if (srcSamples <= 0) return ByteArray(0)
        val srcBuf = ByteBuffer.wrap(src).order(ByteOrder.LITTLE_ENDIAN)
        val dstSamples = ((srcSamples.toLong() * dstRate) / srcRate).toInt()
        val dst = ByteArray(dstSamples * 2 * dstCh)
        val dstBuf = ByteBuffer.wrap(dst).order(ByteOrder.LITTLE_ENDIAN)
        val ratio = srcRate.toDouble() / dstRate.toDouble()
        for (i in 0 until dstSamples) {
            val srcPos = minOf(srcSamples - 1, (i * ratio).toInt())
            val base = srcPos * srcCh * 2
            val left = srcBuf.getShort(base)
            val right = if (srcCh >= 2) srcBuf.getShort(base + 2) else left
            if (dstCh == 2) {
                dstBuf.putShort(left)
                dstBuf.putShort(right)
            } else {
                val mono = ((left.toInt() + right.toInt()) / 2).toShort()
                dstBuf.putShort(mono)
            }
        }
        return dst
    }
}
