package com.aks.videosplitter

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var rootLayout: FrameLayout
    private lateinit var fileServer: LocalFileServer
    private var isImmersive = false

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    private val pickVideoLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {}
            Thread {
                val info = inspectVideoUri(uri)
                evalJs("window.onNativeVideoPicked && window.onNativeVideoPicked(${JSONObject.quote(info.toString())});")
            }.start()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        fileServer = LocalFileServer(ProjectStore.getRootDir(applicationContext))
        fileServer.start()

        webView = WebView(this).apply {
            setBackgroundColor(0xFF070A12.toInt())
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            addJavascriptInterface(SplitterBridge(), "SplitterBridge")
            webViewClient = WebViewClient()
        }

        rootLayout = FrameLayout(this).apply {
            setBackgroundColor(0xFF070A12.toInt())
            addView(webView)
        }
        setContentView(rootLayout)

        ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { v, ins ->
            if (isImmersive) {
                v.setPadding(0, 0, 0, 0)
            } else {
                val b = ins.getInsets(WindowInsetsCompat.Type.systemBars())
                v.setPadding(b.left, b.top, b.right, b.bottom)
            }
            ins
        }

        SplitForegroundService.listener = { ev ->
            evalJs("window.onSplitEvent && window.onSplitEvent(${JSONObject.quote(ev.toString())});")
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                evalJs("window.onAndroidBack && window.onAndroidBack();")
            }
        })

        webView.loadUrl("file:///android_asset/index.html")
    }

    private fun inspectVideoUri(uri: Uri): JSONObject {
        var name = "Video.mp4"
        var size = 0L
        var durMs = 0L
        try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                if (c.moveToFirst()) {
                    if (nameIdx >= 0) name = c.getString(nameIdx) ?: name
                    if (sizeIdx >= 0) size = c.getLong(sizeIdx)
                }
            }
        } catch (_: Exception) {}

        val mmr = MediaMetadataRetriever()
        try {
            contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                mmr.setDataSource(pfd.fileDescriptor)
                durMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            }
        } catch (_: Exception) {
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }

        return JSONObject().apply {
            put("uri", uri.toString())
            put("name", name)
            put("sizeBytes", size)
            put("durationMs", durMs)
        }
    }

    private fun applyFullscreen(enable: Boolean, landscape: Boolean) {
        isImmersive = enable
        val ctrl = WindowCompat.getInsetsController(window, window.decorView)
        if (enable) {
            ctrl.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            ctrl.hide(WindowInsetsCompat.Type.systemBars())
            requestedOrientation = if (landscape) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } else {
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
            rootLayout.setPadding(0, 0, 0, 0)
        } else {
            ctrl.show(WindowInsetsCompat.Type.systemBars())
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            ViewCompat.requestApplyInsets(rootLayout)
        }
    }

    private fun evalJs(js: String) {
        runOnUiThread {
            try { webView.evaluateJavascript(js, null) } catch (_: Exception) {}
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        SplitForegroundService.listener = null
        fileServer.stop()
    }

    inner class SplitterBridge {
        @JavascriptInterface
        fun getServerPort(): Int = fileServer.port

        @JavascriptInterface
        fun pickVideo() {
            runOnUiThread { pickVideoLauncher.launch(arrayOf("video/*")) }
        }

        @JavascriptInterface
        fun listProjects(): String {
            return ProjectStore.listProjectsJson(applicationContext).toString()
        }

        @JavascriptInterface
        fun startSplit(uri: String, name: String, sizeBytes: Long, splitSec: Long): String {
            val projId = "proj_${System.currentTimeMillis()}"
            runOnUiThread {
                val intent = Intent(this@MainActivity, SplitForegroundService::class.java).apply {
                    action = SplitForegroundService.ACTION_START
                    putExtra(SplitForegroundService.EXTRA_URI, uri)
                    putExtra(SplitForegroundService.EXTRA_NAME, name)
                    putExtra(SplitForegroundService.EXTRA_SIZE, sizeBytes)
                    putExtra(SplitForegroundService.EXTRA_SPLIT_SEC, splitSec)
                    putExtra(SplitForegroundService.EXTRA_PROJECT_ID, projId)
                }
                ContextCompat.startForegroundService(this@MainActivity, intent)
            }
            return projId
        }

        @JavascriptInterface
        fun cancelSplit() {
            runOnUiThread {
                val intent = Intent(this@MainActivity, SplitForegroundService::class.java).apply {
                    action = SplitForegroundService.ACTION_CANCEL
                }
                startService(intent)
            }
        }

        @JavascriptInterface
        fun deleteProject(projectId: String): Boolean {
            return ProjectStore.deleteProject(applicationContext, projectId)
        }

        @JavascriptInterface
        fun savePartToGallery(projectId: String, partFileName: String) {
            Thread {
                val (ok, msg) = ProjectStore.savePartToGallery(applicationContext, projectId, partFileName)
                val obj = JSONObject().apply {
                    put("ok", ok)
                    put("projectId", projectId)
                    put("fileName", partFileName)
                    put("message", msg)
                }
                evalJs("window.onPartSaved && window.onPartSaved(${JSONObject.quote(obj.toString())});")
            }.start()
        }

        @JavascriptInterface
        fun setPlayerMode(enable: Boolean, landscape: Boolean) {
            runOnUiThread { applyFullscreen(enable, landscape) }
        }

        @JavascriptInterface
        fun setBrightness(level: Float) {
            runOnUiThread {
                val lp = window.attributes
                lp.screenBrightness = level.coerceIn(0.05f, 1.0f)
                window.attributes = lp
            }
        }

        @JavascriptInterface
        fun setVolume(level: Float) {
            runOnUiThread {
                try {
                    val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                    val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    val target = (level.coerceIn(0f, 1f) * maxVol).toInt()
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun getVolume(): Float {
            return try {
                val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                cur.toFloat() / max.toFloat()
            } catch (_: Exception) { 0.7f }
        }

        @JavascriptInterface
        fun minimizeApp() {
            runOnUiThread { moveTaskToBack(true) }
        }
    }
}
