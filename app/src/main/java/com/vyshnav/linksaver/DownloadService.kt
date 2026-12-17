package com.vyshnav.linksaver

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.widget.Toast
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class DownloadService : Service() {

    companion object {
        const val EXTRA_URL = "url"
        const val EXTRA_UPDATE = "update"
        private const val CH_PROGRESS = "progress"
        private const val CH_DONE = "done"
        private const val FG_ID = 1
        private const val IG_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val REDDIT_UA = "android:com.vyshnav.linksaver:v1.0 (personal downloader)"
        private const val UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"

        @Volatile private var initialised = false
        private val notifIds = AtomicInteger(100)

        /** Live status lines for the main screen. */
        val log = mutableListOf<String>()
        var onLog: ((String) -> Unit)? = null

        fun start(ctx: Context, url: String) {
            val i = Intent(ctx, DownloadService::class.java).putExtra(EXTRA_URL, url)
            ctx.startForegroundService(i)
        }

        fun updateEngine(ctx: Context) {
            val i = Intent(ctx, DownloadService::class.java).putExtra(EXTRA_UPDATE, true)
            ctx.startForegroundService(i)
        }
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val pending = AtomicInteger(0)
    private val main = Handler(Looper.getMainLooper())
    private lateinit var nm: NotificationManager

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_PROGRESS, "Downloading", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_DONE, "Finished downloads", NotificationManager.IMPORTANCE_DEFAULT))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(FG_ID, progressNotif("Starting…", -1), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        val url = intent?.getStringExtra(EXTRA_URL)
        val update = intent?.getBooleanExtra(EXTRA_UPDATE, false) == true
        if (url == null && !update) { stopIfIdle(); return START_NOT_STICKY }
        pending.incrementAndGet()
        worker.execute {
            try {
                ensureEngine()
                if (update) runUpdate() else download(url!!)
            } catch (t: Throwable) {
                val msg = friendlyError(t)
                val raw = t.message?.lines()?.lastOrNull { it.contains("ERROR") }?.trim()
                if (raw != null && !msg.contains(raw.removePrefix("ERROR:").trim().take(40))) say("Details: ${raw.take(250)}")
                say("Failed: $msg")
                doneNotif("Download failed", msg, null)
            } finally {
                if (pending.decrementAndGet() == 0) main.post { stopIfIdle() }
            }
        }
        return START_NOT_STICKY
    }

    private fun stopIfIdle() {
        if (pending.get() == 0) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    // ---------- engine ----------

    private fun ensureEngine() {
        if (initialised) return
        progress("Preparing downloader (first time takes ~20s)…", -1)
        YoutubeDL.getInstance().init(applicationContext)
        FFmpeg.getInstance().init(applicationContext)
        initialised = true
        // Instagram/X change often; refresh yt-dlp at most once a day.
        val prefs = getSharedPreferences("app", MODE_PRIVATE)
        val last = prefs.getLong("lastUpdate", 0)
        if (System.currentTimeMillis() - last > 24L * 3600 * 1000) {
            try {
                progress("Updating downloader…", -1)
                YoutubeDL.getInstance().updateYoutubeDL(applicationContext)
                prefs.edit().putLong("lastUpdate", System.currentTimeMillis()).apply()
            } catch (_: Throwable) { /* offline or rate limited: keep going */ }
        }
    }

    private fun runUpdate() {
        progress("Updating downloader…", -1)
        val status = YoutubeDL.getInstance().updateYoutubeDL(applicationContext)
        getSharedPreferences("app", MODE_PRIVATE).edit().putLong("lastUpdate", System.currentTimeMillis()).apply()
        val ver = YoutubeDL.getInstance().version(applicationContext)
        say("Engine: ${status ?: "done"} (yt-dlp $ver)")
        toast("Downloader is up to date ($ver)")
    }

    // ---------- download ----------

    private fun download(rawUrl: String) {
        var url = Links.normalize(rawUrl)
        if (url.contains("instagram.com/share/", ignoreCase = true)) url = try { resolveRedirect(url) } catch (_: Exception) { url }
        if (Links.isRedditShare(url)) url = try { resolveRedirect(url, RedditLoginActivity.userAgent(this)) } catch (_: Exception) { url }
        say("Link: $url")
        val dir = File(cacheDir, "dl/${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val tweetId = Links.tweetId(url)
            val igCode = Links.igShortcode(url)
            val redditId = Links.redditId(url)
            var needYtdlp = true
            var ytUrl = if (igCode != null) "https://www.instagram.com/p/$igCode/" else url
            var igVideoFallback = emptyList<String>()
            // yt-dlp only fetches videos, so photos are grabbed directly in full size.
            if (tweetId != null) {
                needYtdlp = grabTweetPhotos(tweetId, dir)
            } else if (redditId != null) {
                try {
                    val r = grabReddit(redditId, dir)
                    needYtdlp = r.needYtdlp
                    ytUrl = r.ytUrl
                    igVideoFallback = listOfNotNull(r.fallbackVideo?.takeIf { it.isNotBlank() })
                } catch (e: NoMediaException) {
                    throw e
                }
            } else if (igCode != null) {
                progress("Reading post…", -1)
                val postUrl = "https://www.instagram.com/p/$igCode/"
                var items = emptyList<IgItem>()
                // Best source: Instagram's own app API, as the logged-in user (every slide, largest size).
                if (InstagramLoginActivity.isLoggedIn(this)) {
                    items = try { igApiItems(igCode) } catch (e: Exception) { say("Instagram (logged in) failed: ${e.message}"); emptyList() }
                }
                if (items.isEmpty()) {
                    items = try { ytdlpItems(postUrl) } catch (e: Exception) { say("Post info (yt-dlp) failed: ${friendlyError(e)}"); emptyList() }
                }
                if (items.none { !it.isVideo }) {
                    val direct = try { igItems(igCode) } catch (e: Exception) { emptyList() }
                    if (direct.any { !it.isVideo } || items.isEmpty()) items = direct
                }
                say("Found ${items.count { !it.isVideo }} photo(s), ${items.count { it.isVideo }} video(s)")
                if (items.isNotEmpty()) {
                    val photos = items.filter { !it.isVideo }
                    photos.forEachIndexed { i, p ->
                        progress("Downloading photo ${i + 1}/${photos.size}…", -1)
                        val ext = p.url.substringBefore('?').substringAfterLast('.', "jpg").takeIf { it.length in 3..4 } ?: "jpg"
                        httpToFile(p.url, File(dir, "ig_${igCode}_${i + 1}.$ext"), IG_UA)
                    }
                    val videos = items.filter { it.isVideo }
                    needYtdlp = videos.isNotEmpty()
                    igVideoFallback = videos.map { it.url }.filter { it.isNotBlank() }
                }
            }
            if (needYtdlp) {
                try {
                    runYtdlp(ytUrl, dir)
                } catch (e: Exception) {
                    // Fallback: the post's own video links (good quality, sometimes not the very highest).
                    igVideoFallback.forEachIndexed { i, v ->
                        try {
                            progress("Downloading video ${i + 1}/${igVideoFallback.size}…", -1)
                            httpToFile(v, File(dir, "${igCode ?: redditId ?: "video"}_v${i + 1}.mp4"), if (igCode != null) IG_UA else REDDIT_UA)
                        } catch (_: Exception) {}
                    }
                    if (mediaFiles(dir).isEmpty()) throw e
                }
            }
            val files = mediaFiles(dir)
            if (files.isEmpty()) throw IllegalStateException("Nothing to download in that post")
            var lastUri: Uri? = null
            var lastMime: String? = null
            files.forEach { f ->
                val (uri, mime) = saveToGallery(f)
                lastUri = uri; lastMime = mime
                say("Saved ${f.name} (${f.length() / 1024} KB)")
            }
            val title = if (files.size == 1) "Saved to gallery" else "Saved ${files.size} files to gallery"
            doneNotif(title, "Tap to open", lastUri?.let { u -> Intent(Intent.ACTION_VIEW).setDataAndType(u, lastMime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) })
            toast(title)
        } finally {
            dir.deleteRecursively()
        }
    }

    /** Returns true if the tweet also has video(s) that yt-dlp should fetch. */
    private fun grabTweetPhotos(id: String, dir: File): Boolean {
        return try {
            progress("Reading post…", -1)
            val json = JSONObject(httpText("https://api.fxtwitter.com/status/$id"))
            val media = json.optJSONObject("tweet")?.optJSONObject("media") ?: return true
            val photos = media.optJSONArray("photos")
            if (photos != null) {
                for (i in 0 until photos.length()) {
                    val p = photos.getJSONObject(i).optString("url")
                    if (p.isBlank()) continue
                    val base = p.substringBefore('?')
                    val ext = base.substringAfterLast('.', "jpg")
                    progress("Downloading photo ${i + 1}/${photos.length()}…", -1)
                    httpToFile("$base?name=orig", File(dir, "x_${id}_${i + 1}.$ext"))
                }
            }
            val videos = media.optJSONArray("videos")
            videos != null && videos.length() > 0
        } catch (_: Exception) {
            true // fall back to yt-dlp
        }
    }

    private fun runYtdlp(url: String, dir: File) {
        val req = YoutubeDLRequest(url).apply {
            igCookies(url)?.let { addOption("--cookies", it) }
            addOption("-f", "bv*+ba/b")                       // best video + best audio, else best single file
            addOption("-S", "res,fps,br")                     // prefer highest resolution, then bitrate
            addOption("--merge-output-format", "mp4")
            addOption("--no-mtime")
            addOption("--no-part")
            addOption("--ignore-no-formats-error")   // carousel photo slides have no video: skip them
            addOption("-i")
            addOption("--restrict-filenames")
            addOption("-o", dir.absolutePath + "/%(extractor_key)s_%(id)s_%(playlist_index|0)s.%(ext)s")
        }
        var lastPct = -10f
        YoutubeDL.getInstance().execute(req, processId = null, callback = { pct, _, _ ->
            if (pct - lastPct >= 2f || pct >= 100f) {
                lastPct = pct
                progress("Downloading… ${pct.toInt()}%", pct.toInt())
            }
        })
    }

    private fun mediaFiles(dir: File): List<File> =
        dir.listFiles()?.filter {
            it.isFile && it.length() > 0 &&
                it.extension.lowercase() in setOf("mp4", "mkv", "webm", "mov", "m4a", "mp3", "jpg", "jpeg", "png", "webp", "gif", "heic", "avif")
        }?.sortedBy { it.name } ?: emptyList()

    // ---------- reddit ----------

    class NoMediaException(msg: String) : Exception(msg)
    private data class RedditResult(val needYtdlp: Boolean, val ytUrl: String, val fallbackVideo: String?)

    private val imageExt = Regex("""\.(jpe?g|png|gif|webp)(?:\?|$)""", RegexOption.IGNORE_CASE)

    /** Downloads Reddit images/galleries itself (originals from i.redd.it); tells the caller if yt-dlp is needed for video. */
    private fun grabReddit(id: String, dir: File): RedditResult {
        progress("Reading post…", -1)
        val arr = try {
            JSONArray(redditGet("https://www.reddit.com/comments/$id.json?raw_json=1"))
        } catch (e: NoMediaException) {
            throw e
        } catch (e: Exception) {
            say("Reddit data blocked (${e.message}); trying the web page…")
            return grabRedditHtml(id, dir)
        }
        var post = arr.getJSONObject(0).getJSONObject("data").getJSONArray("children").getJSONObject(0).getJSONObject("data")
        post.optJSONArray("crosspost_parent_list")?.optJSONObject(0)?.let { post = it }
        val permalink = "https://www.reddit.com" + post.optString("permalink")

        // Gallery: every image at original size.
        val meta = post.optJSONObject("media_metadata")
        val items = post.optJSONObject("gallery_data")?.optJSONArray("items")
        if (meta != null && items != null && items.length() > 0) {
            var n = 0
            for (i in 0 until items.length()) {
                val mediaId = items.getJSONObject(i).optString("media_id")
                val m = meta.optJSONObject(mediaId) ?: continue
                val src = m.optJSONObject("s") ?: JSONObject()
                progress("Downloading ${i + 1}/${items.length()}…", -1)
                try {
                    if (m.optString("e") == "AnimatedImage") {
                        val mp4 = src.optString("mp4")
                        if (mp4.isNotBlank()) httpToFile(mp4, File(dir, "reddit_${id}_${i + 1}.mp4"), REDDIT_UA)
                        else httpToFile(src.optString("gif"), File(dir, "reddit_${id}_${i + 1}.gif"), REDDIT_UA)
                    } else {
                        val ext = m.optString("m", "image/jpg").substringAfter('/').let { if (it == "jpeg") "jpg" else it }
                        val dest = File(dir, "reddit_${id}_${i + 1}.$ext")
                        try {
                            httpToFile("https://i.redd.it/$mediaId.$ext", dest, REDDIT_UA)
                        } catch (_: Exception) {
                            httpToFile(src.optString("u"), dest, REDDIT_UA)
                        }
                    }
                    n++
                } catch (e: Exception) {
                    say("Skipped item ${i + 1}: ${e.message}")
                }
            }
            if (n == 0) throw IllegalStateException("Couldn't download the gallery images")
            return RedditResult(false, permalink, null)
        }

        // Reddit-hosted video (yt-dlp merges the separate audio track).
        if (post.optBoolean("is_video")) {
            val rv = post.optJSONObject("media")?.optJSONObject("reddit_video")
                ?: post.optJSONObject("secure_media")?.optJSONObject("reddit_video")
            val vId = Regex("""v\.redd\.it/([A-Za-z0-9]+)""").find(post.optString("url"))?.groupValues?.get(1)
            // The HLS playlist on v.redd.it has every quality plus the audio track, and isn't behind Reddit's block.
            val hls = rv?.optString("hls_url")?.takeIf { it.isNotBlank() }
                ?: vId?.let { "https://v.redd.it/$it/HLSPlaylist.m3u8" }
            return RedditResult(true, hls ?: permalink, rv?.optString("fallback_url"))
        }

        val link = post.optString("url_overridden_by_dest").ifBlank { post.optString("url") }

        // Single image or gif.
        if (imageExt.containsMatchIn(link)) {
            val ext = imageExt.find(link)!!.groupValues[1].lowercase().let { if (it == "jpeg") "jpg" else it }
            progress("Downloading image…", -1)
            httpToFile(link, File(dir, "reddit_${id}.$ext"), REDDIT_UA)
            return RedditResult(false, permalink, null)
        }

        // Text-only post.
        if (link.isBlank() || link.contains("reddit.com/r/") && link.contains("/comments/")) {
            throw NoMediaException("This Reddit post has no photo or video")
        }

        // Linked elsewhere (imgur, redgifs, youtube, streamable…): let yt-dlp handle it.
        return RedditResult(true, link, null)
    }

    /** Login-free fallback: read the old Reddit web page for the post's media link. */
    private fun grabRedditHtml(id: String, dir: File): RedditResult {
        val page = try {
            redditGet("https://old.reddit.com/comments/$id/")
        } catch (e: Exception) {
            throw IllegalStateException(
                if (RedditLoginActivity.isLoggedIn(this)) "Reddit blocked the request (${e.message}). Try again in a bit."
                else "Reddit now blocks downloads unless you're logged in. Open LinkSaver and tap \"Log in to Reddit\" (one time)."
            )
        }
        val thing = Regex("""<div[^>]*id="thing_t3_$id"[^>]*>""").find(page)?.value
            ?: throw IllegalStateException("Couldn't read the Reddit post. Tap \"Log in to Reddit\" in LinkSaver and try again.")
        val link = Regex("""data-url="([^"]+)"""").find(thing)?.groupValues?.get(1)?.replace("&amp;", "&").orEmpty()
        val area = page.substring(page.indexOf(thing)).substringBefore("commentarea")

        // Gallery: collect each image id in order and fetch originals from i.redd.it.
        if (link.contains("/gallery/")) {
            val ids = Regex("""(?:preview|i)\.redd\.it/([A-Za-z0-9]+)\.(jpe?g|png|gif|webp)""").findAll(area)
                .map { it.groupValues[1] to it.groupValues[2].lowercase().let { e -> if (e == "jpeg") "jpg" else e } }
                .distinctBy { it.first }.toList()
            if (ids.isEmpty()) throw IllegalStateException("Couldn't find the gallery images. Try logging in to Reddit in LinkSaver.")
            ids.forEachIndexed { i, (mid, ext) ->
                progress("Downloading ${i + 1}/${ids.size}…", -1)
                try { httpToFile("https://i.redd.it/$mid.$ext", File(dir, "reddit_${id}_${i + 1}.$ext"), REDDIT_UA) }
                catch (e: Exception) { say("Skipped item ${i + 1}: ${e.message}") }
            }
            return RedditResult(false, link, null)
        }
        Regex("""v\.redd\.it/([A-Za-z0-9]+)""").find(link)?.let {
            return RedditResult(true, "https://v.redd.it/${it.groupValues[1]}/HLSPlaylist.m3u8", null)
        }
        if (imageExt.containsMatchIn(link)) {
            val ext = imageExt.find(link)!!.groupValues[1].lowercase().let { if (it == "jpeg") "jpg" else it }
            progress("Downloading image…", -1)
            httpToFile(link, File(dir, "reddit_${id}.$ext"), REDDIT_UA)
            return RedditResult(false, link, null)
        }
        if (link.isBlank() || link.contains("/comments/")) throw NoMediaException("This Reddit post has no photo or video")
        return RedditResult(true, link, null)
    }

    /** GET a reddit.com page as the logged-in user when available. */
    private fun redditGet(url: String): String {
        val c = open(url, RedditLoginActivity.userAgent(this))
        try {
            RedditLoginActivity.cookie(this)?.let { c.setRequestProperty("Cookie", it) }
            c.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
            if (c.responseCode !in 200..299) throw IllegalStateException("HTTP ${c.responseCode}")
            val text = c.inputStream.bufferedReader().readText()
            if (text.contains("blocked by network security", ignoreCase = true)) throw IllegalStateException("blocked")
            return text
        } finally { c.disconnect() }
    }

    // ---------- instagram ----------

    private data class IgItem(val isVideo: Boolean, val url: String)

    /** All photos/videos in a post (carousels included), each at the largest size Instagram has. */
    private fun igItems(code: String): List<IgItem> {
        val media = try { igGraphql(code) } catch (_: Exception) { null }
            ?: try { igEmbed(code) } catch (_: Exception) { null }
            ?: return emptyList()
        val edges = media.optJSONObject("edge_sidecar_to_children")?.optJSONArray("edges")
        val nodes = if (edges != null && edges.length() > 0)
            (0 until edges.length()).mapNotNull { edges.getJSONObject(it).optJSONObject("node") }
        else listOf(media)
        return nodes.mapNotNull { n ->
            if (n.optBoolean("is_video")) IgItem(true, n.optString("video_url"))
            else bestIgImage(n)?.let { IgItem(false, it) }
        }
    }

    /** Asks yt-dlp for the post's details (it keeps up with Instagram changes) and lists every slide. */
    private fun ytdlpItems(url: String): List<IgItem> {
        val req = YoutubeDLRequest(url).apply {
            igCookies(url)?.let { addOption("--cookies", it) }
            addOption("-J")
            addOption("--ignore-no-formats-error")
            addOption("-i")
        }
        val out = YoutubeDL.getInstance().execute(req).out
        val root = JSONObject(out.substring(out.indexOf('{')))
        val entries = root.optJSONArray("entries")
        val nodes = if (entries != null && entries.length() > 0)
            (0 until entries.length()).mapNotNull { entries.optJSONObject(it) }
        else listOf(root)
        return nodes.mapNotNull { e ->
            val formats = e.optJSONArray("formats")
            val hasVideo = (formats != null && (0 until formats.length()).any {
                val f = formats.getJSONObject(it); f.optString("vcodec", "none") != "none" || f.optInt("height", 0) > 0
            }) || e.optString("url").contains(".mp4")
            if (hasVideo) IgItem(true, "")
            else {
                // Photo slide: pick the largest image candidate.
                val th = e.optJSONArray("thumbnails") ?: return@mapNotNull e.optString("thumbnail").takeIf { it.isNotBlank() }?.let { IgItem(false, it) }
                var best: String? = null; var bestPx = -1L
                for (i in 0 until th.length()) {
                    val t = th.getJSONObject(i)
                    val px = t.optLong("width", 0) * t.optLong("height", 0)
                    if (px >= bestPx && t.optString("url").isNotBlank()) { bestPx = px; best = t.optString("url") }
                }
                (best ?: e.optString("thumbnail")).takeIf { it.isNotBlank() }?.let { IgItem(false, it) }
            }
        }
    }

    private fun igCookies(url: String): String? =
        if (url.contains("instagram.com") && InstagramLoginActivity.isLoggedIn(this))
            InstagramLoginActivity.cookieFile(this)?.absolutePath else null

    /** Instagram post codes are the media id written in a base-64 alphabet. */
    private fun igMediaId(code: String): String {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        var n = java.math.BigInteger.ZERO
        val sixtyFour = java.math.BigInteger.valueOf(64)
        for (ch in code.take(11)) {
            val v = alphabet.indexOf(ch)
            require(v >= 0) { "bad post code" }
            n = n.multiply(sixtyFour).add(java.math.BigInteger.valueOf(v.toLong()))
        }
        return n.toString()
    }

    /** Every slide of the post via Instagram's app API, using the saved login. */
    private fun igApiItems(code: String): List<IgItem> {
        val c = open("https://www.instagram.com/api/v1/media/${igMediaId(code)}/info/", InstagramLoginActivity.userAgent(this))
        val text = try {
            InstagramLoginActivity.cookie(this)?.let { c.setRequestProperty("Cookie", it) }
            InstagramLoginActivity.csrf(this)?.let { c.setRequestProperty("X-CSRFToken", it) }
            c.setRequestProperty("X-IG-App-ID", "936619743392459")
            c.setRequestProperty("X-ASBD-ID", "129477")
            c.setRequestProperty("X-Requested-With", "XMLHttpRequest")
            c.setRequestProperty("Referer", "https://www.instagram.com/p/$code/")
            if (c.responseCode == 401 || c.responseCode == 403) throw IllegalStateException("login expired — log in to Instagram again in LinkSaver")
            if (c.responseCode !in 200..299) throw IllegalStateException("HTTP ${c.responseCode}")
            c.inputStream.bufferedReader().readText()
        } finally { c.disconnect() }
        val item = JSONObject(text).optJSONArray("items")?.optJSONObject(0) ?: throw IllegalStateException("post not found")
        val slides = item.optJSONArray("carousel_media")
        val nodes = if (slides != null && slides.length() > 0) (0 until slides.length()).map { slides.getJSONObject(it) } else listOf(item)
        return nodes.mapNotNull { n ->
            val videos = n.optJSONArray("video_versions")
            if (n.optInt("media_type") == 2 || (videos != null && videos.length() > 0)) {
                IgItem(true, largest(videos)?.optString("url").orEmpty())
            } else {
                largest(n.optJSONObject("image_versions2")?.optJSONArray("candidates"))?.optString("url")
                    ?.takeIf { it.isNotBlank() }?.let { IgItem(false, it) }
            }
        }
    }

    private fun largest(arr: org.json.JSONArray?): JSONObject? {
        if (arr == null) return null
        var best: JSONObject? = null
        var bestPx = -1L
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val px = o.optLong("width", 0) * o.optLong("height", 0)
            if (px > bestPx) { bestPx = px; best = o }
        }
        return best
    }

    private fun bestIgImage(n: JSONObject): String? {
        var best: String? = null
        var bestW = -1
        n.optJSONArray("display_resources")?.let { arr ->
            for (i in 0 until arr.length()) {
                val r = arr.getJSONObject(i)
                val w = r.optInt("config_width", 0)
                if (w > bestW && r.optString("src").isNotBlank()) { bestW = w; best = r.optString("src") }
            }
        }
        val dims = n.optJSONObject("dimensions")?.optInt("width", 0) ?: 0
        val display = n.optString("display_url")
        // display_url is the full-size original; prefer it unless a listed size is bigger.
        if (display.isNotBlank() && (best == null || dims >= bestW)) best = display
        return best
    }

    private fun igGraphql(code: String): JSONObject? {
        val vars = JSONObject()
            .put("shortcode", code)
            .put("fetch_tagged_user_count", JSONObject.NULL)
            .put("hoisted_comment_id", JSONObject.NULL)
            .put("hoisted_reply_id", JSONObject.NULL)
        val body = "av=0&__d=www&__user=0&__a=1&__comet_req=7&lsd=AVqbxe3J_YA&jazoest=2957" +
            "&fb_api_caller_class=RelayModern&fb_api_req_friendly_name=PolarisPostActionLoadPostQueryQuery" +
            "&server_timestamps=true&doc_id=8845758582119845&variables=" + URLEncoder.encode(vars.toString(), "UTF-8")
        val c = open("https://www.instagram.com/graphql/query", IG_UA)
        try {
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            c.setRequestProperty("X-IG-App-ID", "936619743392459")
            c.setRequestProperty("X-FB-LSD", "AVqbxe3J_YA")
            c.setRequestProperty("X-ASBD-ID", "129477")
            c.setRequestProperty("X-FB-Friendly-Name", "PolarisPostActionLoadPostQueryQuery")
            c.setRequestProperty("Sec-Fetch-Site", "same-origin")
            c.setRequestProperty("Origin", "https://www.instagram.com")
            c.setRequestProperty("Referer", "https://www.instagram.com/p/$code/")
            c.outputStream.use { it.write(body.toByteArray()) }
            if (c.responseCode !in 200..299) return null
            val text = c.inputStream.bufferedReader().readText()
            return JSONObject(text).optJSONObject("data")?.optJSONObject("xdt_shortcode_media")
        } finally { c.disconnect() }
    }

    /** Fallback: the public embed page carries the same post data. */
    private fun igEmbed(code: String): JSONObject? {
        val html = httpText("https://www.instagram.com/p/$code/embed/captioned/", IG_UA)
        Regex("\"contextJSON\":\"((?:\\\\.|[^\"\\\\])*)\"").find(html)?.let { m ->
            val json = JSONObject("{\"v\":\"" + m.groupValues[1] + "\"}").getString("v")
            val media = JSONObject(json).optJSONObject("gql_data")?.optJSONObject("shortcode_media")
            if (media != null) return media
        }
        // Last resort: the single image shown in the embed, largest srcset entry.
        val img = Regex("<img[^>]*EmbeddedMediaImage[^>]*>").find(html)?.value ?: return null
        val srcset = Regex("srcset=\"([^\"]+)\"").find(img)?.groupValues?.get(1)
        val src = srcset?.split(",")?.map { it.trim().split(" ") }
            ?.maxByOrNull { it.getOrNull(1)?.removeSuffix("w")?.toIntOrNull() ?: 0 }?.firstOrNull()
            ?: Regex("src=\"([^\"]+)\"").find(img)?.groupValues?.get(1) ?: return null
        return JSONObject().put("is_video", false).put("display_url", src.replace("&amp;", "&"))
    }

    // ---------- saving ----------

    private fun saveToGallery(f: File): Pair<Uri, String> {
        val ext = f.extension.lowercase()
        val mime = when (ext) {
            "mp4", "mov" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "m4a" -> "audio/mp4"
            "mp3" -> "audio/mpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "heic" -> "image/heic"
            "avif" -> "image/avif"
            else -> "image/jpeg"
        }
        val (collection, folder) = when {
            mime.startsWith("video") -> MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to Environment.DIRECTORY_MOVIES
            mime.startsWith("image") -> MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to Environment.DIRECTORY_PICTURES
            else -> MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to Environment.DIRECTORY_DOWNLOADS
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, f.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$folder/LinkSaver")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(collection, values) ?: throw IllegalStateException("Couldn't save to gallery")
        contentResolver.openOutputStream(uri)!!.use { out -> f.inputStream().use { it.copyTo(out) } }
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        contentResolver.update(uri, values, null, null)
        return uri to mime
    }

    // ---------- http ----------

    private fun open(url: String, ua: String = UA): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            setRequestProperty("User-Agent", ua)
            connectTimeout = 15000
            readTimeout = 30000
            instanceFollowRedirects = true
        }

    private fun resolveRedirect(url: String, ua: String = IG_UA): String {
        val c = open(url, ua)
        try { c.responseCode; return c.url.toString() } finally { c.disconnect() }
    }

    private fun httpText(url: String, ua: String = UA): String {
        val c = open(url, ua)
        try {
            if (c.responseCode !in 200..299) throw IllegalStateException("HTTP ${c.responseCode}")
            return c.inputStream.bufferedReader().readText()
        } finally { c.disconnect() }
    }

    private fun httpToFile(url: String, dest: File, ua: String = UA) {
        val c = open(url, ua)
        try {
            if (c.responseCode !in 200..299) throw IllegalStateException("HTTP ${c.responseCode}")
            c.inputStream.use { inp -> dest.outputStream().use { inp.copyTo(it) } }
        } finally { c.disconnect() }
    }

    // ---------- ui helpers ----------

    private fun friendlyError(t: Throwable): String {
        val full = t.message ?: t.javaClass.simpleName
        val ytErr = full.lines().map { it.trim() }.lastOrNull { it.startsWith("ERROR") }
            ?: return full.lines().firstOrNull { it.isNotBlank() }?.take(300) ?: "Unknown error" // our own message
        val m = ytErr.lowercase()
        val site = when {
            "instagram" in m -> "Instagram"
            "reddit" in m -> "Reddit"
            "twitter" in m || "x.com" in m -> "X"
            else -> "The site"
        }
        return when {
            "login" in m || "cookies" in m || "rate-limit" in m || "private" in m ->
                "$site wants a login for this post (private, or $site is limiting downloads). Public posts usually work — try again later."
            "no video" in m -> "No video found in that post."
            "unable to resolve host" in m || "network is unreachable" in m -> "No internet connection."
            else -> ytErr.removePrefix("ERROR:").trim().take(300)
        }
    }

    private fun say(line: String) {
        main.post {
            log.add(0, line)
            if (log.size > 50) log.removeAt(log.size - 1)
            onLog?.invoke(line)
        }
    }

    private fun toast(msg: String) = main.post { Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show() }

    private fun openAppIntent(): PendingIntent =
        PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

    private fun progressNotif(text: String, pct: Int): Notification =
        Notification.Builder(this, CH_PROGRESS)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("LinkSaver")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent())
            .apply { if (pct >= 0) setProgress(100, pct, false) else setProgress(0, 0, true) }
            .build()

    private fun progress(text: String, pct: Int) {
        nm.notify(FG_ID, progressNotif(text, pct))
    }

    private fun doneNotif(title: String, text: String, tap: Intent?) {
        val pi = if (tap != null)
            PendingIntent.getActivity(this, notifIds.get(), tap, PendingIntent.FLAG_IMMUTABLE)
        else openAppIntent()
        val n = Notification.Builder(this, CH_DONE)
            .setSmallIcon(if (tap != null) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_notify_error)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        nm.notify(notifIds.getAndIncrement(), n)
    }
}
