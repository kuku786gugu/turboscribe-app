package com.turboscribe.pro

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.speech.RecognizerIntent
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class AudioItem(
    val uri: Uri,
    val name: String,
    val durationSec: Double
)

class MainActivity : AppCompatActivity() {

    private val prefs by lazy { getSharedPreferences("turboscribe_prefs", Context.MODE_PRIVATE) }
    private var selectedUri: Uri? = null
    private var selectedName: String = "audio"
    private var currentSegments: List<Segment> = emptyList()
    private var currentJob: Job? = null

    // Audio Merger state
    private val mergeList = mutableListOf<AudioItem>()
    private var mergedFile: File? = null
    private var mergedDurationSec: Double = 0.0
    private var activePlayer: MediaPlayer? = null
    private var playingIndex: Int = -1 // -2 means merged audio is playing
    private val uiHandler = Handler(Looper.getMainLooper())
    private var seekUpdater: Runnable? = null

    private lateinit var tvNetBadge: TextView
    private lateinit var tabTranscribe: Button
    private lateinit var tabMerger: Button
    private lateinit var sectionTranscribe: LinearLayout
    private lateinit var sectionMerger: LinearLayout

    // Transcribe views
    private lateinit var etApiKey: EditText
    private lateinit var btnPickAudio: Button
    private lateinit var tvSelectedFile: TextView
    private lateinit var spOutputMode: Spinner
    private lateinit var spModel: Spinner
    private lateinit var cbAutoFix: CheckBox
    private lateinit var btnStart: Button
    private lateinit var btnOfflineMic: Button
    private lateinit var progressBar: ProgressBar
    private lateinit var tvStatus: TextView
    private lateinit var resultCard: LinearLayout
    private lateinit var etOutput: EditText
    private lateinit var btnCopy: Button
    private lateinit var btnSaveTxt: Button
    private lateinit var btnSaveSrt: Button

    // Merger views
    private lateinit var btnAddMergeAudios: Button
    private lateinit var btnClearMergeList: Button
    private lateinit var tvMergeCount: TextView
    private lateinit var mergeListContainer: LinearLayout
    private lateinit var btnMergeNow: Button
    private lateinit var mergeProgressBar: ProgressBar
    private lateinit var tvMergeStatus: TextView
    private lateinit var mergedResultCard: LinearLayout
    private lateinit var tvMergedMeta: TextView
    private lateinit var btnPlayMerged: Button
    private lateinit var mergedSeekBar: SeekBar
    private lateinit var btnSaveMergedAudio: Button
    private lateinit var btnTranscribeMerged: Button

