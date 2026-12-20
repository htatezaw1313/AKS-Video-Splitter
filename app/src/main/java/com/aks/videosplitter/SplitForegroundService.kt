package com.aks.videosplitter

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.media.*
import android.net.Uri
import android.os.*
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

class SplitForegroundService : Service() {

    companion object {
        const val CHANNEL_ID = "aks_splitter_channel"
        const val NOTIF_ID = 9101
        const val NOTIF_DONE_ID = 9102
        const val ACTION_START = "com.aks.videosplitter.ACTION_START"
        const val ACTION_CANCEL = "com.aks.videosplitter.ACTION_CANCEL"
        const val EXTRA_URI = "video_uri"
        const val EXTRA_NAME = "video_name"
        const val EXTRA_SIZE = "video_size"
        const val EXTRA_SPLIT_SEC = "split_sec"
        const val EXTRA_PROJECT_ID = "project_id"
        private const val UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

        @Volatile var isRunning = false
        var listener: ((JSONObject) -> Unit)? = null
    }

    private val cancelled = AtomicBoolean(false)
    private var wakeLock: PowerManager.WakeLock? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                cancelled.set(true)
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val uriStr = intent.getStringExtra(EXTRA_URI) ?: run { stopSelf(); return START_NOT_STICKY }
                val name = intent.getStringExtra(EXTRA_NAME) ?: "Video.mp4"
                val sizeBytes = intent.getLongExtra(EXTRA_SIZE, 0L)
                val splitSec = intent.getLongExtra(EXTRA_SPLIT_SEC, 300L).coerceAtLeast(2L)
                val projectId = intent.getStringExtra(EXTRA_PROJECT_ID) ?: ("proj_" + System.currentTimeMillis())

                cancelled.set(false)
                isRunning = true
                val isHttp = uriStr.startsWith("http://", true) || uriStr.startsWith("https://", true)
                startForegroundCompat(0, if (isHttp) "URL Stream ချိတ်ဆက်နေသည်..." else "AKS Fast Splitter စတင်နေသည်...")
                acquireWakeLock()

