package com.vidflix.lite

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.annotation.RequiresApi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File

const val APP_NAME = "VIDSNAP"
const val PID = "vidlite-download"
const val ACTION_STOP = "com.vidflix.lite.STOP"
private const val CHANNEL = "dl"
private const val NID = 1

/** Shared download state (service writes, UI reads). */
object DlState {
    var running by mutableStateOf(false)
    var progress by mutableFloatStateOf(0f)
    var message by mutableStateOf("")
    var doneUri by mutableStateOf<Uri?>(null)
    var doneCount by mutableIntStateOf(0)
}

fun saveToDownloads(ctx: Context, f: File): Uri? =
    if (Build.VERSION.SDK_INT >= 29) saveViaMediaStore(ctx, f) else saveLegacy(ctx, f)

@Suppress("DEPRECATION")
private fun saveLegacy(ctx: Context, f: File): Uri? {
    val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "VidLite")
    val dest = File(dir, f.name)
    try {
        dir.mkdirs()
        f.copyTo(dest, overwrite = true)
    } catch (e: java.io.IOException) {
        throw java.io.IOException("স্টোরেজ অনুমতি দিন (Settings > Apps > অনুমতি)")
    }
    f.delete()
    MediaScannerConnection.scanFile(ctx, arrayOf(dest.absolutePath), null, null)
    return Uri.fromFile(dest)
}

@RequiresApi(29)
private fun saveViaMediaStore(ctx: Context, f: File): Uri? {
    val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension) ?: "application/octet-stream"
    val values = ContentValues().apply {
        put(MediaStore.Downloads.DISPLAY_NAME, f.name)
        put(MediaStore.Downloads.MIME_TYPE, mime)
        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/VidLite")
    }
    val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
    ctx.contentResolver.openOutputStream(uri)?.use { out -> f.inputStream().use { it.copyTo(out) } }
    f.delete()
    return uri
}

fun runDownload(
    ctx: Context, url: String, fmt: String, audio: Boolean, mp3: Boolean,
    useCookies: Boolean, xargs: String?, onProgress: (Float) -> Unit
): Uri? {
    val tmp = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "tmp")
    tmp.deleteRecursively()
    tmp.mkdirs()
    val req = YoutubeDLRequest(url)
    req.addOption("--no-playlist")
    req.addOption("-o", tmp.absolutePath + "/%(title).80B.%(ext)s")
    req.addOption("-f", fmt)
    val cf = File(ctx.filesDir, "cookies.txt")
    if (useCookies && cf.exists()) req.addOption("--cookies", cf.absolutePath)
    if (xargs != null) req.addOption("--extractor-args", xargs)
    if (audio) {
        if (mp3) {
            req.addOption("-x")
            req.addOption("--audio-format", "mp3")
            req.addOption("--audio-quality", "0")
        }
    } else {
        req.addOption("--merge-output-format", "mp4")
    }
    YoutubeDL.getInstance().execute(req, PID) { p, _, _ -> onProgress(p) }
    val f = tmp.listFiles()
        ?.filter { it.isFile && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") }
        ?.maxByOrNull { it.lastModified() }
        ?: return null
    return saveToDownloads(ctx, f)
}

class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null

    private fun nm(): NotificationManager = getSystemService(NotificationManager::class.java)

    private fun build(text: String, pct: Int, indeterminate: Boolean, ongoing: Boolean): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        @Suppress("DEPRECATION")
        val b = (if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else Notification.Builder(this))
            .setSmallIcon(
                if (ongoing) android.R.drawable.stat_sys_download
                else android.R.drawable.stat_sys_download_done
            )
            .setContentTitle(APP_NAME)
            .setContentText(text)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
        if (ongoing) {
            b.setProgress(100, pct, indeterminate)
            val stop = PendingIntent.getService(
                this, 1, Intent(this, DownloadService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE
            )
            b.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                    "থামান", stop
                ).build()
            )
        }
        return b.build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            try {
                YoutubeDL.getInstance().destroyProcessById(PID)
            } catch (_: Exception) {
            }
            if (!DlState.running) stopSelf()
            return START_NOT_STICKY
        }
        if (Build.VERSION.SDK_INT >= 26) {
            nm().createNotificationChannel(
                NotificationChannel(CHANNEL, "ডাউনলোড", NotificationManager.IMPORTANCE_LOW)
            )
        }
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                NID, build("প্রস্তুত হচ্ছে...", 0, true, true),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NID, build("প্রস্তুত হচ্ছে...", 0, true, true))
        }
        val url = intent?.getStringExtra("url")
        if (url == null || DlState.running) {
            if (!DlState.running) stopSelf()
            return START_NOT_STICKY
        }
        val fmt = intent.getStringExtra("fmt") ?: "best"
        val audio = intent.getBooleanExtra("audio", false)
        val mp3 = intent.getBooleanExtra("mp3", false)
        val cookies = intent.getBooleanExtra("cookies", false)
        val xargs = intent.getStringExtra("xargs")

        DlState.running = true
        DlState.doneUri = null
        DlState.progress = 0f
        DlState.message = "ডাউনলোড হচ্ছে..."

        scope.launch {
            var result: String
            try {
                YoutubeDL.getInstance().init(applicationContext)
                FFmpeg.getInstance().init(applicationContext)
                var last = -1
                val uri = runDownload(applicationContext, url, fmt, audio, mp3, cookies, xargs) { p ->
                    DlState.progress = p / 100f
                    val pct = p.toInt()
                    if (pct in 0..100 && pct != last) {
                        last = pct
                        nm().notify(NID, build("ডাউনলোড হচ্ছে... $pct%", pct, false, true))
                    }
                }
                DlState.doneUri = uri
                DlState.doneCount++
                result = if (uri != null) "✔ সম্পন্ন — \"ভিডিও\" ট্যাবে দেখুন" else "ফাইল পাওয়া যায়নি"
            } catch (e: Exception) {
                result = "বন্ধ/ব্যর্থ: " + (e.message ?: "").take(120)
            }
            DlState.message = result
            DlState.running = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            nm().notify(NID + 1, build(result, 100, false, false))
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
