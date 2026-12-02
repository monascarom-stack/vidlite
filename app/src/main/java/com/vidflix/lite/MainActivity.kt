package com.vidflix.lite

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import com.yausername.youtubedl_android.mapper.VideoFormat
import com.yausername.youtubedl_android.mapper.VideoInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private val GREEN = Color(0xFF2E7D32)
private const val PID = "vidlite-download"

data class Opt(
    val label: String, val note: String, val size: String,
    val audio: Boolean, val fmt: String, val mp3: Boolean = false
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val scheme = if (isSystemInDarkTheme()) darkColorScheme(primary = GREEN, onPrimary = Color.White)
            else lightColorScheme(primary = GREEN, onPrimary = Color.White)
            MaterialTheme(colorScheme = scheme) {
                Surface(Modifier.fillMaxSize()) { Screen() }
            }
        }
    }
}

private fun mb(bytes: Long) = if (bytes > 0) "~%.1f MB".format(bytes / 1048576.0) else ""

@Suppress("USELESS_ELVIS")
fun buildOptions(info: VideoInfo): List<Opt> {
    val fs: List<VideoFormat> = info.formats ?: return emptyList()
    fun size(f: VideoFormat): Long {
        val a = f.fileSize ?: 0L
        return if (a > 0) a else (f.fileSizeApproximate ?: 0L)
    }
    val video = fs.filter { (it.vcodec ?: "none") != "none" && (it.height ?: 0) > 0 }
    val audioOnly = fs.filter { (it.vcodec ?: "none") == "none" && (it.acodec ?: "none") != "none" }
    val bestAudio = audioOnly.maxOfOrNull { size(it) } ?: 0L

    val out = mutableListOf<Opt>()
    for (h in video.map { it.height ?: 0 }.distinct().sortedDescending()) {
        val v = video.filter { (it.height ?: 0) == h }.maxOf { size(it) }
        val tag = when {
            h >= 2160 -> "4K"; h >= 1440 -> "2K"; h >= 1080 -> "FHD"; h >= 720 -> "HD"; else -> "SD"
        }
        val total = if (v > 0) mb(v + bestAudio) else ""
        out += Opt(
            "${h}p", tag, total, false,
            "bestvideo[height<=$h][ext=mp4]+bestaudio[ext=m4a]/bestvideo[height<=$h]+bestaudio/best[height<=$h]"
        )
    }
    out += Opt("MP3", "সেরা কোয়ালিটি", mb(bestAudio), true, "bestaudio/best", mp3 = true)
    out += Opt("M4A", "AAC অডিও", mb(bestAudio), true, "bestaudio[ext=m4a]/bestaudio/best")
    return out
}

