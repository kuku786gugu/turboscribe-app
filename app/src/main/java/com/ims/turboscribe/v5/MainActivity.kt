package com.ims.turboscribe.v5

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private val prefs by lazy { getSharedPreferences("turboscribe_v5_prefs", Context.MODE_PRIVATE) }

    private lateinit var tabSync: TextView
    private lateinit var tabMerge: TextView
    private lateinit var tabFix: TextView
    private lateinit var tabExport: TextView
    private lateinit var panelSync: View
    private lateinit var panelMerge: View
    private lateinit var panelFix: View
    private lateinit var panelExport: View

    private lateinit var tvStatusBanner: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var tvAudioName: TextView
    private lateinit var tvAudioMeta: TextView
    private lateinit var waveformView: WaveformView

    private lateinit var chipModeEmotion: TextView
    private lateinit var chipModeSentence: TextView
    private lateinit var chipModeMicro: TextView
    private lateinit var cbOutroGuard: CheckBox

    private lateinit var tvMergeSummary: TextView
    private lateinit var chipGapNone: TextView
    private lateinit var chipGapBreath: TextView
    private lateinit var chipGapPause: TextView
    private lateinit var rvMergeClips: RecyclerView

    private lateinit var etScript13A: EditText
    private lateinit var etRawTranscript: EditText
    private lateinit var etOptionalApiKey: EditText
    private lateinit var tvExportSummary: TextView
    private lateinit var rvBeats: RecyclerView

    private lateinit var beatAdapter: BeatAdapter
    private lateinit var mergeClipAdapter: MergeClipAdapter

    private var selectedAudioUri: Uri? = null
    private var currentAnalysis: AudioAnalysis? = null
    private var currentBeats: MutableList<BeatItem> = mutableListOf()
    private var selectedMode: SplitMode = SplitMode.EMOTION_FIRST

    private val mergeClips: MutableList<MergeClipItem> = mutableListOf()
    private var selectedGapMs: Long = 0L

    private var mediaPlayer: MediaPlayer? = null
    private var playbackStopJob: Job? = null

    private val pickAudioLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            selectedAudioUri = uri
            runAudioAnalysis(uri)
        }
    }

    private val pickMergeClipsLauncher = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            addMergeClips(uris)
        }
    }

    private val pickScriptLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            loadTextFromUri(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)
        applySystemBarInsets()

        bindViews()
        setupTabs()
        setupModeChips()
        setupGapChips()
        setupActions()

        etOptionalApiKey.setText(prefs.getString("whisper_api_key", "") ?: "")
    }

    private fun applySystemBarInsets() {
        val root = findViewById<View>(R.id.rootContainer)
        val baseLeft = root.paddingLeft
        val baseTop = root.paddingTop
        val baseRight = root.paddingRight
        val baseBottom = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(
                baseLeft + bars.left,
                baseTop + bars.top,
                baseRight + bars.right,
                baseBottom + bars.bottom
            )
            insets
        }
    }

    private fun bindViews() {
        tabSync = findViewById(R.id.tabSync)
        tabMerge = findViewById(R.id.tabMerge)
        tabFix = findViewById(R.id.tabFix)
        tabExport = findViewById(R.id.tabExport)
        panelSync = findViewById(R.id.panelSync)
        panelMerge = findViewById(R.id.panelMerge)
        panelFix = findViewById(R.id.panelFix)
        panelExport = findViewById(R.id.panelExport)

        tvStatusBanner = findViewById(R.id.tvStatusBanner)
        progressBar = findViewById(R.id.progressBar)
        tvAudioName = findViewById(R.id.tvAudioName)
        tvAudioMeta = findViewById(R.id.tvAudioMeta)
        waveformView = findViewById(R.id.waveformView)

        chipModeEmotion = findViewById(R.id.chipModeEmotion)
        chipModeSentence = findViewById(R.id.chipModeSentence)
        chipModeMicro = findViewById(R.id.chipModeMicro)
        cbOutroGuard = findViewById(R.id.cbOutroGuard)

        tvMergeSummary = findViewById(R.id.tvMergeSummary)
        chipGapNone = findViewById(R.id.chipGapNone)
        chipGapBreath = findViewById(R.id.chipGapBreath)
        chipGapPause = findViewById(R.id.chipGapPause)
        rvMergeClips = findViewById(R.id.rvMergeClips)

        etScript13A = findViewById(R.id.etScript13A)
        etRawTranscript = findViewById(R.id.etRawTranscript)
        etOptionalApiKey = findViewById(R.id.etOptionalApiKey)
        tvExportSummary = findViewById(R.id.tvExportSummary)
        rvBeats = findViewById(R.id.rvBeats)

        beatAdapter = BeatAdapter(
            onPlayClick = { beat -> playBeatPreview(beat) },
            onEditClick = { beat -> showEditBeatDialog(beat) }
        )
        rvBeats.layoutManager = LinearLayoutManager(this)
        rvBeats.adapter = beatAdapter

        mergeClipAdapter = MergeClipAdapter(
            onMoveUp = { pos -> moveMergeClip(pos, pos - 1) },
            onMoveDown = { pos -> moveMergeClip(pos, pos + 1) },
            onRemove = { pos -> removeMergeClip(pos) }
        )
        rvMergeClips.layoutManager = LinearLayoutManager(this)
        rvMergeClips.adapter = mergeClipAdapter
    }

    private fun setupTabs() {
        tabSync.setOnClickListener { switchTab(0) }
        tabMerge.setOnClickListener { switchTab(1) }
        tabFix.setOnClickListener { switchTab(2) }
        tabExport.setOnClickListener { switchTab(3) }
    }

    private fun switchTab(index: Int) {
        panelSync.visibility = if (index == 0) View.VISIBLE else View.GONE
        panelMerge.visibility = if (index == 1) View.VISIBLE else View.GONE
        panelFix.visibility = if (index == 2) View.VISIBLE else View.GONE
        panelExport.visibility = if (index == 3) View.VISIBLE else View.GONE

        val tabs = listOf(tabSync, tabMerge, tabFix, tabExport)
        tabs.forEachIndexed { i, tv ->
            if (i == index) {
                tv.setBackgroundResource(R.drawable.bg_tab_active)
                tv.setTextColor(ContextCompat.getColor(this, R.color.text_on_mint))
            } else {
                tv.background = null
                tv.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            }
        }
    }

    private fun setupModeChips() {
        chipModeEmotion.setOnClickListener { selectMode(SplitMode.EMOTION_FIRST) }
        chipModeSentence.setOnClickListener { selectMode(SplitMode.SENTENCE_ONLY) }
        chipModeMicro.setOnClickListener { selectMode(SplitMode.DEEP_MICRO) }
    }

    private fun selectMode(mode: SplitMode) {
        selectedMode = mode
        val mapping = listOf(
            SplitMode.EMOTION_FIRST to chipModeEmotion,
            SplitMode.SENTENCE_ONLY to chipModeSentence,
            SplitMode.DEEP_MICRO to chipModeMicro
        )
        for ((m, tv) in mapping) {
            if (m == mode) {
                tv.setBackgroundResource(R.drawable.bg_pill_mint)
                tv.setTextColor(ContextCompat.getColor(this, R.color.text_on_mint))
            } else {
                tv.setBackgroundResource(R.drawable.bg_pill_surface)
                tv.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            }
        }
    }

    private fun setupGapChips() {
        chipGapNone.setOnClickListener { selectGap(0L) }
        chipGapBreath.setOnClickListener { selectGap(300L) }
        chipGapPause.setOnClickListener { selectGap(600L) }
    }

    private fun selectGap(gapMs: Long) {
        selectedGapMs = gapMs
        val mapping = listOf(
            0L to chipGapNone,
            300L to chipGapBreath,
            600L to chipGapPause
        )
        for ((g, tv) in mapping) {
            if (g == gapMs) {
                tv.setBackgroundResource(R.drawable.bg_pill_mint)
                tv.setTextColor(ContextCompat.getColor(this, R.color.text_on_mint))
            } else {
                tv.setBackgroundResource(R.drawable.bg_pill_surface)
                tv.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            }
        }
    }

    private fun setupActions() {
        findViewById<View>(R.id.cardAudioPicker).setOnClickListener {
            pickAudioLauncher.launch(arrayOf("audio/*", "video/*"))
        }
        findViewById<View>(R.id.btnPickAudio).setOnClickListener {
            pickAudioLauncher.launch(arrayOf("audio/*", "video/*"))
        }
        findViewById<View>(R.id.btnLoadScriptFile).setOnClickListener {
            pickScriptLauncher.launch(arrayOf("text/plain", "text/*"))
        }
        findViewById<View>(R.id.btnClearScript).setOnClickListener {
            etScript13A.setText("")
            updateStatus("13A script cleared.")
        }

        findViewById<MaterialButton>(R.id.btnAddMergeClips).setOnClickListener {
            pickMergeClipsLauncher.launch(arrayOf("audio/*", "video/*"))
        }
        findViewById<View>(R.id.btnClearMergeClips).setOnClickListener {
            mergeClips.clear()
            refreshMergeList()
            updateStatus("Merge queue cleared.")
        }
        findViewById<MaterialButton>(R.id.btnMergeAndSync).setOnClickListener {
            runOfflineAudioMerge(loadIntoSync = true)
        }
        findViewById<MaterialButton>(R.id.btnMergeOnly).setOnClickListener {
            runOfflineAudioMerge(loadIntoSync = false)
        }

        findViewById<MaterialButton>(R.id.btnGenerateSync).setOnClickListener {
            runOfflineScriptSync()
        }
        findViewById<MaterialButton>(R.id.btnRunAutoFix).setOnClickListener {
            runOfflineAutoFix()
        }
        findViewById<MaterialButton>(R.id.btnTranscribeApi).setOnClickListener {
            runOptionalWhisperApi()
        }

        findViewById<MaterialButton>(R.id.btnCopySameformat).setOnClickListener {
            copySameformatToClipboard()
        }
        findViewById<MaterialButton>(R.id.btnSaveTxt).setOnClickListener {
            saveExportToDownloads(isSrt = false)
        }
        findViewById<MaterialButton>(R.id.btnSaveSrt).setOnClickListener {
            saveExportToDownloads(isSrt = true)
        }
    }

    private fun addMergeClips(uris: List<Uri>) {
        progressBar.visibility = View.VISIBLE
        progressBar.progress = 20
        updateStatus("${uris.size} audio clips scan ho rahe hain…")

        lifecycleScope.launch(Dispatchers.IO) {
            val probed = uris.map { AudioMergerEngine.probeClipMetadata(this@MainActivity, it) }
            withContext(Dispatchers.Main) {
                progressBar.visibility = View.GONE
                mergeClips.addAll(probed)
                refreshMergeList()
                updateStatus("${probed.size} clips added • Order set karke Merge button dabayein.")
            }
        }
    }

    private fun moveMergeClip(fromPos: Int, toPos: Int) {
        if (fromPos !in mergeClips.indices || toPos !in mergeClips.indices) return
        Collections.swap(mergeClips, fromPos, toPos)
        refreshMergeList()
    }

    private fun removeMergeClip(pos: Int) {
        if (pos !in mergeClips.indices) return
        mergeClips.removeAt(pos)
        refreshMergeList()
    }

    private fun refreshMergeList() {
        mergeClipAdapter.submitList(mergeClips.toList())
        val totalMs = mergeClips.sumOf { it.durationMs } +
            if (mergeClips.size > 1) (mergeClips.size - 1) * selectedGapMs else 0L
        val durStr = ScriptAlignerEngine.formatSameformatTimestamp(totalMs).removeSurrounding("(", ")")
        tvMergeSummary.text = "${mergeClips.size} Clips • Total $durStr • 44.1kHz Studio WAV"
    }

    private fun runOfflineAudioMerge(loadIntoSync: Boolean) {
        if (mergeClips.size < 2) {
            toast("Merge karne ke liye kam se kam 2 audio clips add karein!")
            return
        }

        progressBar.visibility = View.VISIBLE
        progressBar.progress = 5
        updateStatus("Offline Studio Audio Merger ${mergeClips.size} clips jod raha hai…")

        val clipsSnapshot = mergeClips.toList()
        val gapSnapshot = selectedGapMs

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val outName = "TurboScribe_Merged_$stamp.wav"
                val cacheWav = File(cacheDir, outName)

                val mergedDurationMs = AudioMergerEngine.mergeClipsToStudioWav(
                    context = this@MainActivity,
                    clips = clipsSnapshot,
                    gapMs = gapSnapshot,
                    outputFile = cacheWav
                ) { pct, msg ->
                    runOnUiThread {
                        progressBar.progress = pct
                        updateStatus(msg)
                    }
                }

                // Copy finished WAV cleanly to Downloads/TurboScribePro/
                saveWavFileToDownloads(cacheWav, outName)

                val durStr = ScriptAlignerEngine.formatSameformatTimestamp(mergedDurationMs)
                    .removeSurrounding("(", ")")

                withContext(Dispatchers.Main) {
                    progressBar.visibility = View.GONE
                    toast("Merged & Saved: Downloads/TurboScribePro/$outName ($durStr)")
                    updateStatus("Merged ${clipsSnapshot.size} clips ($durStr) -> Downloads/TurboScribePro/$outName")

                    if (loadIntoSync) {
                        val mergedUri = Uri.fromFile(cacheWav)
                        selectedAudioUri = mergedUri
                        switchTab(0)
                        runAudioAnalysis(mergedUri)
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    progressBar.visibility = View.GONE
                    updateStatus("Merge error: ${e.message}")
                    toast("Merge failed: ${e.message}")
                }
            }
        }
    }

    private fun saveWavFileToDownloads(sourceFile: File, fileName: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "audio/wav")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/TurboScribePro")
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore URI null")
            contentResolver.openOutputStream(uri)?.use { os ->
                FileInputStream(sourceFile).use { fis ->
                    fis.copyTo(os, 65536)
                }
            }
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "TurboScribePro")
            dir.mkdirs()
            sourceFile.copyTo(File(dir, fileName), overwrite = true)
        }
    }

    private fun runAudioAnalysis(uri: Uri) {
        progressBar.visibility = View.VISIBLE
        progressBar.progress = 5
        updateStatus("Offline 16kHz VAD Engine audio scan kar raha hai…")

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val analysis = AudioDecoderEngine.analyzeAudioOffline(
                    context = this@MainActivity,
                    uri = uri,
                    trimOutroSilence = cbOutroGuard.isChecked
                ) { pct ->
                    runOnUiThread { progressBar.progress = pct }
                }
                withContext(Dispatchers.Main) {
                    currentAnalysis = analysis
                    progressBar.visibility = View.GONE
                    tvAudioName.text = analysis.fileName
                    val durStr = ScriptAlignerEngine.formatSameformatTimestamp(analysis.durationMs)
                        .removeSurrounding("(", ")")
                    val outroSec = analysis.trimmedOutroMs / 1000.0
                    tvAudioMeta.text = String.format(
                        Locale.US,
                        "Duration %s • %d speech regions • Outro trimmed %.1fs",
                        durStr,
                        analysis.speechSegments.size,
                        outroSec
                    )
                    waveformView.visibility = View.VISIBLE
                    waveformView.setAnalysis(analysis)
                    updateStatus("Audio ready ($durStr) • Ab Analyze Emotion & Sync 14A dabayein!")
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    progressBar.visibility = View.GONE
                    updateStatus("Audio decode error: ${e.message}")
                    toast("Audio load nahi ho paya: ${e.message}")
                }
            }
        }
    }

    private fun runOfflineScriptSync() {
        val analysis = currentAnalysis
        if (analysis == null) {
            toast("Pehle upar se Audio file select ya Merge karein!")
            return
        }
        val script = etScript13A.text.toString().trim()
        if (script.isEmpty()) {
            toast("Pehle apni 13A Hindi script paste ya load karein!")
            return
        }

        progressBar.visibility = View.VISIBLE
        progressBar.progress = 35
        updateStatus("Dialogue ke emotions aur actions analyze karke timestamps lock kar raha hai…")

        lifecycleScope.launch(Dispatchers.Default) {
            val beats = ScriptAlignerEngine.alignScriptToAudio(script, analysis, selectedMode)
            withContext(Dispatchers.Main) {
                progressBar.visibility = View.GONE
                currentBeats = beats.toMutableList()
                beatAdapter.submitList(currentBeats)
                val avgSec = if (beats.isNotEmpty()) beats.map { it.durationSec }.average() else 0.0
                tvExportSummary.text = String.format(
                    Locale.US,
                    "%d Emotion Beats (%s) • Avg %.1fs • 100%% 13A Locked",
                    beats.size,
                    selectedMode.label,
                    avgSec
                )
                updateStatus("Done! ${beats.size} emotion-synced beats ready • ▶ Play tap karke check karein.")
                switchTab(3)
            }
        }
    }

    private fun runOfflineAutoFix() {
        val raw = etRawTranscript.text.toString().trim()
        if (raw.isEmpty()) {
            toast("Pehle raw Whisper transcript paste karein!")
            return
        }
        val ref13A = etScript13A.text.toString().trim()
        progressBar.visibility = View.VISIBLE
        progressBar.progress = 40
        updateStatus("Offline Devanagari Auto-Fix + Emotion Split chal raha hai…")

        lifecycleScope.launch(Dispatchers.Default) {
            val report = HindiAutoFixEngine.fixAndReslice(
                rawTranscript = raw,
                referenceScript13A = ref13A,
                mode = selectedMode,
                enableOutroGuard = cbOutroGuard.isChecked
            )
            withContext(Dispatchers.Main) {
                progressBar.visibility = View.GONE
                currentBeats = report.beats.toMutableList()
                beatAdapter.submitList(currentBeats)
                tvExportSummary.text =
                    "${report.beats.size} Beats • ${report.fixedWordCount} Hindi Fixes • +${report.emotionSplitsAdded} Emotion Splits"
                updateStatus("Auto-Fix complete! ${report.fixedWordCount} words fixed, ${report.droppedHallucinations} outros dropped.")
                switchTab(3)
            }
        }
    }

    private fun runOptionalWhisperApi() {
        val uri = selectedAudioUri
        if (uri == null) {
            toast("Pehle Sync 13A tab me Audio file select karein!")
            return
        }
        val apiKey = etOptionalApiKey.text.toString().trim()
        if (apiKey.isEmpty()) {
            toast("Optional Whisper API key daalein (ya 100% Offline Sync 13A use karein).")
            return
        }
        prefs.edit().putString("whisper_api_key", apiKey).apply()

        progressBar.visibility = View.VISIBLE
        progressBar.progress = 10
        updateStatus("11–17s Hindi-safe chunks bana kar Whisper transcribe kar raha hai…")

        lifecycleScope.launch(Dispatchers.IO) {
            val chunkDir = File(cacheDir, "ts_chunks").apply {
                deleteRecursively()
                mkdirs()
            }
            try {
                val chunks = AudioDecoderEngine.exportHindiSafeWavChunks(this@MainActivity, uri, chunkDir)
                val allBeats = mutableListOf<BeatItem>()
                for ((idx, pair) in chunks.withIndex()) {
                    val (wavFile, offsetMs) = pair
                    val pct = 20 + ((idx + 1) * 70 / chunks.size.coerceAtLeast(1))
                    withContext(Dispatchers.Main) {
                        progressBar.progress = pct
                        updateStatus("Chunk ${idx + 1}/${chunks.size} transcribe ho raha hai…")
                    }
                    allBeats.addAll(WhisperApiClient.transcribeChunk(wavFile, offsetMs, apiKey))
                }
                val rawCombined = ScriptAlignerEngine.exportSameformatTxt(allBeats)
                val ref13A = etScript13A.text.toString().trim()
                val report = HindiAutoFixEngine.fixAndReslice(
                    rawTranscript = rawCombined,
                    referenceScript13A = ref13A,
                    mode = selectedMode,
                    enableOutroGuard = cbOutroGuard.isChecked
                )
                withContext(Dispatchers.Main) {
                    progressBar.visibility = View.GONE
                    etRawTranscript.setText(rawCombined)
                    currentBeats = report.beats.toMutableList()
                    beatAdapter.submitList(currentBeats)
                    tvExportSummary.text =
                        "${report.beats.size} Whisper Beats • ${report.fixedWordCount} Hindi Fixes • +${report.emotionSplitsAdded} Emotion Splits"
                    updateStatus("Whisper + Emotion Split complete (${report.beats.size} beats)!")
                    switchTab(3)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    progressBar.visibility = View.GONE
                    updateStatus("Whisper Error: ${e.message}")
                    toast("Error: ${e.message}")
                }
            } finally {
                chunkDir.deleteRecursively()
            }
        }
    }

    private fun playBeatPreview(beat: BeatItem) {
        val uri = selectedAudioUri
        if (uri == null) {
            toast("Audio preview ke liye Sync 13A tab me audio load karein.")
            return
        }
        stopPlayback()
        try {
            val mp = MediaPlayer().apply {
                if (uri.scheme == "file" && uri.path != null) {
                    setDataSource(uri.path!!)
                } else {
                    setDataSource(this@MainActivity, uri)
                }
                prepare()
                seekTo(beat.startMs.toInt())
                start()
            }
            mediaPlayer = mp
            val dur = (currentAnalysis?.durationMs ?: mp.duration.toLong()).coerceAtLeast(1L)
            waveformView.setPlayhead(beat.startMs.toFloat() / dur.toFloat())
            updateStatus("Playing #${beat.index} ${ScriptAlignerEngine.formatSameformatTimestamp(beat.startMs)} (${beat.emotionTag})…")

            val playMs = (beat.endMs - beat.startMs).coerceIn(800L, 12_500L)
            playbackStopJob = lifecycleScope.launch {
                delay(playMs)
                stopPlayback()
            }
        } catch (e: Exception) {
            toast("Audio preview error: ${e.message}")
        }
    }

    private fun stopPlayback() {
        playbackStopJob?.cancel()
        playbackStopJob = null
        try {
            mediaPlayer?.stop()
            mediaPlayer?.release()
        } catch (_: Exception) {
        }
        mediaPlayer = null
    }

    private fun showEditBeatDialog(beat: BeatItem) {
        val input = EditText(this).apply {
            setText(beat.text)
            setPadding(36, 24, 36, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("Edit Beat #${beat.index} ${ScriptAlignerEngine.formatSameformatTimestamp(beat.startMs)}")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val updated = input.text.toString().trim()
                if (updated.isNotEmpty()) {
                    beat.text = updated
                    beatAdapter.notifyDataSetChanged()
                    updateStatus("Beat #${beat.index} updated.")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun copySameformatToClipboard() {
        if (currentBeats.isEmpty()) {
            toast("Pehle timestamps generate karein!")
            return
        }
        val text = ScriptAlignerEngine.exportSameformatTxt(currentBeats)
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("TurboScribe 14A Sameformat", text))
        toast("14A Sameformat TXT copied! Seedha 14A me paste karein.")
        updateStatus("Copied ${currentBeats.size} beats to clipboard for 14A.")
    }

    private fun saveExportToDownloads(isSrt: Boolean) {
        if (currentBeats.isEmpty()) {
            toast("Pehle timestamps generate karein!")
            return
        }
        val baseName = (currentAnalysis?.fileName ?: "turboscribe_14a")
            .substringBeforeLast('.')
            .replace(Regex("[^a-zA-Z0-9_-]"), "_")
        val ext = if (isSrt) "srt" else "txt"
        val fileName = "${baseName}_14A_v52.$ext"
        val content = if (isSrt) {
            ScriptAlignerEngine.exportSrt(currentBeats)
        } else {
            ScriptAlignerEngine.exportSameformatTxt(currentBeats)
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/TurboScribePro")
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("MediaStore URI null")
                contentResolver.openOutputStream(uri)?.use { os ->
                    os.write(content.toByteArray(Charsets.UTF_8))
                }
            } else {
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "TurboScribePro")
                dir.mkdirs()
                FileOutputStream(File(dir, fileName)).use { fos ->
                    fos.write(content.toByteArray(Charsets.UTF_8))
                }
            }
            toast("Saved: Downloads/TurboScribePro/$fileName")
            updateStatus("Saved to Downloads/TurboScribePro/$fileName")
        } catch (e: Exception) {
            toast("Save failed: ${e.message}")
        }
    }

    private fun loadTextFromUri(uri: Uri) {
        try {
            contentResolver.openInputStream(uri)?.use { stream ->
                val text = BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
                etScript13A.setText(text)
                updateStatus("13A script file loaded (${text.length} chars).")
            }
        } catch (e: Exception) {
            toast("Script file read error: ${e.message}")
        }
    }

    private fun updateStatus(msg: String) {
        tvStatusBanner.text = msg
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        stopPlayback()
        super.onDestroy()
    }
}
