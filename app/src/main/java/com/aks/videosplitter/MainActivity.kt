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
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var rootLayout: FrameLayout
    private lateinit var fileServer: LocalFileServer
    private var isImmersive = false

    companion object {
        private const val UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
    }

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

    private fun inspectDirectUrl(rawUrl: String): JSONObject {
        val res = JSONObject()
        val urlStr = rawUrl.trim()
        if (!urlStr.startsWith("http://", true) && !urlStr.startsWith("https://", true)) {
            return res.put("ok", false).put("error", "http:// သို့မဟုတ် https:// ဖြင့်စသော Direct Link ထည့်ပါ")
        }
        val lower = urlStr.lowercase()
        if (lower.contains("t.me/") || lower.contains("telegram.me/")) {
            return res.put("ok", false).put(
                "error",
                "t.me လင့်ခ် တိုက်ရိုက်မရပါ — Telegram File-to-Link Bot မှ ထုတ်ပေးသော Direct Link ထည့်ပေးပါ"
            )
        }

        return try {
            var conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                instanceFollowRedirects = true
                connectTimeout = 15000
                readTimeout = 15000
                setRequestProperty("User-Agent", UA)
            }
            var code = conn.responseCode
            var contentType = conn.contentType ?: ""
            var contentLength = conn.contentLengthLong
            var disposition = conn.getHeaderField("Content-Disposition") ?: ""
            var finalUrl = conn.url.toString()
            conn.disconnect()

            if (code >= 400 || contentLength <= 0L) {
                conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = true
                    connectTimeout = 15000
                    readTimeout = 15000
                    setRequestProperty("User-Agent", UA)
                    setRequestProperty("Range", "bytes=0-0")
                }
                code = conn.responseCode
                contentType = conn.contentType ?: contentType
                val cr = conn.getHeaderField("Content-Range") ?: ""
                if (cr.contains("/")) {
                    contentLength = cr.substringAfter("/").trim().toLongOrNull() ?: contentLength
                } else if (conn.contentLengthLong > 0) {
                    contentLength = conn.contentLengthLong
                }
                if (disposition.isEmpty()) disposition = conn.getHeaderField("Content-Disposition") ?: ""
                finalUrl = conn.url.toString()
                conn.disconnect()
            }

            if (code !in 200..399) {
                return res.put("ok", false).put("error", "Server error: HTTP $code")
            }
            if (contentType.contains("text/html", ignoreCase = true)) {
                return res.put("ok", false).put("error", "Direct ဗီဒီယိုဖိုင် Link မဟုတ်ဘဲ Web Page ဖြစ်နေပါသည်")
            }

            val name = guessUrlFileName(finalUrl, disposition)
            var durMs = 0L
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(finalUrl, hashMapOf("User-Agent" to UA))
                durMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            } catch (_: Exception) {
            } finally {
                try { mmr.release() } catch (_: Exception) {}
            }

            res.put("ok", true)
            res.put("uri", finalUrl)
            res.put("name", name)
            res.put("sizeBytes", contentLength.coerceAtLeast(0L))
            res.put("durationMs", durMs)
        } catch (e: Exception) {
            res.put("ok", false).put("error", e.localizedMessage ?: "Link စစ်ဆေး၍မရပါ (VPN စစ်ကြည့်ပါ)")
        }
    }

    private fun guessUrlFileName(urlStr: String, disposition: String): String {
        val cdMatch = Regex("""filename="?([^";]+)"?""").find(disposition)
        if (cdMatch != null) {
            return cdMatch.groupValues[1].replace(Regex("""[^a-zA-Z0-9._\-() ]"""), "_").take(80)
        }
        val path = urlStr.substringBefore("?").substringAfterLast("/")
        if (path.isNotBlank() && path.contains(".")) {
            val decoded = try { URLDecoder.decode(path, "UTF-8") } catch (_: Exception) { path }
            return decoded.replace(Regex("""[^a-zA-Z0-9._\-() ]"""), "_").take(80)
        }
        return "Stream_Video_${System.currentTimeMillis() % 100000}.mp4"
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
        fun inspectVideoUrl(url: String) {
            Thread {
                val info = inspectDirectUrl(url)
                evalJs("window.onNativeUrlInspected && window.onNativeUrlInspected(${JSONObject.quote(info.toString())});")
            }.start()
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
