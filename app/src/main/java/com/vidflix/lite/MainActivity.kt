package com.vidflix.lite

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Size
import android.webkit.MimeTypeMap
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.annotation.RequiresApi
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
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
private const val FB_UA =
    "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

data class Opt(
    val label: String, val note: String, val size: String,
    val audio: Boolean, val fmt: String, val mp3: Boolean = false
)

data class Item(val uri: Uri, val name: String, val size: Long, val mime: String)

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

private fun loadVideos(ctx: Context): List<Item> =
    if (Build.VERSION.SDK_INT >= 29) loadVideosQ(ctx) else loadVideosLegacy()

@Suppress("DEPRECATION")
private fun loadVideosLegacy(): List<Item> {
    val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "VidLite")
    val mm = MimeTypeMap.getSingleton()
    return (dir.listFiles() ?: emptyArray())
        .filter { it.isFile && !it.name.endsWith(".part") }
        .sortedByDescending { it.lastModified() }
        .map { Item(Uri.fromFile(it), it.name, it.length(), mm.getMimeTypeFromExtension(it.extension) ?: "") }
}

@RequiresApi(29)
private fun loadVideosQ(ctx: Context): List<Item> {
    val out = mutableListOf<Item>()
    val proj = arrayOf(
        MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME,
        MediaStore.Downloads.SIZE, MediaStore.Downloads.MIME_TYPE
    )
    try {
        ctx.contentResolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI, proj,
            "${MediaStore.Downloads.RELATIVE_PATH} LIKE ?", arrayOf("Download/VidLite%"),
            "${MediaStore.Downloads.DATE_ADDED} DESC"
        )?.use { c ->
            while (c.moveToNext()) {
                out += Item(
                    ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0)),
                    c.getString(1) ?: "", c.getLong(2), c.getString(3) ?: ""
                )
            }
        }
    } catch (_: Exception) {
    }
    return out
}

private fun play(ctx: Context, uri: Uri) {
    ctx.startActivity(Intent(ctx, PlayerActivity::class.java).putExtra("uri", uri.toString()))
}

/** Reads Facebook cookies from the in-app WebView and writes a Netscape cookies.txt (app-private). */
private fun saveFbCookies(ctx: Context): Boolean {
    val cm = CookieManager.getInstance()
    val raw = listOf("https://www.facebook.com", "https://m.facebook.com", "https://facebook.com")
        .mapNotNull { cm.getCookie(it) }.joinToString("; ")
    if (!raw.contains("c_user=")) return false
    val exp = System.currentTimeMillis() / 1000 + 31536000L
    val sb = StringBuilder("# Netscape HTTP Cookie File\n")
    val seen = HashSet<String>()
    raw.split(";").map { it.trim() }.filter { it.contains("=") }.forEach {
        val name = it.substringBefore("=")
        val value = it.substringAfter("=")
        if (seen.add(name)) sb.append(".facebook.com\tTRUE\t/\tTRUE\t").append(exp)
            .append("\t").append(name).append("\t").append(value).append("\n")
    }
    File(ctx.filesDir, "cookies.txt").writeText(sb.toString())
    return true
}

@Suppress("DEPRECATION")
private fun thumbOf(ctx: Context, uri: Uri): Bitmap? =
    if (Build.VERSION.SDK_INT >= 29) thumbQ(ctx, uri)
    else uri.path?.let { ThumbnailUtils.createVideoThumbnail(it, MediaStore.Video.Thumbnails.MINI_KIND) }

@RequiresApi(29)
private fun thumbQ(ctx: Context, uri: Uri): Bitmap = ctx.contentResolver.loadThumbnail(uri, Size(240, 135), null)