private fun saveToDownloads(ctx: Context, f: File): Uri? {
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

private suspend fun download(ctx: Context, url: String, o: Opt, onProgress: (Float) -> Unit): Uri? =
    withContext(Dispatchers.IO) {
        val tmp = File(ctx.getExternalFilesDir(null), "tmp")
        tmp.deleteRecursively()
        tmp.mkdirs()
        val req = YoutubeDLRequest(url)
        req.addOption("--no-playlist")
        req.addOption("-o", tmp.absolutePath + "/%(title).80B.%(ext)s")
        req.addOption("-f", o.fmt)
        if (o.audio) {
            if (o.mp3) {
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
            ?: return@withContext null
        saveToDownloads(ctx, f)
    }

@Composable
fun Screen() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val clip = LocalClipboardManager.current
    val prefs = remember { ctx.getSharedPreferences("vl", Context.MODE_PRIVATE) }

    var ready by remember { mutableStateOf(false) }
    var url by remember { mutableStateOf("") }
    var title by remember { mutableStateOf("") }
    var opts by remember { mutableStateOf(listOf<Opt>()) }
    var tab by remember { mutableIntStateOf(0) }
    var sel by remember { mutableStateOf<Opt?>(null) }
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableFloatStateOf(0f) }
    var msg by remember { mutableStateOf("ইঞ্জিন চালু হচ্ছে... (প্রথমবার একটু সময় লাগে)") }
    var done by remember { mutableStateOf<Uri?>(null) }
    var later by remember { mutableStateOf((prefs.getStringSet("later", emptySet()) ?: emptySet()).toList()) }

    var upd by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        try {
            withContext(Dispatchers.IO) {
                YoutubeDL.getInstance().init(ctx.applicationContext)
                FFmpeg.getInstance().init(ctx.applicationContext)
                upd = listOf(YoutubeDL.UpdateChannel.STABLE, YoutubeDL.UpdateChannel.NIGHTLY).joinToString(" ") { ch -> try { YoutubeDL.getInstance().updateYoutubeDL(ctx.applicationContext, ch).toString() } catch (e: Exception) { "ERR(" + e.message + " / " + e.cause + ")" } }
            }
            ready = true
            msg = "ইঞ্জিন প্রস্তুত | আপডেট: $upd"
        } catch (e: Exception) {
            msg = "ইঞ্জিন চালু হয়নি: ${e.message}"
        }
    }

    fun saveLater(list: List<String>) {
        later = list
        prefs.edit().putStringSet("later", list.toSet()).apply()
    }

    fun analyze() {
        if (url.isBlank()) return
        scope.launch {
            busy = true; opts = emptyList(); sel = null; done = null; title = ""
            msg = "বিশ্লেষণ হচ্ছে..."
            try {
                val info = withContext(Dispatchers.IO) { YoutubeDL.getInstance().getInfo(url.trim()) }
                title = info.title ?: ""
                opts = buildOptions(info)
                sel = opts.firstOrNull()
                msg = if (opts.isEmpty()) "কোনো ফরম্যাট পাওয়া যায়নি" else "ফরম্যাট বেছে নিন"
            } catch (e: Exception) {
                msg = "ব্যর্থ: ${e.message?.take(150)}"
            }
            busy = false
        }
    }

    fun startDownload() {
        val o = sel ?: return
        scope.launch {
            busy = true; progress = 0f; done = null
            msg = "ডাউনলোড হচ্ছে..."
            try {
                val uri = download(ctx, url.trim(), o) { p -> progress = p / 100f }
                done = uri
                msg = if (uri != null) "✔ সম্পন্ন — Download/VidLite ফোল্ডারে সেভ হয়েছে" else "ফাইল পাওয়া যায়নি"
            } catch (e: Exception) {
                msg = "বন্ধ/ব্যর্থ: ${e.message?.take(150)}"
            }
            busy = false
        }
    }

    fun openFile(uri: Uri) {
        val mime = ctx.contentResolver.getType(uri) ?: "*/*"
        val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        ctx.startActivity(Intent.createChooser(i, "চালান"))
    }

    Column(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxWidth().background(GREEN).padding(16.dp)) {
            Text("⬇ বিনে পয়সার ডাউনলোডার", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(14.dp)) {
            OutlinedTextField(
                value = url, onValueChange = { url = it },
                label = { Text("🔗 লিংক") }, modifier = Modifier.fillMaxWidth(), minLines = 2
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { clip.getText()?.text?.let { url = it.trim() } }) { Text("পেস্ট") }
                OutlinedButton(onClick = { url = ""; opts = emptyList(); sel = null }) { Text("মুছুন") }
                OutlinedButton(onClick = {
                    if (url.isNotBlank() && url.trim() !in later) saveLater(later + url.trim())
                }) { Text("⏱ পরে") }
            }
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = { analyze() }, enabled = ready && !busy && url.isNotBlank(),
                modifier = Modifier.fillMaxWidth()
            ) { Text("বিশ্লেষণ করুন") }

            Spacer(Modifier.height(10.dp))
            Text(msg, color = GREEN, fontWeight = FontWeight.Bold)
            if (title.isNotEmpty()) Text(title, maxLines = 2, fontSize = 14.sp)
            if (busy && opts.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            }

            if (opts.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                TabRow(selectedTabIndex = tab) {
                    listOf("সব", "ভিডিও", "অডিও").forEachIndexed { i, t ->
                        Tab(selected = tab == i, onClick = { tab = i }, text = { Text(t) })
                    }
                }
                val shown = opts.filter { tab == 0 || (tab == 1 && !it.audio) || (tab == 2 && it.audio) }
                shown.forEach { o ->
                    Row(
                        Modifier.fillMaxWidth().clickable { sel = o }.padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = sel == o, onClick = { sel = o })
                        Column(Modifier.weight(1f)) {
                            Text(o.label, fontWeight = FontWeight.Bold)
                            Text(o.note, fontSize = 12.sp)
                        }
                        Text(o.size, fontSize = 13.sp)
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { startDownload() }, enabled = !busy && sel != null,
                        modifier = Modifier.weight(1f)
                    ) { Text("⬇ ডাউনলোড") }
                    Button(
                        onClick = { try { YoutubeDL.getInstance().destroyProcessById(PID) } catch (_: Exception) {} },
                        enabled = busy,
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD32F2F))
                    ) { Text("■ থামান") }
                }
                done?.let { u ->
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = { openFile(u) }, modifier = Modifier.fillMaxWidth()) { Text("▶ চালান") }
                }
            }

            if (later.isNotEmpty()) {
                Spacer(Modifier.height(18.dp))
                Text("⏱ পরে ডাউনলোডের তালিকা", fontWeight = FontWeight.Bold)
                later.forEach { l ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            l, maxLines = 1, fontSize = 13.sp,
                            modifier = Modifier.weight(1f).clickable { url = l }.padding(vertical = 8.dp)
                        )
                        TextButton(onClick = { saveLater(later - l) }) { Text("✕") }
                    }
                }
            }
        }
    }
}
