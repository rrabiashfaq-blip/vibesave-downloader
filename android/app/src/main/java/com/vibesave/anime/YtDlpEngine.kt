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
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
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
        private const val BROWSER_UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
        private const val SUBDIR_NAME = "VibeSave"
        private const val NOTIF_ID = 7021
    }

    @Volatile
    var isInitialized = false
        private set

    @Volatile
    var ffmpegReady = false
        private set

    private val cancelledJobs = ConcurrentHashMap.newKeySet<String>()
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
        val ver = getVersion()
        return JSONObject()
            .put("status", status?.name ?: "DONE")
            .put("version", ver)
    }

    fun analyzeUrl(rawUrl: String): JSONObject {
        val cleanUrl = rawUrl.trim()
        if (!cleanUrl.startsWith("http://", ignoreCase = true) &&
            !cleanUrl.startsWith("https://", ignoreCase = true)
        ) {
            throw IllegalArgumentException("Please paste a valid https:// or http:// video link.")
        }

        ensureInitialized()

        return try {
            val request = YoutubeDLRequest(cleanUrl).apply {
                addOption("--dump-single-json")
                addOption("--no-playlist")
                addOption("--no-warnings")
                addOption("--skip-download")
                addOption("--socket-timeout", "18")
                addOption("--extractor-retries", "2")
                addOption("--user-agent", BROWSER_UA)
            }
            val response = YoutubeDL.getInstance().execute(request, null, null)
            val jsonText = (response.out ?: "").trim()
            if (jsonText.isBlank()) {
                throw RuntimeException("Empty response from yt-dlp.")
            }
            val firstBrace = jsonText.indexOf('{')
            val lastBrace = jsonText.lastIndexOf('}')
            val parsed = if (firstBrace >= 0 && lastBrace > firstBrace) {
                JSONObject(jsonText.substring(firstBrace, lastBrace + 1))
            } else {
                JSONObject(jsonText)
            }
            buildAnalyzeResponse(cleanUrl, parsed)
        } catch (e: Exception) {
            // Fallback for direct media URLs (.mp4/.webm/.mov/.mp3/.m4a)
            val lowerPath = try {
                Uri.parse(cleanUrl).path?.lowercase(Locale.ROOT) ?: ""
            } catch (_: Exception) {
                ""
            }
            if (lowerPath.endsWith(".mp4") || lowerPath.endsWith(".webm") ||
                lowerPath.endsWith(".mov") || lowerPath.endsWith(".m4v") ||
                lowerPath.endsWith(".mp3") || lowerPath.endsWith(".m4a")
            ) {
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
                JSONObject()
                    .put("url", cleanUrl)
                    .put("title", fileName)
                    .put("uploader", "Direct Media")
                    .put("platform", "Direct Link")
                    .put("duration", 0)
                    .put("duration_human", "Direct File")
                    .put("thumb_url", "")
                    .put("qualities", qualities)
            } else {
                val cleanMsg = cleanErrorMessage(e.message ?: "Could not fetch video details.")
                throw RuntimeException(cleanMsg)
            }
        }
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
            updateNotification(safeTitle, 3, "Preparing local yt-dlp...")
            onProgress(3f, "Connecting with local yt-dlp...", "", "")

            val outTemplate = File(workDir, "$safeTitle.%(ext)s").absolutePath
            val request = YoutubeDLRequest(cleanUrl).apply {
                addOption("--no-playlist")
                addOption("--no-warnings")
                addOption("--no-mtime")
                addOption("--newline")
                addOption("--socket-timeout", "25")
                addOption("--retries", "4")
                addOption("--fragment-retries", "4")
                addOption("--user-agent", BROWSER_UA)
                addOption("-o", outTemplate)

                if (isAudio) {
                    addOption("-f", "bestaudio/best")
                    addOption("-x")
                    addOption("--audio-format", "mp3")
                    addOption("--audio-quality", "192K")
                } else {
                    val m = Pattern.compile("^(\\d+)p$").matcher(quality.lowercase(Locale.ROOT).trim())
                    val maxDim = if (m.matches()) m.group(1)?.toIntOrNull() ?: 720 else 720
                    // Supports both landscape (height <= maxDim) and vertical Reels/Shorts/TikTok (width <= maxDim)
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

            try {
                YoutubeDL.getInstance().execute(request, jobId) { progress, etaInSeconds, line ->
                    if (cancelledJobs.contains(jobId)) return@execute
                    val text = line ?: ""
                    val matcher = speedPattern.matcher(text)
                    if (matcher.find()) {
                        lastSpeed = matcher.group(1) ?: lastSpeed
                    }

                    val clamped = progress.coerceIn(0f, 100f)
                    val stage = when {
                        text.contains("[Merger]", ignoreCase = true) ||
                            text.contains("Merging", ignoreCase = true) -> "Merging streams with FFmpeg..."
                        text.contains("[ExtractAudio]", ignoreCase = true) ||
                            text.contains("Converting", ignoreCase = true) -> "Extracting MP3 audio..."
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
            } catch (ydlErr: Exception) {
                if (cancelledJobs.contains(jobId)) {
                    throw InterruptedException("Download cancelled.")
                }
                // Direct media link fallback
                val lowerPath = try {
                    Uri.parse(cleanUrl).path?.lowercase(Locale.ROOT) ?: ""
                } catch (_: Exception) {
                    ""
                }
                if (lowerPath.endsWith(".mp4") || lowerPath.endsWith(".webm") ||
                    lowerPath.endsWith(".mov") || lowerPath.endsWith(".mp3") || lowerPath.endsWith(".m4a")
                ) {
                    downloadDirectHttp(cleanUrl, File(workDir, "$safeTitle.$targetExt"), jobId) { pct, spd ->
                        onProgress(pct * 0.94f, "Downloading direct media...", spd, "")
                    }
                } else {
                    throw ydlErr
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

            // Cleanup temp copy in app work dir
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
        conn.setRequestProperty("User-Agent", BROWSER_UA)
        conn.connectTimeout = 20_000
        conn.readTimeout = 30_000
        conn.instanceFollowRedirects = true
        conn.connect()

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
            conn.setRequestProperty("User-Agent", BROWSER_UA)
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

    private data class Tier(
        val id: String,
        val dim: Int,
        val label: String,
        val sub: String,
        val badge: String
    )
}