    private val pickFileLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            selectedUri = uri
            selectedName = queryFileName(uri)
            tvSelectedFile.text = "Selected: $selectedName"
        }
    }

    private val pickMultipleAudiosLauncher = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (!uris.isNullOrEmpty()) {
            uris.forEach { uri ->
                val name = queryFileName(uri)
                val dur = queryAudioDurationSec(uri)
                mergeList.add(AudioItem(uri, name, dur))
            }
            renderMergeList()
            Toast.makeText(this, "Added ${uris.size} audio file(s)", Toast.LENGTH_SHORT).show()
        }
    }

    private val speechLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val matches = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
        val spoken = matches?.firstOrNull()?.trim()
        if (!spoken.isNullOrEmpty()) {
            val seg = Segment(0.0, 5.0, spoken)
            currentSegments = listOf(seg)
            resultCard.visibility = View.VISIBLE
            etOutput.setText("(0:00) $spoken")
            Toast.makeText(this, "Mic dictation captured!", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvNetBadge = findViewById(R.id.tvNetBadge)
        tabTranscribe = findViewById(R.id.tabTranscribe)
        tabMerger = findViewById(R.id.tabMerger)
        sectionTranscribe = findViewById(R.id.sectionTranscribe)
        sectionMerger = findViewById(R.id.sectionMerger)

        etApiKey = findViewById(R.id.etApiKey)
        btnPickAudio = findViewById(R.id.btnPickAudio)
        tvSelectedFile = findViewById(R.id.tvSelectedFile)
        spOutputMode = findViewById(R.id.spOutputMode)
        spModel = findViewById(R.id.spModel)
        cbAutoFix = findViewById(R.id.cbAutoFix)
        btnStart = findViewById(R.id.btnStart)
        btnOfflineMic = findViewById(R.id.btnOfflineMic)
        progressBar = findViewById(R.id.progressBar)
        tvStatus = findViewById(R.id.tvStatus)
        resultCard = findViewById(R.id.resultCard)
        etOutput = findViewById(R.id.etOutput)
        btnCopy = findViewById(R.id.btnCopy)
        btnSaveTxt = findViewById(R.id.btnSaveTxt)
        btnSaveSrt = findViewById(R.id.btnSaveSrt)

        btnAddMergeAudios = findViewById(R.id.btnAddMergeAudios)
        btnClearMergeList = findViewById(R.id.btnClearMergeList)
        tvMergeCount = findViewById(R.id.tvMergeCount)
        mergeListContainer = findViewById(R.id.mergeListContainer)
        btnMergeNow = findViewById(R.id.btnMergeNow)
        mergeProgressBar = findViewById(R.id.mergeProgressBar)
        tvMergeStatus = findViewById(R.id.tvMergeStatus)
        mergedResultCard = findViewById(R.id.mergedResultCard)
        tvMergedMeta = findViewById(R.id.tvMergedMeta)
        btnPlayMerged = findViewById(R.id.btnPlayMerged)
        mergedSeekBar = findViewById(R.id.mergedSeekBar)
        btnSaveMergedAudio = findViewById(R.id.btnSaveMergedAudio)
        btnTranscribeMerged = findViewById(R.id.btnTranscribeMerged)

        // Tabs
        tabTranscribe.setOnClickListener { showTab(0) }
        tabMerger.setOnClickListener { showTab(1) }

        // Restore saved Groq API Key
        etApiKey.setText(prefs.getString("groq_key", ""))
        etApiKey.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                prefs.edit().putString("groq_key", s?.toString()?.trim() ?: "").apply()
            }
        })

        val modes = listOf(
            "Hindi (हिन्दी Devanagari) — (0:00)",
            "English (Original Audio) — (0:00)",
            "Translate Audio → English — (0:00)"
        )
        spOutputMode.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, modes)

        val models = listOf(
            "whisper-large-v3 (Max Hindi Accuracy)",
            "whisper-large-v3-turbo (Ultra Fast)"
        )
        spModel.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, models)

        updateNetworkBadge()

        // Transcribe bindings
        btnPickAudio.setOnClickListener { pickFileLauncher.launch(arrayOf("audio/*", "video/*")) }
        btnOfflineMic.setOnClickListener {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, if (spOutputMode.selectedItemPosition == 1) "en-IN" else "hi-IN")
                putExtra(RecognizerIntent.EXTRA_PROMPT, "Bolna shuru karein...")
            }
            try { speechLauncher.launch(intent) } catch (_: Exception) {
                Toast.makeText(this, "Voice dictation not available.", Toast.LENGTH_SHORT).show()
            }
        }
        btnStart.setOnClickListener { startTranscription() }
        btnCopy.setOnClickListener {
            val txt = etOutput.text.toString()
            if (txt.isNotEmpty()) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("TurboScribe", txt))
                Toast.makeText(this, "Copied (0:00) transcript!", Toast.LENGTH_SHORT).show()
            }
        }
        btnSaveTxt.setOnClickListener { saveTextToDownloads(etOutput.text.toString(), "txt", "text/plain") }
        btnSaveSrt.setOnClickListener { saveTextToDownloads(buildSrt(currentSegments), "srt", "application/x-subrip") }

        // Audio Merger bindings
        btnAddMergeAudios.setOnClickListener {
            pickMultipleAudiosLauncher.launch(arrayOf("audio/*", "video/*"))
        }
        btnClearMergeList.setOnClickListener {
            stopAudioPlayback()
            mergeList.clear()
            renderMergeList()
            mergedResultCard.visibility = View.GONE
            mergedFile?.delete()
            mergedFile = null
        }
        btnMergeNow.setOnClickListener { startAudioMerge() }
        btnPlayMerged.setOnClickListener { togglePlayMerged() }
        mergedSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser && playingIndex == -2) {
                    activePlayer?.seekTo(progress)
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        btnSaveMergedAudio.setOnClickListener { saveMergedAudioToDownloads() }
        btnTranscribeMerged.setOnClickListener {
            val mf = mergedFile
            if (mf == null || !mf.exists()) {
                Toast.makeText(this, "Merge audios first.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            stopAudioPlayback()
            selectedUri = Uri.fromFile(mf)
            selectedName = "Merged_Audio_${formatInlineTime(mergedDurationSec).replace(':', '-')}.wav"
            tvSelectedFile.text = "Selected: $selectedName"
            showTab(0)
            Toast.makeText(this, "Merged audio loaded! Tap Start Transcription.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showTab(idx: Int) {
        val isTrans = idx == 0
        sectionTranscribe.visibility = if (isTrans) View.VISIBLE else View.GONE
        sectionMerger.visibility = if (isTrans) View.GONE else View.VISIBLE
        tabTranscribe.backgroundTintList = android.content.res.ColorStateList.valueOf(if (isTrans) 0xFF4F46E5.toInt() else 0xFF1E293B.toInt())
        tabMerger.backgroundTintList = android.content.res.ColorStateList.valueOf(if (!isTrans) 0xFF4F46E5.toInt() else 0xFF1E293B.toInt())
    }

    override fun onResume() {
        super.onResume()
        updateNetworkBadge()
    }

    override fun onDestroy() {
        stopAudioPlayback()
        super.onDestroy()
    }

    private fun stopAudioPlayback() {
        seekUpdater?.let { uiHandler.removeCallbacks(it) }
        seekUpdater = null
        try {
            activePlayer?.stop()
            activePlayer?.release()
        } catch (_: Exception) {}
        activePlayer = null
        val prev = playingIndex
        playingIndex = -1
        btnPlayMerged.text = "Play Merged"
        if (prev >= 0) renderMergeList()
    }

    private fun togglePlayTrack(index: Int) {
        if (index < 0 || index >= mergeList.size) return
        if (playingIndex == index) {
            stopAudioPlayback()
            return
        }
        stopAudioPlayback()
        val item = mergeList[index]
        try {
            val mp = MediaPlayer().apply {
                setDataSource(this@MainActivity, item.uri)
                prepare()
                setOnCompletionListener { stopAudioPlayback() }
                start()
            }
            activePlayer = mp
            playingIndex = index
            renderMergeList()
        } catch (e: Exception) {
            Toast.makeText(this, "Cannot play audio: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun togglePlayMerged() {
        val mf = mergedFile ?: return
        if (!mf.exists()) return
        if (playingIndex == -2) {
            stopAudioPlayback()
            return
        }
        stopAudioPlayback()
        try {
            val mp = MediaPlayer().apply {
                setDataSource(mf.absolutePath)
                prepare()
                setOnCompletionListener {
                    mergedSeekBar.progress = 0
                    stopAudioPlayback()
                }
                start()
            }
            activePlayer = mp
            playingIndex = -2
            btnPlayMerged.text = "Stop"
            mergedSeekBar.max = mp.duration
            val runnable = object : Runnable {
                override fun run() {
                    val p = activePlayer
                    if (p != null && playingIndex == -2 && p.isPlaying) {
                        mergedSeekBar.progress = p.currentPosition
                        tvMergedMeta.text = "${formatInlineTime(p.currentPosition / 1000.0)} / ${formatInlineTime(p.duration / 1000.0)}"
                        uiHandler.postDelayed(this, 300)
                    }
                }
            }
            seekUpdater = runnable
            uiHandler.post(runnable)
        } catch (e: Exception) {
            Toast.makeText(this, "Cannot play merged audio: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun renderMergeList() {
        val totalSec = mergeList.sumOf { it.durationSec }
        tvMergeCount.text = "${mergeList.size} audio file(s) · Total ${formatInlineTime(totalSec)}"
        mergeListContainer.removeAllViews()

        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()

        mergeList.forEachIndexed { idx, item ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundColor(0xFF0F172A.toInt())
                setPadding(px(10), px(8), px(8), px(8))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = px(8) }
            }

            // Play/Stop button
            val btnPlay = Button(this).apply {
                text = if (playingIndex == idx) "⏹" else "▶"
                textSize = 14f
                setTextColor(0xFFFFFFFF.toInt())
                backgroundTintList = android.content.res.ColorStateList.valueOf(
                    if (playingIndex == idx) 0xFFDC2626.toInt() else 0xFF4F46E5.toInt()
                )
                minWidth = 0
                minimumWidth = 0
                setPadding(px(10), 0, px(10), 0)
                layoutParams = LinearLayout.LayoutParams(px(42), px(38))
                setOnClickListener { togglePlayTrack(idx) }
            }

            // Title + Duration
            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = px(8)
                    marginEnd = px(6)
                }
            }
            val tvTitle = TextView(this).apply {
                text = "${idx + 1}. ${item.name}"
                setTextColor(0xFFF8FAFC.toInt())
                textSize = 13f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val tvDur = TextView(this).apply {
                text = if (item.durationSec > 0) "Duration: ${formatInlineTime(item.durationSec)}" else "Audio file"
                setTextColor(0xFF94A3B8.toInt())
                textSize = 11f
            }
            textCol.addView(tvTitle)
            textCol.addView(tvDur)

            fun smallCtrlBtn(label: String, bgColor: Int, enabledState: Boolean, onClick: () -> Unit): Button {
                return Button(this).apply {
                    text = label
                    textSize = 13f
                    setTextColor(0xFFFFFFFF.toInt())
                    isEnabled = enabledState
                    alpha = if (enabledState) 1f else 0.35f
                    backgroundTintList = android.content.res.ColorStateList.valueOf(bgColor)
                    minWidth = 0
                    minimumWidth = 0
                    setPadding(px(6), 0, px(6), 0)
                    layoutParams = LinearLayout.LayoutParams(px(36), px(36)).apply { marginStart = px(4) }
                    setOnClickListener { onClick() }
                }
            }

            val btnUp = smallCtrlBtn("▲", 0xFF334155.toInt(), idx > 0) {
                stopAudioPlayback()
                val tmp = mergeList[idx - 1]
                mergeList[idx - 1] = mergeList[idx]
                mergeList[idx] = tmp
                renderMergeList()
            }
            val btnDown = smallCtrlBtn("▼", 0xFF334155.toInt(), idx < mergeList.size - 1) {
                stopAudioPlayback()
                val tmp = mergeList[idx + 1]
                mergeList[idx + 1] = mergeList[idx]
                mergeList[idx] = tmp
                renderMergeList()
            }
            val btnDel = smallCtrlBtn("✕", 0xFF7F1D1D.toInt(), true) {
                stopAudioPlayback()
                mergeList.removeAt(idx)
                renderMergeList()
            }

            row.addView(btnPlay)
            row.addView(textCol)
            row.addView(btnUp)
            row.addView(btnDown)
            row.addView(btnDel)
            mergeListContainer.addView(row)
        }
    }

    private fun startAudioMerge() {
        if (mergeList.isEmpty()) {
            Toast.makeText(this, "Add at least 1 audio file first.", Toast.LENGTH_SHORT).show()
            return
        }
        stopAudioPlayback()
        btnMergeNow.isEnabled = false
        mergeProgressBar.visibility = View.VISIBLE
        tvMergeStatus.visibility = View.VISIBLE
        mergeProgressBar.progress = 5
        tvMergeStatus.text = "Starting offline audio merge..."

        val uris = mergeList.map { it.uri }
        CoroutineScope(Dispatchers.IO).launch {
            val out = File(cacheDir, "merged_audio_${System.currentTimeMillis()}.wav")
            try {
                val durSec = AudioChunker.mergeAudiosToWav(this@MainActivity, uris, out) { cur, tot, msg ->
                    runOnUiThread {
                        mergeProgressBar.progress = (cur * 90) / tot
                        tvMergeStatus.text = msg
                    }
                }
                mergedFile?.delete()
                mergedFile = out
                mergedDurationSec = durSec
                val sizeMb = String.format(Locale.US, "%.1f MB", out.length() / (1024.0 * 1024.0))
                withContext(Dispatchers.Main) {
                    mergeProgressBar.progress = 100
                    tvMergeStatus.text = "Merged ${uris.size} audios successfully!"
                    tvMergedMeta.text = "Total Duration: ${formatInlineTime(durSec)} · $sizeMb"
                    mergedResultCard.visibility = View.VISIBLE
                    btnMergeNow.isEnabled = true
                }
            } catch (e: Exception) {
                out.delete()
                withContext(Dispatchers.Main) {
                    tvMergeStatus.text = "Merge error: ${e.message}"
                    btnMergeNow.isEnabled = true
                    Toast.makeText(this@MainActivity, "Merge failed: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun saveMergedAudioToDownloads() {
        val mf = mergedFile
        if (mf == null || !mf.exists()) {
            Toast.makeText(this, "No merged audio ready.", Toast.LENGTH_SHORT).show()
            return
        }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "Merged_Audio_$stamp.wav"
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val cv = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "audio/wav")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                    ?: throw RuntimeException("Could not create file in Downloads")
                contentResolver.openOutputStream(uri)?.use { out ->
                    mf.inputStream().use { it.copyTo(out) }
                }
            } else {
                @Suppress("DEPRECATION")
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                dir.mkdirs()
                mf.copyTo(File(dir, fileName), overwrite = true)
            }
            Toast.makeText(this, "Saved to Downloads/$fileName", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Save failed: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun queryAudioDurationSec(uri: Uri): Double {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(this, uri)
            val ms = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            ms / 1000.0
        } catch (_: Exception) {
            0.0
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }
    }

    private fun isOnline(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun updateNetworkBadge() {
        if (isOnline()) {
            tvNetBadge.text = "🟢 Online"
            tvNetBadge.setTextColor(0xFF10B981.toInt())
        } else {
            tvNetBadge.text = "🟠 Offline"
            tvNetBadge.setTextColor(0xFFF59E0B.toInt())
        }
    }

    private fun queryFileName(uri: Uri): String {
        if (uri.scheme == "file") return File(uri.path ?: "audio").name
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && c.moveToFirst()) return c.getString(idx)
        }
        return "audio"
    }

    private fun formatInlineTime(sec: Double): String {
        val s = maxOf(0, sec.toInt())
        val hrs = s / 3600
        val mins = (s % 3600) / 60
        val secs = s % 60
        return if (hrs > 0) String.format(Locale.US, "%d:%02d:%02d", hrs, mins, secs)
        else String.format(Locale.US, "%d:%02d", mins, secs)
    }

    private fun formatSrtTime(sec: Double): String {
        val s = maxOf(0.0, sec)
        val hrs = (s / 3600).toInt()
        val mins = ((s % 3600) / 60).toInt()
        val secs = (s % 60).toInt()
        val ms = ((s - s.toInt()) * 1000).toInt().coerceIn(0, 999)
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", hrs, mins, secs, ms)
    }

    private fun buildInline(segs: List<Segment>): String {
        return segs.filter { it.text.isNotBlank() }
            .joinToString(" ") { "(${formatInlineTime(it.start)}) ${it.text.trim()}" }
    }

    private fun buildSrt(segs: List<Segment>): String {
        val sb = StringBuilder()
        var i = 1
        for (s in segs) {
            if (s.text.isBlank()) continue
            val end = if (s.end > s.start) s.end else s.start + 2.5
            sb.append("$i\n${formatSrtTime(s.start)} --> ${formatSrtTime(end)}\n${s.text.trim()}\n\n")
            i++
        }
        return sb.toString()
    }

    private fun setUiProgress(pct: Int, msg: String) {
        progressBar.visibility = View.VISIBLE
        tvStatus.visibility = View.VISIBLE
        progressBar.progress = pct.coerceIn(0, 100)
        tvStatus.text = msg
    }

    private fun startTranscription() {
        updateNetworkBadge()
        val apiKey = etApiKey.text.toString().trim()
        val uri = selectedUri
        if (apiKey.isEmpty()) {
            Toast.makeText(this, "Paste your free Groq API Key first.", Toast.LENGTH_LONG).show()
            return
        }
        if (uri == null) {
            Toast.makeText(this, "Select an audio or video file first.", Toast.LENGTH_SHORT).show()
            return
        }
        if (!isOnline()) {
            Toast.makeText(this, "Internet offline hai — Online mode ke liye data on karein ya Mic use karein.", Toast.LENGTH_LONG).show()
            return
        }

        val modeIdx = spOutputMode.selectedItemPosition
        val isTranslate = modeIdx == 2
        val lang = when (modeIdx) {
            0 -> "hi"
            1 -> "en"
            else -> null
        }
        val modelName = if (spModel.selectedItemPosition == 1) "whisper-large-v3-turbo" else "whisper-large-v3"
        val autoFix = cbAutoFix.isChecked

        btnStart.isEnabled = false
        setUiProgress(5, "Decoding & creating smart 45s zero-skip chunks...")

        currentJob?.cancel()
        currentJob = CoroutineScope(Dispatchers.IO).launch {
            val workDir = File(cacheDir, "ts_work_${System.currentTimeMillis()}").apply { mkdirs() }
            try {
                val chunks = AudioChunker.extractWavChunks(this@MainActivity, uri, workDir) { msg ->
                    runOnUiThread { setUiProgress(12, msg) }
                }
                if (chunks.isEmpty()) throw RuntimeException("Could not extract audio from file.")

                val allSegs = mutableListOf<Segment>()
                var prevContext: String? = null
                chunks.forEachIndexed { idx, chunk ->
                    val pct = 15 + ((idx * 68) / chunks.size)
                    withContext(Dispatchers.Main) {
                        setUiProgress(pct, "Transcribing Part ${idx + 1}/${chunks.size} (${formatInlineTime(chunk.offsetSec)}+)...")
                    }
                    val segs = GroqApi.transcribeChunkWithGuard(
                        apiKey = apiKey,
                        chunk = chunk,
                        isTranslate = isTranslate,
                        language = lang,
                        modelName = modelName,
                        contextPrompt = prevContext
                    )
                    allSegs.addAll(segs)
                    val joined = segs.joinToString(" ") { it.text }.trim()
                    if (joined.isNotEmpty()) {
                        prevContext = joined.takeLast(160)
                    }
                    if (chunks.size > 12 && idx + 1 < chunks.size) {
                        try { Thread.sleep(1000L) } catch (_: InterruptedException) {}
                    }
                }

                var fixedCount = 0
                val finalSegs = if (autoFix && allSegs.isNotEmpty()) {
                    val pr = GroqApi.proofreadSegments(apiKey, allSegs, modeIdx == 0) { b, t ->
                        runOnUiThread {
                            setUiProgress(84 + ((b * 15) / t), "Auto-Fixing Hindi Spelling ($b/$t)...")
                        }
                    }
                    fixedCount = pr.fixedCount
                    pr.segments
                } else {
                    allSegs
                }

                val inlineText = buildInline(finalSegs)
                withContext(Dispatchers.Main) {
                    currentSegments = finalSegs
                    val fixNote = if (autoFix) " · Spelling fixed on $fixedCount lines" else ""
                    setUiProgress(100, "Done! ${finalSegs.size} timestamps$fixNote")
                    resultCard.visibility = View.VISIBLE
                    etOutput.setText(inlineText)
                    btnStart.isEnabled = true
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    setUiProgress(0, "Error: ${e.message}")
                    btnStart.isEnabled = true
                    Toast.makeText(this@MainActivity, "Error: ${e.message}", Toast.LENGTH_LONG).show()
                }
            } finally {
                workDir.deleteRecursively()
            }
        }
    }

    private fun saveTextToDownloads(content: String, ext: String, mime: String) {
        if (content.isBlank()) return
        val base = selectedName.substringBeforeLast('.').replace(Regex("[^a-zA-Z0-9_\u0900-\u097F-]+"), "_").take(40)
        val stamp = SimpleDateFormat("HHmmss", Locale.US).format(Date())
        val fileName = "${base.ifEmpty { "transcript" }}_$stamp.$ext"

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val cv = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                    ?: throw RuntimeException("Could not create file in Downloads")
                contentResolver.openOutputStream(uri)?.use { it.write(content.toByteArray(Charsets.UTF_8)) }
            } else {
                @Suppress("DEPRECATION")
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                dir.mkdirs()
                File(dir, fileName).writeText(content, Charsets.UTF_8)
            }
            Toast.makeText(this, "Saved to Downloads/$fileName", Toast.LENGTH_LONG).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Save failed: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }
}
