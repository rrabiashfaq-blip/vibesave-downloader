package com.vibesave.anime

import android.app.NotificationManager
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.provider.MediaStore
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.Pattern
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

class YtDlpEngine(
    private val context: Context,
    private val historyStore: HistoryStore
) {
    companion object {
        private const val TAG = "VibeSaveYtDlp"
        // Modern desktop User-Agents used ONLY as retry fallbacks (never force mobile UA globally — breaks TikTok!)
        private const val DESKTOP_CHROME_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/142.0.0.0 Safari/537.36"
        private const val DESKTOP_FIREFOX_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0"
        private const val SUBDIR_NAME = "VibeSave"
        private const val NOTIF_ID = 7021
        private const val UPDATE_INTERVAL_MS = 24L * 60L * 60L * 1000L
        private const val PREFS_NAME = "vibesave_engine_meta"
        private const val KEY_LAST_UPDATE_CHECK = "last_ytdlp_update_check"
    }

    @Volatile
    var isInitialized = false
        private set

    @Volatile
    var ffmpegReady = false
        private set

    private val cancelledJobs = ConcurrentHashMap.newKeySet<String>()
    // Caches resolved direct URLs from TikWM fallback so Download is instant after Analyze
    private val directFallbackCache = ConcurrentHashMap<String, CachedDirectMedia>()
    private val speedPattern = Pattern.compile("at\\s+([0-9.]+\\s*[KMGTP]?i?B/s)", Pattern.CASE_INSENSITIVE)
    private val notifManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    @Synchronized
    fun ensureInitialized(): JSONObject {
        if (!isInitialized) {
            YoutubeDL.getInstance().init(context)
            isInitialized = true
        }
        if (!ffmpegReady) {
            try {
                FFmpeg.getInstance().init(context)
                ffmpegReady = true
            } catch (e: Exception) {
                Log.w(TAG, "FFmpeg init warning", e)
            }
        }
        return JSONObject()
            .put("ready", isInitialized)
            .put("ffmpeg_ready", ffmpegReady)
            .put("version", getVersion())
    }

    fun getVersion(): String {
        return try {
            YoutubeDL.getInstance().version(context) ?: "embedded"
        } catch (_: Exception) {
            "embedded"
        }
    }

    fun updateYtDlp(): JSONObject {
        ensureInitialized()
        val status = YoutubeDL.getInstance().updateYoutubeDL(context, YoutubeDL.UpdateChannel.STABLE)
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putLong(KEY_LAST_UPDATE_CHECK, System.currentTimeMillis()).apply()
        val ver = getVersion()
        return JSONObject()
            .put("status", status?.name ?: "DONE")
            .put("version", ver)
    }

    /**
     * Silently updates embedded yt-dlp in background at most once per 24h so extractors stay fresh.
     */
    fun autoUpdateIfStale(): JSONObject? {
        return try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val last = prefs.getLong(KEY_LAST_UPDATE_CHECK, 0L)
            if (System.currentTimeMillis() - last < UPDATE_INTERVAL_MS) return null
            Log.d(TAG, "Running background yt-dlp freshness update...")
            updateYtDlp()
        } catch (e: Exception) {
            Log.w(TAG, "Background yt-dlp update skipped: ${e.message}")
            null
        }
    }

    private fun isTikTokUrl(url: String): Boolean {
        val u = url.lowercase(Locale.ROOT)
        return "tiktok.com" in u || "vm.tiktok.com" in u || "vt.tiktok.com" in u
    }

    private fun isYouTubeUrl(url: String): Boolean {
        val u = url.lowercase(Locale.ROOT)
        return "youtube.com" in u || "youtu.be" in u
    }

    private fun isDirectMediaPath(url: String): Boolean {
        val lowerPath = try {
            Uri.parse(url).path?.lowercase(Locale.ROOT) ?: ""
        } catch (_: Exception) {
            ""
        }
        return lowerPath.endsWith(".mp4") || lowerPath.endsWith(".webm") ||
            lowerPath.endsWith(".mov") || lowerPath.endsWith(".m4v") ||
            lowerPath.endsWith(".mp3") || lowerPath.endsWith(".m4a")
    }

    fun analyzeUrl(rawUrl: String): JSONObject {
        val cleanUrl = rawUrl.trim()
        if (!cleanUrl.startsWith("http://", ignoreCase = true) &&
            !cleanUrl.startsWith("https://", ignoreCase = true)
        ) {
            throw IllegalArgumentException("Please paste a valid https:// or http:// video link.")
        }

        ensureInitialized()

        // Direct media file shortcut
        if (isDirectMediaPath(cleanUrl)) {
            return buildDirectLinkAnalyzeResponse(cleanUrl)
        }

        // Build resilient yt-dlp attempt chain:
        // 1) Native yt-dlp default (NO forced mobile UA — fixes TikTok status code 0!)
        // 2) Fresh desktop Chrome UA
        // 3) Fresh desktop Firefox UA (for TikTok / bot-sensitive sites) or android/web client (for YouTube)
        val strategies = mutableListOf<AnalyzeStrategy>()
        strategies.add(AnalyzeStrategy(name = "default", userAgent = null, extraArgs = emptyList()))
        strategies.add(AnalyzeStrategy(name = "desktop_chrome", userAgent = DESKTOP_CHROME_UA, extraArgs = emptyList()))
        if (isTikTokUrl(cleanUrl)) {
            strategies.add(AnalyzeStrategy(name = "desktop_firefox", userAgent = DESKTOP_FIREFOX_UA, extraArgs = emptyList()))
        } else if (isYouTubeUrl(cleanUrl)) {
            strategies.add(
                AnalyzeStrategy(
                    name = "youtube_android",
                    userAgent = null,
                    extraArgs = listOf("--extractor-args" to "youtube:player_client=android,web")
                )
            )
        }

        var lastError: Exception? = null
        for (strategy in strategies) {
            try {
                Log.d(TAG, "Analyzing ($cleanUrl) with strategy=${strategy.name}")
                val parsed = executeDumpJson(cleanUrl, strategy)
                directFallbackCache.remove(cleanUrl)
                return buildAnalyzeResponse(cleanUrl, parsed)
            } catch (e: Exception) {
                lastError = e
                Log.w(TAG, "Strategy ${strategy.name} failed: ${e.message}")
            }
        }

        // For TikTok: automatic no-watermark direct resolver fallback (zero backend of ours!)
        if (isTikTokUrl(cleanUrl)) {
            try {
                Log.d(TAG, "Trying TikWM fallback for TikTok URL...")
                return analyzeTikTokViaTikWm(cleanUrl)
            } catch (tkErr: Exception) {
                Log.w(TAG, "TikWM fallback failed: ${tkErr.message}")
            }
        }

        // Last-chance: if error looks like outdated yt-dlp, try updating once and retry default
        val errMsg = lastError?.message ?: "Could not fetch video details."
        if (looksLikeOutdatedYtDlp(errMsg)) {
            try {
                Log.d(TAG, "Attempting auto-update of yt-dlp after error...")
                updateYtDlp()
                val parsed = executeDumpJson(cleanUrl, AnalyzeStrategy("after_update", null, emptyList()))
                return buildAnalyzeResponse(cleanUrl, parsed)
            } catch (retryErr: Exception) {
                lastError = retryErr
            }
        }

        throw RuntimeException(cleanErrorMessage(lastError?.message ?: errMsg))
    }

    private fun looksLikeOutdatedYtDlp(msg: String): Boolean {
        val m = msg.lowercase(Locale.ROOT)
        return "status code 0" in m ||
            "unable to extract" in m ||
            "unexpected response" in m ||
            "confirm you are on the latest" in m ||
            "sign in to confirm" in m ||
            "http error 403" in m
    }

    private fun executeDumpJson(cleanUrl: String, strategy: AnalyzeStrategy): JSONObject {
        val request = YoutubeDLRequest(cleanUrl).apply {
            addOption("--dump-single-json")
            addOption("--no-playlist")
            addOption("--no-warnings")
            addOption("--skip-download")
            addOption("--socket-timeout", "18")
            addOption("--extractor-retries", "2")
            if (!strategy.userAgent.isNullOrBlank()) {
                addOption("--user-agent", strategy.userAgent)
            }
            for ((k, v) in strategy.extraArgs) {
                addOption(k, v)
            }
        }
        val response = YoutubeDL.getInstance().execute(request, null, null)
        val jsonText = response.out.trim()
        if (jsonText.isBlank()) {
            throw RuntimeException("Empty response from yt-dlp.")
        }
        val firstBrace = jsonText.indexOf('{')
        val lastBrace = jsonText.lastIndexOf('}')
        return if (firstBrace >= 0 && lastBrace > firstBrace) {
            JSONObject(jsonText.substring(firstBrace, lastBrace + 1))
        } else {
            JSONObject(jsonText)
        }
    }

    private fun analyzeTikTokViaTikWm(cleanUrl: String): JSONObject {
        val encoded = URLEncoder.encode(cleanUrl, "UTF-8")
        val body = "url=$encoded&hd=1".toByteArray(Charsets.UTF_8)
        val conn = URL("https://www.tikwm.com/api/").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.connectTimeout = 15_000
        conn.readTimeout = 20_000
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
        conn.setRequestProperty("User-Agent", DESKTOP_CHROME_UA)
        conn.setRequestProperty("Accept", "application/json")
        conn.outputStream.use { it.write(body) }

        val respCode = conn.responseCode
        val stream = if (respCode in 200..299) conn.inputStream else conn.errorStream
        val text = BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { it.readText() }
        conn.disconnect()

        if (respCode !in 200..299) {
            throw RuntimeException("TikWM HTTP $respCode")
        }
        val root = JSONObject(text)
        if (root.optInt("code", -1) != 0) {
            throw RuntimeException(root.optString("msg", "TikTok video unavailable."))
        }
        val data = root.optJSONObject("data") ?: throw RuntimeException("Missing TikTok media data.")

        fun absTikWmUrl(raw: String): String {
            val s = raw.trim()
            return when {
                s.isBlank() -> ""
                s.startsWith("http://") || s.startsWith("https://") -> s
                s.startsWith("/") -> "https://www.tikwm.com$s"
                else -> "https://www.tikwm.com/$s"
            }
        }

        val hdUrl = absTikWmUrl(data.optString("hdplay"))
        val sdUrl = absTikWmUrl(data.optString("play"))
        val wmUrl = absTikWmUrl(data.optString("wmplay"))
        val musicUrl = absTikWmUrl(data.optString("music"))
        val bestMp4 = hdUrl.ifBlank { sdUrl }.ifBlank { wmUrl }
        if (bestMp4.isBlank()) {
            throw RuntimeException("No downloadable video URL found for this TikTok.")
        }

        val hdSize = data.optLong("hd_size", 0L)
        val sdSize = data.optLong("size", 0L)
        val title = data.optString("title").ifBlank { "TikTok Video" }
        val duration = data.optDouble("duration", 0.0).takeIf { !it.isNaN() && it > 0 } ?: 0.0
        val authorObj = data.optJSONObject("author")
        val uploader = authorObj?.optString("nickname")?.ifBlank {
            authorObj.optString("unique_id")
        }?.ifBlank { "TikTok Creator" } ?: "TikTok Creator"
        val thumbUrl = absTikWmUrl(data.optString("cover").ifBlank { data.optString("origin_cover") })

        directFallbackCache[cleanUrl] = CachedDirectMedia(
            hdUrl = bestMp4,
            sdUrl = sdUrl.ifBlank { bestMp4 },
            audioUrl = musicUrl,
            title = title,
            thumbUrl = thumbUrl
        )

        val qualities = JSONArray()
        if (hdUrl.isNotBlank()) {
            qualities.put(
                JSONObject()
                    .put("id", "1080p")
                    .put("label", "1080p HD (No Watermark)")
                    .put("sub", "MP4 • Best Quality")
                    .put("badge", "HD")
                    .put("ext", "mp4")
                    .put("size_human", humanSize(hdSize).ifBlank { "MP4" })
            )
        }
        qualities.put(
            JSONObject()
                .put("id", "720p")
                .put("label", if (hdUrl.isNotBlank()) "720p Standard" else "HD (No Watermark)")
                .put("sub", "MP4 • Fast Save")
                .put("badge", "MP4")
                .put("ext", "mp4")
                .put("size_human", humanSize(sdSize).ifBlank { "MP4" })
        )
        if (musicUrl.isNotBlank()) {
            qualities.put(
                JSONObject()
                    .put("id", "audio")
                    .put("label", "MP3 Audio")
                    .put("sub", "Original Sound")
                    .put("badge", "MP3")
                    .put("ext", "mp3")
                    .put("size_human", "Audio")
            )
        }

        return JSONObject()
            .put("url", cleanUrl)
            .put("title", title)
            .put("uploader", uploader)
            .put("platform", "TikTok")
            .put("duration", duration)
            .put("duration_human", if (duration > 0) formatDuration(duration) else "TikTok")
            .put("thumb_url", thumbUrl)
            .put("qualities", qualities)
    }

    private fun buildDirectLinkAnalyzeResponse(cleanUrl: String): JSONObject {
        val lowerPath = Uri.parse(cleanUrl).path?.lowercase(Locale.ROOT) ?: ""
        val len = probeDirectContentLength(cleanUrl)
        val fileName = Uri.parse(cleanUrl).lastPathSegment ?: "Direct Video"
        val qualities = JSONArray()
            .put(
                JSONObject()
                    .put("id", "1080p")
                    .put("label", "Original Quality")
                    .put("sub", "Direct Media")
                    .put("badge", "HD")
                    .put("ext", if (lowerPath.endsWith(".mp3")) "mp3" else "mp4")
                    .put("size_human", humanSize(len).ifBlank { "Direct" })
            )
            .put(
                JSONObject()
                    .put("id", "audio")
                    .put("label", "MP3 Audio")
                    .put("sub", "Audio Only • 192kbps")
                    .put("badge", "MP3")
                    .put("ext", "mp3")
                    .put("size_human", "Audio")
            )
        return JSONObject()
            .put("url", cleanUrl)
            .put("title", fileName)
            .put("uploader", "Direct Media")
            .put("platform", "Direct Link")
            .put("duration", 0)
            .put("duration_human", "Direct File")
            .put("thumb_url", "")
            .put("qualities", qualities)
    }

    private fun buildAnalyzeResponse(cleanUrl: String, root: JSONObject): JSONObject {
        var info = root
        val entries = root.optJSONArray("entries")
        if (entries != null && entries.length() > 0) {
            for (i in 0 until entries.length()) {
                val entry = entries.optJSONObject(i)
                if (entry != null) {
                    info = entry
                    break
                }
            }
        }

        val title = info.optString("title").ifBlank { "Untitled Video" }
        val duration = info.optDouble("duration", 0.0).takeIf { !it.isNaN() && it > 0 } ?: 0.0
        val uploader = info.optString("uploader")
            .ifBlank { info.optString("channel") }
            .ifBlank { "Creator" }
        val extractor = info.optString("extractor_key")
        val platform = detectPlatform(cleanUrl, extractor)
        val thumbUrl = info.optString("thumbnail")

        val formats = info.optJSONArray("formats") ?: JSONArray()
        val heightSizes = mutableMapOf<Int, Long>()
        var bestAudioSize = 0L

        for (i in 0 until formats.length()) {
            val f = formats.optJSONObject(i) ?: continue
            val vcodec = f.optString("vcodec", "none")
            val acodec = f.optString("acodec", "none")
            val fsize = max(
                f.optLong("filesize", 0L),
                f.optLong("filesize_approx", 0L)
            )
            if (vcodec == "none" && acodec != "none") {
                bestAudioSize = max(bestAudioSize, fsize)
            } else if (vcodec != "none") {
                val fw = f.optInt("width", 0)
                val fh = f.optInt("height", 0)
                val tierDim = if (fw > 0 && fh > 0 && fh > fw) min(fw, fh) else fh
                if (tierDim > 0) {
                    val prev = heightSizes[tierDim] ?: 0L
                    heightSizes[tierDim] = max(prev, fsize)
                }
            }
        }

        val availDims = heightSizes.keys.sortedDescending()
        val tiers = listOf(
            Tier("1080p", 1080, "1080p Full HD", "MP4 • Crystal Clear", "FHD"),
            Tier("720p", 720, "720p HD", "MP4 • Recommended", "HD"),
            Tier("480p", 480, "480p Standard", "MP4 • Balanced", "SD"),
            Tier("360p", 360, "360p Fast", "MP4 • Data Saver", "FAST")
        )

        val qualities = JSONArray()
        for (tier in tiers) {
            var est = 0L
            if (availDims.isNotEmpty()) {
                val leDims = availDims.filter { it <= tier.dim + 60 }
                val pickDim = leDims.maxOrNull() ?: availDims.minByOrNull { abs(it - tier.dim) }
                val vs = if (pickDim != null) heightSizes[pickDim] ?: 0L else 0L
                if (vs > 0L) est = vs + bestAudioSize
            }
            qualities.put(
                JSONObject()
                    .put("id", tier.id)
                    .put("label", tier.label)
                    .put("sub", tier.sub)
                    .put("badge", tier.badge)
                    .put("ext", "mp4")
                    .put("size_human", humanSize(est).ifBlank { "MP4" })
            )
        }

        qualities.put(
            JSONObject()
                .put("id", "audio")
                .put("label", "MP3 Audio")
                .put("sub", "Audio Only • 192kbps")
                .put("badge", "MP3")
                .put("ext", "mp3")
                .put("size_human", humanSize(bestAudioSize).ifBlank { "MP3" })
        )

        return JSONObject()
            .put("url", cleanUrl)
            .put("title", title)
            .put("uploader", uploader)
            .put("platform", platform)
            .put("duration", duration)
            .put("duration_human", if (duration > 0) formatDuration(duration) else "Video")
            .put("thumb_url", thumbUrl)
            .put("qualities", qualities)
    }

    fun downloadVideo(
        jobId: String,
        rawUrl: String,
        quality: String,
        customTitle: String?,
        thumbUrl: String?,
        platform: String?,
        onProgress: (progress: Float, stage: String, speed: String, eta: String) -> Unit
    ): JSONObject {
        val cleanUrl = rawUrl.trim()
        cancelledJobs.remove(jobId)
        ensureInitialized()

        val isAudio = quality.equals("audio", ignoreCase = true) || quality.equals("mp3", ignoreCase = true)
        val targetExt = if (isAudio) "mp3" else "mp4"
        val workDir = File(context.getExternalFilesDir(null) ?: context.cacheDir, "vibesave_work/$jobId")
        workDir.mkdirs()

        val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "VibeSave::DownloadLock")
        wakeLock.acquire(15 * 60 * 1000L)

        try {
            val safeTitle = sanitizeStem(customTitle ?: "Video")
            updateNotification(safeTitle, 3, "Preparing download...")
            onProgress(3f, "Starting download...", "", "")

            var downloadedViaDirect = false
            var lastSpeed = ""

            // 1) If already resolved via TikWM fallback during Analyze, stream directly at full speed!
            val cached = directFallbackCache[cleanUrl]
            if (cached != null) {
                val directTarget = when {
                    isAudio && cached.audioUrl.isNotBlank() -> cached.audioUrl
                    quality == "1080p" -> cached.hdUrl
                    else -> cached.sdUrl
                }
                if (directTarget.isNotBlank()) {
                    val destFile = File(workDir, "$safeTitle.$targetExt")
                    downloadDirectHttp(directTarget, destFile, jobId) { pct, spd ->
                        lastSpeed = spd
                        val uiPct = (pct * 0.94f).coerceAtLeast(4f)
                        onProgress(uiPct, "Downloading TikTok (No Watermark)...", spd, "")
                        updateNotification(safeTitle, uiPct.roundToInt(), "Downloading TikTok...")
                    }
                    downloadedViaDirect = true
                }
            } else if (isDirectMediaPath(cleanUrl)) {
                val destFile = File(workDir, "$safeTitle.$targetExt")
                downloadDirectHttp(cleanUrl, destFile, jobId) { pct, spd ->
                    lastSpeed = spd
                    onProgress((pct * 0.94f).coerceAtLeast(4f), "Downloading direct media...", spd, "")
                }
                downloadedViaDirect = true
            }

            // 2) Standard yt-dlp local engine (with clean default UA first, desktop Chrome fallback second)
            if (!downloadedViaDirect) {
                val dlStrategies = mutableListOf<AnalyzeStrategy>(
                    AnalyzeStrategy("default", null, emptyList()),
                    AnalyzeStrategy("desktop_chrome", DESKTOP_CHROME_UA, emptyList())
                )
                if (isYouTubeUrl(cleanUrl)) {
                    dlStrategies.add(
                        AnalyzeStrategy(
                            "youtube_android",
                            null,
                            listOf("--extractor-args" to "youtube:player_client=android,web")
                        )
                    )
                }

                var succeeded = false
                var lastErr: Exception? = null
                for (strategy in dlStrategies) {
                    if (cancelledJobs.contains(jobId)) {
                        throw InterruptedException("Download cancelled.")
                    }
                    try {
                        executeYtDlpDownload(
                            jobId = jobId,
                            cleanUrl = cleanUrl,
                            safeTitle = safeTitle,
                            workDir = workDir,
                            isAudio = isAudio,
                            quality = quality,
                            strategy = strategy
                        ) { uiPct, stage, spd, etaStr ->
                            lastSpeed = spd
                            onProgress(uiPct, stage, spd, etaStr)
                        }
                        succeeded = true
                        break
                    } catch (e: Exception) {
                        if (cancelledJobs.contains(jobId) || e is InterruptedException) {
                            throw InterruptedException("Download cancelled.")
                        }
                        lastErr = e
                        Log.w(TAG, "Download strategy ${strategy.name} failed: ${e.message}")
                    }
                }

                // 3) TikTok direct no-watermark fallback during download as well
                if (!succeeded && isTikTokUrl(cleanUrl)) {
                    try {
                        onProgress(6f, "Trying fast TikTok mirror...", "", "")
                        analyzeTikTokViaTikWm(cleanUrl)
                        val tkCached = directFallbackCache[cleanUrl]
                        if (tkCached != null) {
                            val directTarget = when {
                                isAudio && tkCached.audioUrl.isNotBlank() -> tkCached.audioUrl
                                quality == "1080p" -> tkCached.hdUrl
                                else -> tkCached.sdUrl
                            }
                            if (directTarget.isNotBlank()) {
                                val destFile = File(workDir, "$safeTitle.$targetExt")
                                downloadDirectHttp(directTarget, destFile, jobId) { pct, spd ->
                                    lastSpeed = spd
                                    onProgress((pct * 0.94f).coerceAtLeast(6f), "Downloading TikTok (No Watermark)...", spd, "")
                                }
                                succeeded = true
                            }
                        }
                    } catch (tkErr: Exception) {
                        Log.w(TAG, "Download TikWM fallback failed: ${tkErr.message}")
                    }
                }

                if (!succeeded) {
                    throw (lastErr ?: RuntimeException("Download failed."))
                }
            }

            if (cancelledJobs.contains(jobId)) {
                throw InterruptedException("Download cancelled.")
            }

            // Locate downloaded file
            val outputFile = workDir.listFiles()
                ?.filter { it.isFile && it.length() > 0 && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") }
                ?.maxByOrNull { it.length() }
                ?: throw RuntimeException("Downloaded file not found.")

            onProgress(96f, "Saving to Downloads/$SUBDIR_NAME...", lastSpeed, "")
            updateNotification(safeTitle, 96, "Saving to Gallery...")

            val finalExt = outputFile.extension.lowercase(Locale.ROOT).ifBlank { targetExt }
            val finalFileName = "${sanitizeStem(outputFile.nameWithoutExtension)}.$finalExt"
            val mimeType = MimeTypeMap.getSingleton().getMimeTypeFromExtension(finalExt)
                ?: if (isAudio) "audio/mpeg" else "video/mp4"

            val savedUriString = publishToPublicDownloads(outputFile, finalFileName, mimeType)
            val sizeBytes = outputFile.length()

            workDir.deleteRecursively()

            val historyItem = JSONObject()
                .put("id", jobId)
                .put("title", customTitle?.ifBlank { outputFile.nameWithoutExtension } ?: outputFile.nameWithoutExtension)
                .put("filename", finalFileName)
                .put("ext", finalExt)
                .put("mime", mimeType)
                .put("quality", if (isAudio) "MP3" else quality.uppercase(Locale.ROOT))
                .put("platform", platform?.ifBlank { detectPlatform(cleanUrl, "") } ?: detectPlatform(cleanUrl, ""))
                .put("thumb_url", thumbUrl ?: "")
                .put("size_bytes", sizeBytes)
                .put("size_human", humanSize(sizeBytes))
                .put("uri", savedUriString)
                .put("saved_path", "Downloads/$SUBDIR_NAME/$finalFileName")
                .put("timestamp", System.currentTimeMillis())

            historyStore.add(historyItem)
            notifManager.cancel(NOTIF_ID)
            onProgress(100f, "Saved to Downloads/$SUBDIR_NAME!", "", "")
            return historyItem
        } catch (e: Exception) {
            notifManager.cancel(NOTIF_ID)
            workDir.deleteRecursively()
            if (cancelledJobs.contains(jobId) || e is InterruptedException) {
                throw InterruptedException("Download cancelled.")
            }
            throw RuntimeException(cleanErrorMessage(e.message ?: "Download failed."))
        } finally {
            cancelledJobs.remove(jobId)
            if (wakeLock.isHeld) {
                try {
                    wakeLock.release()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun executeYtDlpDownload(
        jobId: String,
        cleanUrl: String,
        safeTitle: String,
        workDir: File,
        isAudio: Boolean,
        quality: String,
        strategy: AnalyzeStrategy,
        onProgress: (Float, String, String, String) -> Unit
    ) {
        val outTemplate = File(workDir, "$safeTitle.%(ext)s").absolutePath
        val request = YoutubeDLRequest(cleanUrl).apply {
            addOption("--no-playlist")
            addOption("--no-warnings")
            addOption("--no-mtime")
            addOption("--newline")
            addOption("--socket-timeout", "25")
            addOption("--retries", "4")
            addOption("--fragment-retries", "4")
            if (!strategy.userAgent.isNullOrBlank()) {
                addOption("--user-agent", strategy.userAgent)
            }
            for ((k, v) in strategy.extraArgs) {
                addOption(k, v)
            }
            addOption("-o", outTemplate)

            if (isAudio) {
                addOption("-f", "bestaudio/best")
                addOption("-x")
                addOption("--audio-format", "mp3")
                addOption("--audio-quality", "192K")
            } else {
                val m = Pattern.compile("^(\\d+)p$").matcher(quality.lowercase(Locale.ROOT).trim())
                val maxDim = if (m.matches()) m.group(1)?.toIntOrNull() ?: 720 else 720
                val fmt = if (ffmpegReady) {
                    "bestvideo[height<=$maxDim][vcodec^=avc]+bestaudio[acodec^=mp4a]/" +
                        "bestvideo[width<=$maxDim][vcodec^=avc]+bestaudio[acodec^=mp4a]/" +
                        "best[height<=$maxDim][vcodec^=avc]/" +
                        "best[width<=$maxDim][vcodec^=avc]/" +
                        "bestvideo[height<=$maxDim]+bestaudio/" +
                        "bestvideo[width<=$maxDim]+bestaudio/" +
                        "best[height<=$maxDim]/best[width<=$maxDim]/best"
                } else {
                    "best[height<=$maxDim][ext=mp4]/best[width<=$maxDim][ext=mp4]/best[ext=mp4]/best"
                }
                addOption("-f", fmt)
                if (ffmpegReady) {
                    addOption("--merge-output-format", "mp4")
                    addOption("--postprocessor-args", "Merger:-movflags +faststart")
                }
            }
        }

        var lastSpeed = ""
        var lastNotifTime = 0L

        YoutubeDL.getInstance().execute(request, jobId) { progress, etaInSeconds, line ->
            if (cancelledJobs.contains(jobId)) return@execute
            val matcher = speedPattern.matcher(line)
            if (matcher.find()) {
                lastSpeed = matcher.group(1) ?: lastSpeed
            }

            val clamped = progress.coerceIn(0f, 100f)
            val stage = when {
                line.contains("[Merger]", ignoreCase = true) ||
                    line.contains("Merging", ignoreCase = true) -> "Merging streams with FFmpeg..."
                line.contains("[ExtractAudio]", ignoreCase = true) ||
                    line.contains("Converting", ignoreCase = true) -> "Extracting MP3 audio..."
                clamped >= 99.5f -> "Finalizing file..."
                else -> "Downloading locally..."
            }
            val etaStr = if (etaInSeconds > 0) formatDuration(etaInSeconds.toDouble()) else ""
            val uiProgress = if (clamped >= 99.5f) 94f else (clamped * 0.92f).coerceAtLeast(4f)
            onProgress(uiProgress, stage, lastSpeed, etaStr)

            val now = System.currentTimeMillis()
            if (now - lastNotifTime > 700L) {
                lastNotifTime = now
                updateNotification(safeTitle, uiProgress.roundToInt(), stage)
            }
        }
    }

    fun cancelDownload(jobId: String) {
        cancelledJobs.add(jobId)
        try {
            YoutubeDL.getInstance().destroyProcessById(jobId)
        } catch (e: Exception) {
            Log.w(TAG, "Cancel process warning", e)
        }
        notifManager.cancel(NOTIF_ID)
    }

    private fun downloadDirectHttp(
        urlStr: String,
        dest: File,
        jobId: String,
        onPct: (Float, String) -> Unit
    ) {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        conn.setRequestProperty("User-Agent", DESKTOP_CHROME_UA)
        conn.setRequestProperty("Referer", "https://www.tiktok.com/")
        conn.connectTimeout = 20_000
        conn.readTimeout = 30_000
        conn.instanceFollowRedirects = true
        conn.connect()

        if (conn.responseCode !in 200..299) {
            conn.disconnect()
            throw RuntimeException("HTTP ${conn.responseCode} while downloading video.")
        }

        val total = conn.contentLengthLong
        var done = 0L
        val start = System.currentTimeMillis()
        conn.inputStream.use { input ->
            FileOutputStream(dest).use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    if (cancelledJobs.contains(jobId)) {
                        throw InterruptedException("Download cancelled.")
                    }
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    done += n
                    val elapsedSec = max(0.25, (System.currentTimeMillis() - start) / 1000.0)
                    val speedBps = (done / elapsedSec).toLong()
                    val pct = if (total > 0) ((done * 100f) / total).coerceIn(1f, 100f) else 50f
                    onPct(pct, "${humanSize(speedBps)}/s")
                }
            }
        }
        conn.disconnect()
    }

    private fun publishToPublicDownloads(source: File, fileName: String, mimeType: String): String {
        val resolver = context.contentResolver
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$SUBDIR_NAME")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw RuntimeException("Could not create file in Downloads.")
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(source).use { inp -> inp.copyTo(out, 64 * 1024) }
                } ?: throw RuntimeException("Could not write to Downloads.")
                val doneValues = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                resolver.update(uri, doneValues, null, null)
                return uri.toString()
            } catch (e: Exception) {
                resolver.delete(uri, null, null)
                throw e
            }
        } else {
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                SUBDIR_NAME
            )
            dir.mkdirs()
            var target = File(dir, fileName)
            if (target.exists()) {
                val base = target.nameWithoutExtension
                val ext = target.extension
                target = File(dir, "${base}_${System.currentTimeMillis() % 10000}.$ext")
            }
            source.copyTo(target, overwrite = true)
            MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), arrayOf(mimeType), null)
            return FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                target
            ).toString()
        }
    }

    private fun updateNotification(title: String, progress: Int, stage: String) {
        try {
            val builder = NotificationCompat.Builder(context, VibeSaveApp.DOWNLOAD_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(title)
                .setContentText(stage)
                .setOngoing(progress < 100)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setProgress(100, progress.coerceIn(0, 100), progress <= 3)
            notifManager.notify(NOTIF_ID, builder.build())
        } catch (_: Exception) {
        }
    }

    private fun probeDirectContentLength(urlStr: String): Long {
        return try {
            val conn = URL(urlStr).openConnection() as HttpURLConnection
            conn.requestMethod = "HEAD"
            conn.setRequestProperty("User-Agent", DESKTOP_CHROME_UA)
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            val len = conn.contentLengthLong
            conn.disconnect()
            len.coerceAtLeast(0L)
        } catch (_: Exception) {
            0L
        }
    }

    private fun detectPlatform(url: String, extractor: String): String {
        val u = url.lowercase(Locale.ROOT)
        val ex = extractor.lowercase(Locale.ROOT)
        return when {
            "youtube.com/shorts" in u -> "YouTube Shorts"
            "youtube.com" in u || "youtu.be" in u || "youtube" in ex -> "YouTube"
            "instagram.com/reel" in u -> "Instagram Reels"
            "instagram.com" in u || "instagram" in ex -> "Instagram"
            "tiktok.com" in u || "tiktok" in ex -> "TikTok"
            "facebook.com" in u || "fb.watch" in u || "facebook" in ex -> "Facebook"
            "twitter.com" in u || "x.com" in u || "twitter" in ex -> "X (Twitter)"
            "reddit.com" in u || "redd.it" in u || "reddit" in ex -> "Reddit"
            "dailymotion.com" in u || "dai.ly" in u -> "Dailymotion"
            "vimeo.com" in u -> "Vimeo"
            "soundcloud.com" in u -> "SoundCloud"
            "pinterest." in u || "pin.it" in u -> "Pinterest"
            else -> "Web Video"
        }
    }

    private fun sanitizeStem(raw: String): String {
        val cleaned = raw
            .replace(Regex("[\\\\/*?:\"><|#%&\r\n]+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim(' ', '.')
            .ifBlank { "VibeSave_Video" }
        return if (cleaned.length > 64) cleaned.substring(0, 64).trimEnd() else cleaned
    }

    private fun humanSize(bytes: Long): String {
        if (bytes <= 0L) return ""
        val units = arrayOf("B", "KB", "MB", "GB")
        var v = bytes.toDouble()
        var idx = 0
        while (v >= 1024.0 && idx < units.lastIndex) {
            v /= 1024.0
            idx++
        }
        return if (idx == 0) "${v.toLong()} B" else String.format(Locale.US, "%.1f %s", v, units[idx])
    }

    private fun formatDuration(seconds: Double): String {
        val total = seconds.roundToInt().coerceAtLeast(0)
        val hrs = total / 3600
        val mins = (total % 3600) / 60
        val secs = total % 60
        return if (hrs > 0) {
            String.format(Locale.US, "%02d:%02d:%02d", hrs, mins, secs)
        } else {
            String.format(Locale.US, "%02d:%02d", mins, secs)
        }
    }

    private fun cleanErrorMessage(msg: String): String {
        val stripped = msg
            .replace(Regex("\u001B\\[[0-9;]*m"), "")
            .replace("ERROR:", "")
            .trim()
        return if (stripped.length > 220) stripped.substring(0, 220) + "..." else stripped
    }

    private data class AnalyzeStrategy(
        val name: String,
        val userAgent: String?,
        val extraArgs: List<Pair<String, String>>
    )

    private data class CachedDirectMedia(
        val hdUrl: String,
        val sdUrl: String,
        val audioUrl: String,
        val title: String,
        val thumbUrl: String
    )

    private data class Tier(
        val id: String,
        val dim: Int,
        val label: String,
        val sub: String,
        val badge: String
    )
}