@Composable
fun Thumb(item: Item) {
    val ctx = LocalContext.current
    val bmp by produceState<Bitmap?>(null, item.uri) {
        value = withContext(Dispatchers.IO) {
            try {
                thumbOf(ctx, item.uri)
            } catch (e: Exception) {
                null
            }
        }
    }
    Box(
        Modifier.size(96.dp, 60.dp).clip(RoundedCornerShape(8.dp)).background(Color(0x33888888)),
        contentAlignment = Alignment.Center
    ) {
        val b = bmp
        if (b != null) Image(b.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Text(if (item.mime.startsWith("audio")) "♪" else "▶", fontSize = 22.sp)
    }
}

@Composable
fun Screen() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val clip = LocalClipboardManager.current
    val prefs = remember { ctx.getSharedPreferences("vl", Context.MODE_PRIVATE) }
    val cookieFile = remember { File(ctx.filesDir, "cookies.txt") }

    var page by remember { mutableIntStateOf(0) }
    var refresh by remember { mutableIntStateOf(0) }
    var cookieVer by remember { mutableIntStateOf(0) }
    var fbLogin by remember { mutableStateOf(false) }
    var cookieMsg by remember { mutableStateOf("") }
    var useCookies by remember { mutableStateOf(prefs.getBoolean("usecookies", true)) }
    var ready by remember { mutableStateOf(false) }
    var upd by remember { mutableStateOf("") }
    var xargs by remember { mutableStateOf<String?>(null) }
    var url by remember { mutableStateOf("") }
    var title by remember { mutableStateOf("") }
    var opts by remember { mutableStateOf(listOf<Opt>()) }
    var tab by remember { mutableIntStateOf(0) }
    var sel by remember { mutableStateOf<Opt?>(null) }
    var busy by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf("ইঞ্জিন চালু হচ্ছে... (প্রথমবার একটু সময় লাগে)") }
    var later by remember { mutableStateOf((prefs.getStringSet("later", emptySet()) ?: emptySet()).toList()) }

    val notifPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    val storagePerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    val pickCookie = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                ctx.contentResolver.openInputStream(uri)?.use { i ->
                    cookieFile.outputStream().use { o -> i.copyTo(o) }
                }
                cookieMsg = "✔ cookies.txt সেভ হয়েছে"
            } catch (e: Exception) {
                cookieMsg = "ফাইল পড়া যায়নি"
            }
            cookieVer++
        }
    }

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33) notifPerm.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        if (Build.VERSION.SDK_INT < 29) storagePerm.launch(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
        try {
            withContext(Dispatchers.IO) {
                YoutubeDL.getInstance().init(ctx.applicationContext)
                FFmpeg.getInstance().init(ctx.applicationContext)
                upd = listOf(YoutubeDL.UpdateChannel.STABLE, YoutubeDL.UpdateChannel.NIGHTLY)
                    .joinToString(" ") { ch ->
                        try {
                            YoutubeDL.getInstance().updateYoutubeDL(ctx.applicationContext, ch).toString()
                        } catch (e: Exception) {
                            "ERR(" + e.message + " / " + e.cause?.message + ")"
                        }
                    }
            }
            ready = true
            msg = "লিংক দিয়ে বিশ্লেষণ চাপুন"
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
            busy = true; opts = emptyList(); sel = null; title = ""
            if (!DlState.running) { DlState.doneUri = null; DlState.message = "" }
            msg = "বিশ্লেষণ হচ্ছে..."
            try {
                val isYt = url.contains("youtu")
                val attempts: List<String?> =
                    if (isYt) listOf(
                        null, "youtube:player_client=android_vr", "youtube:player_client=tv",
                        "youtube:player_client=web_safari", "youtube:player_client=mweb"
                    ) else listOf(null)
                var info: VideoInfo? = null
                var lastErr: Exception? = null
                xargs = null
                for (a in attempts) {
                    val req = YoutubeDLRequest(url.trim())
                    req.addOption("--no-playlist")
                    req.addOption("--extractor-retries", "1")
                    if (a != null) req.addOption("--extractor-args", a)
                    if (useCookies && cookieFile.exists()) req.addOption("--cookies", cookieFile.absolutePath)
                    try {
                        info = withContext(Dispatchers.IO) { YoutubeDL.getInstance().getInfo(req) }
                        xargs = a
                        break
                    } catch (e: Exception) {
                        lastErr = e
                        msg = "আবার চেষ্টা করা হচ্ছে..."
                    }
                }
                val got = info ?: throw (lastErr ?: Exception("অজানা ত্রুটি"))
                title = got.title ?: ""
                opts = buildOptions(got)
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
        val i = Intent(ctx, DownloadService::class.java)
            .putExtra("url", url.trim())
            .putExtra("fmt", o.fmt)
            .putExtra("audio", o.audio)
            .putExtra("mp3", o.mp3)
            .putExtra("cookies", useCookies && cookieFile.exists())
            .putExtra("xargs", xargs)
        try {
            DlState.running = true
            DlState.doneUri = null
            DlState.progress = 0f
            DlState.message = "শুরু হচ্ছে..."
            ContextCompat.startForegroundService(ctx, i)
        } catch (e: Exception) {
            DlState.running = false
            DlState.message = "শুরু করা যায়নি: ${e.message?.take(100)}"
        }
    }

    Column(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxWidth().background(GREEN).padding(16.dp)) {
            Text("⬇ $APP_NAME", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        }
        TabRow(selectedTabIndex = page) {
            Tab(selected = page == 0, onClick = { page = 0 }, text = { Text("⬇ ডাউনলোড", fontSize = 13.sp) })
            Tab(selected = page == 1, onClick = { page = 1; refresh++ }, text = { Text("📁 ভিডিও", fontSize = 13.sp) })
            Tab(selected = page == 2, onClick = { page = 2 }, text = { Text("🍪 কুকি", fontSize = 13.sp) })
        }

        if (page == 1) {
            val files = remember(refresh, page, DlState.doneCount) { loadVideos(ctx) }
            Column(Modifier.verticalScroll(rememberScrollState()).padding(14.dp)) {
                if (files.isEmpty()) {
                    Text("এখনো কোনো ডাউনলোড নেই", modifier = Modifier.padding(top = 20.dp))
                    Text(
                        "(পুরোনো ভার্সনে নামানো ফাইল এখানে না-ও দেখা যেতে পারে, ফাইল ম্যানেজারে Download/VidLite ফোল্ডারে পাবেন)",
                        fontSize = 12.sp
                    )
                }
                files.forEach { f ->
                    Row(
                        Modifier.fillMaxWidth().clickable { play(ctx, f.uri) }.padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Thumb(f)
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(f.name, maxLines = 2, fontSize = 14.sp)
                            Text(mb(f.size), fontSize = 12.sp, color = GREEN)
                        }
                        TextButton(onClick = {
                            try {
                                if (f.uri.scheme == "file") File(f.uri.path ?: "").delete() else ctx.contentResolver.delete(f.uri, null, null)
                            } catch (e: Exception) {
                                msg = "মোছা যায়নি"
                            }
                            refresh++
                        }) { Text("✕") }
                    }
                }
            }
        } else if (page == 2 && fbLogin) {
            Column(Modifier.fillMaxSize()) {
                AndroidView(
                    factory = { c ->
                        WebView(c).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.userAgentString = FB_UA
                            webViewClient = WebViewClient()
                            CookieManager.getInstance().setAcceptCookie(true)
                            loadUrl("https://m.facebook.com/login")
                        }
                    },
                    onRelease = { it.destroy() },
                    modifier = Modifier.weight(1f).fillMaxWidth()
                )
                Row(
                    Modifier.fillMaxWidth().padding(8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            val ok = saveFbCookies(ctx)
                            cookieMsg = if (ok) "✔ Facebook কুকি সেভ হয়েছে" else "লগইন সম্পন্ন হয়নি — আগে লগইন করুন"
                            if (ok) fbLogin = false
                            cookieVer++
                        },
                        modifier = Modifier.weight(1f)
                    ) { Text("✔ লগইন হয়েছে, সেভ করুন", fontSize = 13.sp) }
                    OutlinedButton(onClick = { fbLogin = false }) { Text("← ফিরুন") }
                }
            }
        } else if (page == 2) {
            val has = remember(cookieVer) { cookieFile.exists() }
            Column(Modifier.verticalScroll(rememberScrollState()).padding(14.dp)) {
                Text("Facebook প্রাইভেট ভিডিও", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                Spacer(Modifier.height(4.dp))
                Text(
                    "আপনার নিজের অ্যাকাউন্টে যে ভিডিও দেখতে পান (প্রাইভেট বা ফ্রেন্ডস-অনলি), সেগুলো নামাতে একবার লগইন করে কুকি সেভ করুন। " +
                        "কুকি আপনার লগইনের মতো, শুধু এই ফোনের অ্যাপের ভেতরে থাকে। কাউকে পাঠাবেন না।",
                    fontSize = 13.sp
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    if (has) "অবস্থা: কুকি সংরক্ষিত আছে ✔" else "অবস্থা: কুকি নেই",
                    color = GREEN, fontWeight = FontWeight.Bold
                )
                if (cookieMsg.isNotEmpty()) Text(cookieMsg, fontSize = 13.sp)
                Spacer(Modifier.height(10.dp))
                Button(onClick = { fbLogin = true }, modifier = Modifier.fillMaxWidth()) {
                    Text("Facebook-এ লগইন করুন")
                }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = { pickCookie.launch(arrayOf("*/*")) },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("cookies.txt ফাইল বেছে নিন") }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = {
                        cookieFile.delete()
                        cookieMsg = "কুকি মুছে ফেলা হয়েছে"
                        cookieVer++
                    },
                    enabled = has, modifier = Modifier.fillMaxWidth()
                ) { Text("কুকি মুছুন") }
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("ডাউনলোডে কুকি ব্যবহার করুন", modifier = Modifier.weight(1f))
                    Switch(checked = useCookies, onCheckedChange = {
                        useCookies = it
                        prefs.edit().putBoolean("usecookies", it).apply()
                    })
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    "লগইনে সমস্যা হলে (Facebook কখনো অ্যাপের ভেতরের লগইন আটকায়) ব্রাউজারের এক্সটেনশন থেকে cookies.txt বানিয়ে ওপরের বাটনে বেছে নিন।",
                    fontSize = 12.sp
                )
            }
        } else {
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
                if (upd.isNotEmpty() && !upd.contains("DONE") && !upd.contains("ALREADY")) {
                    Text("ইঞ্জিন আপডেট: " + upd.take(220), fontSize = 12.sp)
                }
                if (title.isNotEmpty()) Text(title, maxLines = 2, fontSize = 14.sp)

                if (DlState.message.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text(DlState.message, fontWeight = FontWeight.Bold)
                    if (DlState.running) {
                        Spacer(Modifier.height(4.dp))
                        LinearProgressIndicator(progress = { DlState.progress }, modifier = Modifier.fillMaxWidth())
                        Text("অ্যাপ বন্ধ করলেও ডাউনলোড চলবে", fontSize = 12.sp)
                    }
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
                            onClick = { startDownload() }, enabled = !busy && !DlState.running && sel != null,
                            modifier = Modifier.weight(1f)
                        ) { Text("⬇ ডাউনলোড") }
                        Button(
                            onClick = { try { YoutubeDL.getInstance().destroyProcessById(PID) } catch (_: Exception) {} },
                            enabled = DlState.running,
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD32F2F))
                        ) { Text("■ থামান") }
                    }
                }
                DlState.doneUri?.let { u ->
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { play(ctx, u) }, modifier = Modifier.weight(1f)) { Text("▶ চালান") }
                        OutlinedButton(onClick = { page = 1; refresh++ }, modifier = Modifier.weight(1f)) { Text("📁 তালিকা") }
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
}
