package com.ims.turboscribe.v5

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private val mergeUris = mutableListOf<Uri>()
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private val webFilePicker = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val cb = filePathCallback
        filePathCallback = null
        if (cb == null) return@registerForActivityResult
        if (result.resultCode == RESULT_OK && result.data != null) {
            val data = result.data!!
            val uris = mutableListOf<Uri>()
            val clip = data.clipData
            if (clip != null) {
                for (i in 0 until clip.itemCount) {
                    clip.getItemAt(i).uri?.let { uris.add(it) }
                }
            } else {
                data.data?.let { uris.add(it) }
            }
            cb.onReceiveValue(if (uris.isNotEmpty()) uris.toTypedArray() else null)
        } else {
            cb.onReceiveValue(null)
        }
    }

    private val mergeAudioPicker = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            val data = result.data!!
            val picked = mutableListOf<Uri>()
            val clip = data.clipData
            if (clip != null) {
                for (i in 0 until clip.itemCount) {
                    clip.getItemAt(i).uri?.let { picked.add(it) }
                }
            } else {
                data.data?.let { picked.add(it) }
            }
            for (u in picked) {
                try {
                    contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: Exception) {}
                mergeUris.add(u)
            }
            pushMergeListToWeb()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        webView = WebView(this)
        setContentView(webView)

        val ws = webView.settings
        ws.javaScriptEnabled = true
        ws.domStorageEnabled = true
        ws.allowFileAccess = true
        ws.allowContentAccess = true
        ws.mediaPlaybackRequiresUserGesture = false
        ws.cacheMode = WebSettings.LOAD_DEFAULT
        ws.databaseEnabled = true

        webView.webViewClient = WebViewClient()
        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView?,
                callback: ValueCallback<Array<Uri>>?,
                params: FileChooserParams?
            ): Boolean {
                filePathCallback?.onReceiveValue(null)
                filePathCallback = callback
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, params?.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE)
                }
                try {
                    webFilePicker.launch(intent)
                } catch (_: Exception) {
                    filePathCallback?.onReceiveValue(null)
                    filePathCallback = null
                    return false
                }
                return true
            }
        }

        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")
        webView.loadUrl("file:///android_asset/index.html")
    }

    private fun pushMergeListToWeb() {
        val arr = JSONArray()
        for ((idx, uri) in mergeUris.withIndex()) {
            val obj = JSONObject()
            obj.put("index", idx)
            obj.put("name", SameQualityAudioMerger.getDisplayName(this, uri))
            arr.put(obj)
        }
        val js = "window.onNativeMergeList && window.onNativeMergeList(${JSONObject.quote(arr.toString())});"
        runOnUiThread { webView.evaluateJavascript(js, null) }
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun copyText(text: String) {
            runOnUiThread {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("TurboScribe", text))
                Toast.makeText(this@MainActivity, "Copied to clipboard", Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface
        fun saveTextFile(fileName: String, content: String, mimeType: String): String {
            return try {
                val safeName = fileName.replace(Regex("[^a-zA-Z0-9._\-]"), "_")
                val bytes = content.toByteArray(Charsets.UTF_8)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                        put(MediaStore.Downloads.MIME_TYPE, mimeType)
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: return "ERR: Could not create Downloads file"
                    contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                } else {
                    val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                    dir.mkdirs()
                    FileOutputStream(File(dir, safeName)).use { it.write(bytes) }
                }
                runOnUiThread {
                    Toast.makeText(this@MainActivity, "Saved: Downloads/$safeName", Toast.LENGTH_LONG).show()
                }
                "OK:Downloads/$safeName"
            } catch (e: Exception) {
                "ERR:${e.message}"
            }
        }

        @JavascriptInterface
        fun pickMergeAudioFiles() {
            runOnUiThread {
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }
                mergeAudioPicker.launch(intent)
            }
        }

        @JavascriptInterface
        fun removeMergeAudio(index: Int) {
            runOnUiThread {
                if (index in mergeUris.indices) {
                    mergeUris.removeAt(index)
                    pushMergeListToWeb()
                }
            }
        }

        @JavascriptInterface
        fun moveMergeAudio(index: Int, delta: Int) {
            runOnUiThread {
                val target = index + delta
                if (index in mergeUris.indices && target in mergeUris.indices) {
                    val item = mergeUris.removeAt(index)
                    mergeUris.add(target, item)
                    pushMergeListToWeb()
                }
            }
        }

        @JavascriptInterface
        fun clearMergeAudio() {
            runOnUiThread {
                mergeUris.clear()
                pushMergeListToWeb()
            }
        }

        @JavascriptInterface
        fun runSameQualityMerge(customName: String) {
            val snapshot = mergeUris.toList()
            ioExecutor.execute {
                val res = SameQualityAudioMerger.merge(this@MainActivity, snapshot, customName)
                val obj = JSONObject().apply {
                    put("success", res.success)
                    put("fileName", res.fileName)
                    put("formatLabel", res.formatLabel)
                    put("sizeBytes", res.sizeBytes)
                    put("error", res.error)
                }
                val js = "window.onNativeMergeDone && window.onNativeMergeDone(${JSONObject.quote(obj.toString())});"
                runOnUiThread {
                    webView.evaluateJavascript(js, null)
                    if (res.success) {
                        Toast.makeText(this@MainActivity, "Merged: Downloads/${res.fileName}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }
}