                Thread {
                    runFastSplit(uriStr, name, sizeBytes, splitSec, projectId, isHttp)
                }.start()
            }
        }
        return START_NOT_STICKY
    }

    private fun resolveFinalUrl(urlStr: String): String {
        return try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                instanceFollowRedirects = true
                connectTimeout = 15000
                readTimeout = 15000
                setRequestProperty("User-Agent", UA)
            }
            conn.responseCode
            val resolved = conn.url.toString()
            conn.disconnect()
            resolved
        } catch (_: Exception) {
            urlStr
        }
    }

    private fun runFastSplit(
        uriStr: String,
        videoName: String,
        sizeBytes: Long,
        splitSec: Long,
        projectId: String,
        isHttp: Boolean
    ) {
        val projDir = ProjectStore.getProjectDir(applicationContext, projectId)
        var pfd: ParcelFileDescriptor? = null
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        val httpHeaders = hashMapOf("User-Agent" to UA)

        try {
            val resolvedUrl = if (isHttp) resolveFinalUrl(uriStr) else uriStr

            if (!isHttp) {
                pfd = contentResolver.openFileDescriptor(Uri.parse(uriStr), "r")
                    ?: throw IllegalStateException("ဗီဒီယိုဖိုင် ဖွင့်၍မရပါ")
            }

            // 1. Grab metadata & thumbnail directly (zero full-file download!)
            var totalDurMs = 0L
            var rotationDeg = 0
            val mmr = MediaMetadataRetriever()
            try {
                if (isHttp) {
                    mmr.setDataSource(resolvedUrl, httpHeaders)
                } else {
                    mmr.setDataSource(pfd!!.fileDescriptor)
                }
                totalDurMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                rotationDeg = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                val bmp = mmr.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: mmr.getFrameAtTime(0L)
                if (bmp != null) {
                    val scaled = scaleThumb(bmp, 360)
                    FileOutputStream(File(projDir, "thumb.jpg")).use { fos ->
                        scaled.compress(Bitmap.CompressFormat.JPEG, 82, fos)
                    }
                    if (scaled !== bmp) scaled.recycle()
                    bmp.recycle()
                }
            } catch (_: Exception) {
            } finally {
                try { mmr.release() } catch (_: Exception) {}
            }

            if (isHttp) {
                extractor.setDataSource(resolvedUrl, httpHeaders)
            } else {
                extractor.setDataSource(pfd!!.fileDescriptor)
            }

            var srcVideoTrack = -1
            var srcAudioTrack = -1
            var videoFormat: MediaFormat? = null
            var audioFormat: MediaFormat? = null
            var maxBufSize = 2 * 1024 * 1024

            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (srcVideoTrack < 0 && mime.startsWith("video/")) {
                    srcVideoTrack = i
                    videoFormat = fmt
                    if (totalDurMs <= 0L && fmt.containsKey(MediaFormat.KEY_DURATION)) {
                        totalDurMs = fmt.getLong(MediaFormat.KEY_DURATION) / 1000L
                    }
                    if (rotationDeg == 0 && fmt.containsKey(MediaFormat.KEY_ROTATION)) {
                        rotationDeg = fmt.getInteger(MediaFormat.KEY_ROTATION)
                    }
                    if (fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                        maxBufSize = maxOf(maxBufSize, fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
                    }
                } else if (srcAudioTrack < 0 && mime.startsWith("audio/")) {
                    srcAudioTrack = i
                    audioFormat = fmt
                }
            }

            if (srcVideoTrack < 0 || videoFormat == null) {
                throw IllegalStateException(
                    if (isHttp) "Direct MP4/MKV ဗီဒီယို Link မဟုတ်ပါ (File-to-Link Bot မှ Direct Link ထည့်ပါ)"
                    else "ဗီဒီယို Track မတွေ့ပါ (MP4/MOV/MKV ဖိုင်ရွေးပေးပါ)"
                )
            }

            extractor.selectTrack(srcVideoTrack)
            if (srcAudioTrack >= 0) extractor.selectTrack(srcAudioTrack)

            val expectedParts = if (totalDurMs > 0) {
                ((totalDurMs + (splitSec * 1000L) - 1) / (splitSec * 1000L)).toInt().coerceAtLeast(1)
            } else 1

            val partsArr = JSONArray()
            val projJson = JSONObject().apply {
                put("id", projectId)
                put("name", videoName)
                put("sizeBytes", sizeBytes)
                put("totalDurMs", totalDurMs)
                put("splitSec", splitSec)
                put("expectedParts", expectedParts)
                put("hasThumb", File(projDir, "thumb.jpg").exists())
                put("sourceType", if (isHttp) "url" else "file")
                put("status", "splitting")
                put("progress", 0)
                put("createdAt", System.currentTimeMillis())
                put("parts", partsArr)
            }
            ProjectStore.saveProjectJson(applicationContext, projJson)
            emitEvent(
                "project_created",
                projectId,
                0,
                if (isHttp) "URL Stream မှ Part-1 ခွဲနေသည်..." else "အပိုင်းခွဲနေသည် (Part-1)...",
                projJson
            )

            val buffer = ByteBuffer.allocateDirect(maxBufSize.coerceAtMost(8 * 1024 * 1024))
            val info = MediaCodec.BufferInfo()
            val targetDurUs = splitSec * 1_000_000L
            val splitToleranceUs = 250_000L

            var partIndex = 1
            var currentOutFile = File(projDir, "Part-$partIndex.mp4")
            var muxVideoTrack = -1
            var muxAudioTrack = -1
            var muxStarted = false
            var wroteVideoFrame = false
            var segStartUs = -1L
            var segEndUs = 0L
            var lastNotifyMs = 0L

            fun openNewMuxer(outFile: File): MediaMuxer {
                val m = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                if (rotationDeg != 0) m.setOrientationHint(rotationDeg)
                muxVideoTrack = m.addTrack(videoFormat)
                muxAudioTrack = if (audioFormat != null) {
                    try { m.addTrack(audioFormat) } catch (_: Exception) { -1 }
                } else -1
                m.start()
                muxStarted = true
                wroteVideoFrame = false
                return m
            }

            fun finalizeCurrentPart(endUs: Long) {
                val m = muxer ?: return
                muxer = null
                try {
                    if (muxStarted && wroteVideoFrame) {
                        m.stop()
                    }
                } catch (_: Exception) {
                } finally {
                    try { m.release() } catch (_: Exception) {}
                }
                muxStarted = false

                if (wroteVideoFrame && currentOutFile.exists() && currentOutFile.length() > 1024) {
                    val startMs = (segStartUs.coerceAtLeast(0L)) / 1000L
                    val endMs = (endUs.coerceAtLeast(segStartUs)) / 1000L
                    val partObj = JSONObject().apply {
                        put("index", partIndex)
                        put("title", "Part-$partIndex")
                        put("fileName", currentOutFile.name)
                        put("startMs", startMs)
                        put("endMs", endMs)
                        put("durationMs", (endMs - startMs).coerceAtLeast(500L))
                        put("sizeBytes", currentOutFile.length())
                        put("saved", false)
                    }
                    partsArr.put(partObj)
                    val pct = if (totalDurMs > 0) ((endMs * 99) / totalDurMs).toInt().coerceIn(1, 99) else 50
                    projJson.put("progress", pct)
                    ProjectStore.saveProjectJson(applicationContext, projJson)
                    updateNotif(pct, "$videoName ($pct%)", "Part-$partIndex ပြီးပြီ • နောက်အပိုင်း ခွဲနေသည်...")
                    emitEvent("part_done", projectId, pct, "Part-$partIndex ပြီးပါပြီ", projJson)
                } else {
                    currentOutFile.delete()
                }
            }

            muxer = openNewMuxer(currentOutFile)

            while (!cancelled.get()) {
                val trackIdx = extractor.sampleTrackIndex
                if (trackIdx < 0) break

                buffer.clear()
                val sampleSize = extractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break

                val sampleTimeUs = extractor.sampleTime
                val sampleFlags = extractor.sampleFlags
                val isVideo = (trackIdx == srcVideoTrack)
                val isKeyFrame = isVideo && ((sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0)

                if (segStartUs < 0L) {
                    segStartUs = sampleTimeUs
                }

                if (isKeyFrame && wroteVideoFrame && (sampleTimeUs - segStartUs) >= (targetDurUs - splitToleranceUs)) {
                    finalizeCurrentPart(sampleTimeUs)
                    partIndex++
                    currentOutFile = File(projDir, "Part-$partIndex.mp4")
                    segStartUs = sampleTimeUs
                    muxer = openNewMuxer(currentOutFile)
                }

                val targetMuxTrack = if (isVideo) muxVideoTrack else muxAudioTrack
                if (targetMuxTrack >= 0 && muxer != null) {
                    val relPtsUs = (sampleTimeUs - segStartUs).coerceAtLeast(0L)
                    var muxFlags = 0
                    if ((sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        muxFlags = muxFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME
                    }
                    info.offset = 0
                    info.size = sampleSize
                    info.presentationTimeUs = relPtsUs
                    info.flags = muxFlags
                    muxer!!.writeSampleData(targetMuxTrack, buffer, info)
                    if (isVideo) {
                        wroteVideoFrame = true
                        if (sampleTimeUs > segEndUs) segEndUs = sampleTimeUs
                    }
                }

                val now = System.currentTimeMillis()
                if (now - lastNotifyMs > 350 && totalDurMs > 0) {
                    lastNotifyMs = now
                    val curMs = sampleTimeUs / 1000L
                    val pct = ((curMs * 99) / totalDurMs).toInt().coerceIn(0, 99)
                    projJson.put("progress", pct)
                    val prefix = if (isHttp) "🌐 Stream " else ""
                    updateNotif(pct, "$videoName ($pct%)", "${prefix}Part-$partIndex ခွဲနေသည်... ($pct%)")
                    emitEvent("progress", projectId, pct, "${prefix}Part-$partIndex ခွဲနေသည်...", null)
                }

                extractor.advance()
            }

            if (cancelled.get()) {
                try { muxer?.release() } catch (_: Exception) {}
                ProjectStore.deleteProject(applicationContext, projectId)
                emitEvent("cancelled", projectId, 0, "အပိုင်းခွဲခြင်း ပယ်ဖျက်လိုက်ပါပြီ", null)
            } else {
                val finalEndUs = maxOf(segEndUs, totalDurMs * 1000L)
                finalizeCurrentPart(finalEndUs)
                projJson.put("status", "done")
                projJson.put("progress", 100)
                ProjectStore.saveProjectJson(applicationContext, projJson)
                showDoneNotif(videoName, "စုစုပေါင်း ${partsArr.length()} ပိုင်း ခွဲပြီးပါပြီ (Private Project)")
                emitEvent("done", projectId, 100, "${partsArr.length()} ပိုင်း ခွဲပြီးပါပြီ ✓", projJson)
            }
        } catch (e: Exception) {
            try { muxer?.release() } catch (_: Exception) {}
            if (ProjectStore.loadProjectJson(applicationContext, projectId)?.optJSONArray("parts")?.length() == 0) {
                ProjectStore.deleteProject(applicationContext, projectId)
            }
            val raw = e.localizedMessage ?: "အပိုင်းခွဲရာတွင် Error ဖြစ်သွားပါသည်"
            val msg = if (isHttp && (raw.contains("instantiate", true) || raw.contains("Failed", true))) {
                "URL Stream ဖတ်၍မရပါ — Direct MP4 Link ဟုတ်/မဟုတ် (သို့) VPN စစ်ပေးပါ"
            } else raw
            emitEvent("error", projectId, 0, msg, null)
        } finally {
            try { extractor.release() } catch (_: Exception) {}
            try { pfd?.close() } catch (_: Exception) {}
            finishService()
        }
    }

    private fun scaleThumb(src: Bitmap, maxW: Int): Bitmap {
        if (src.width <= maxW) return src
        val ratio = maxW.toFloat() / src.width.toFloat()
        val h = (src.height * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, maxW, h, true)
    }

    private fun emitEvent(type: String, projectId: String, pct: Int, message: String, project: JSONObject?) {
        val ev = JSONObject().apply {
            put("type", type)
            put("projectId", projectId)
            put("pct", pct)
            put("message", message)
            if (project != null) put("project", project)
        }
        mainHandler.post { listener?.invoke(ev) }
    }

    private fun finishService() {
        isRunning = false
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun startForegroundCompat(pct: Int, text: String) {
        val n = buildNotif(pct, "AKS Video Splitter", text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun buildNotif(pct: Int, title: String, text: String): Notification {
        val openPi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply { flags = Intent.FLAG_ACTIVITY_SINGLE_TOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cancelPi = PendingIntent.getService(
            this, 1,
            Intent(this, SplitForegroundService::class.java).apply { action = ACTION_CANCEL },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_split)
            .setContentTitle(title)
            .setContentText(text)
            .setProgress(100, pct, pct == 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPi)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelPi)
            .build()
    }

    private fun updateNotif(pct: Int, title: String, text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotif(pct, title, text))
    }

    private fun showDoneNotif(title: String, text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val openPi = PendingIntent.getActivity(
            this, 2,
            Intent(this, MainActivity::class.java).apply { flags = Intent.FLAG_ACTIVITY_SINGLE_TOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(this, "${CHANNEL_ID}_done")
            .setSmallIcon(R.drawable.ic_stat_split)
            .setContentTitle("အပိုင်းခွဲပြီးပါပြီ: $title")
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(openPi)
            .build()
        nm.notify(NOTIF_DONE_ID, n)
    }

    private fun createChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "AKS Splitter Progress", NotificationManager.IMPORTANCE_LOW))
            nm.createNotificationChannel(NotificationChannel("${CHANNEL_ID}_done", "AKS Splitter Complete", NotificationManager.IMPORTANCE_DEFAULT))
        }
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AKSSplitter::WakeLock")
            wakeLock?.acquire(2 * 60 * 60 * 1000L)
        } catch (_: Exception) {}
    }

    private fun releaseWakeLock() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        wakeLock = null
    }
}
