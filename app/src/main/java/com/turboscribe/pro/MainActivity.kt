package com.turboscribe.pro

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.speech.RecognizerIntent
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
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

class MainActivity : AppCompatActivity() {

    private val prefs by lazy { getSharedPreferences("turboscribe_prefs", Context.MODE_PRIVATE) }
    private var selectedUri: Uri? = null
    private var selectedName: String = "audio"
    private var currentSegments: List<Segment> = emptyList()
    private var currentJob: Job? = null

    private lateinit var tvNetBadge: TextView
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

    private val pickFileLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            selectedUri = uri
            selectedName = queryFileName(uri)
            tvSelectedFile.text = "Selected: $selectedName"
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

        // Restore permanently saved Groq API Key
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

        btnPickAudio.setOnClickListener {
            pickFileLauncher.launch(arrayOf("audio/*", "video/*"))
        }

        btnOfflineMic.setOnClickListener {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, if (spOutputMode.selectedItemPosition == 1) "en-IN" else "hi-IN")
                putExtra(RecognizerIntent.EXTRA_PROMPT, "Bolna shuru karein...")
            }
            try {
                speechLauncher.launch(intent)
            } catch (_: Exception) {
                Toast.makeText(this, "Voice dictation not available on this device.", Toast.LENGTH_SHORT).show()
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

        btnSaveTxt.setOnClickListener {
            saveToDownloads(etOutput.text.toString(), "txt", "text/plain")
        }

        btnSaveSrt.setOnClickListener {
            saveToDownloads(buildSrt(currentSegments), "srt", "application/x-subrip")
        }
    }

    override fun onResume() {
        super.onResume()
        updateNetworkBadge()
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
            sb.append("$i
${formatSrtTime(s.start)} --> ${formatSrtTime(end)}
${s.text.trim()}

")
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
        setUiProgress(5, "Decoding & splitting audio into 5-min chunks...")

        currentJob?.cancel()
        currentJob = CoroutineScope(Dispatchers.IO).launch {
            val workDir = File(cacheDir, "ts_work_${System.currentTimeMillis()}").apply { mkdirs() }
            try {
                val chunks = AudioChunker.extractWavChunks(this@MainActivity, uri, workDir) { msg ->
                    runOnUiThread { setUiProgress(12, msg) }
                }
                if (chunks.isEmpty()) throw RuntimeException("Could not extract audio from file.")

                val allSegs = mutableListOf<Segment>()
                chunks.forEachIndexed { idx, chunk ->
                    val pct = 15 + ((idx * 70) / chunks.size)
                    withContext(Dispatchers.Main) {
                        setUiProgress(pct, "Transcribing Chunk ${idx + 1}/${chunks.size} (${formatInlineTime(chunk.offsetSec)}+)...")
                    }
                    val segs = GroqApi.transcribeChunk(apiKey, chunk.file, chunk.offsetSec, isTranslate, lang, modelName)
                    allSegs.addAll(segs)
                }

                val finalSegs = if (autoFix && allSegs.isNotEmpty()) {
                    GroqApi.proofreadSegments(apiKey, allSegs, modeIdx == 0) { b, t ->
                        runOnUiThread {
                            setUiProgress(86 + ((b * 12) / t), "Auto-Fixing Spelling ($b/$t)...")
                        }
                    }
                } else {
                    allSegs
                }

                val inlineText = buildInline(finalSegs)
                withContext(Dispatchers.Main) {
                    currentSegments = finalSegs
                    setUiProgress(100, "Done! ${finalSegs.size} timestamps generated.")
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

    private fun saveToDownloads(content: String, ext: String, mime: String) {
        if (content.isBlank()) return
        val base = selectedName.substringBeforeLast('.').replace(Regex("[^a-zA-Z0-9_\-\u0900-\u097F]+"), "_").take(40)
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
