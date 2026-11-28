package com.example.videodownloader

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import com.yausername.youtubedl_android.mapper.VideoFormat
import com.yausername.youtubedl_android.mapper.VideoInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.URI
import java.util.Locale
import java.util.UUID

enum class MediaType {
    VIDEO_MP4,
    AUDIO_MP3,
    AUDIO_M4A
}

data class DownloadOption(
    val id: String,
    val label: String,
    val subtitle: String,
    val mediaType: MediaType,
    val formatSelector: String,
    val targetExtension: String,
    val resolutionBadge: String,
    val estimatedSizeBytes: Long
)

data class AnalyzedVideo(
    val originalUrl: String,
    val resolvedUrl: String,
    val title: String,
    val uploader: String,
    val durationSeconds: Int,
    val thumbnailUrl: String?,
    val platform: String,
    val options: List<DownloadOption>
)

data class SavedDownloadResult(
    val title: String,
    val fileName: String,
    val displayPath: String,
    val mimeType: String,
    val fileSizeBytes: Long,
    val contentUri: Uri?
)

object LocalVideoDownloader {

    @Volatile
    private var isInitialized = false
    private val initMutex = Mutex()

    // Strict allowlist for process IDs to prevent shell injection in youtubedl-android's destroyProcessById
    private val SAFE_PROCESS_ID_REGEX = Regex("^[A-Za-z0-9_-]{1,64}$")

    private val SUPPORTED_DOMAINS = listOf(
        "youtube.com", "youtu.be",
        "tiktok.com",
        "instagram.com",
        "facebook.com", "fb.watch",
        "twitter.com", "x.com",
        "vimeo.com",
        "dailymotion.com",
        "twitch.tv",
        "streamable.com"
    )

    suspend fun ensureInitialized(context: Context): Result<Unit> = withContext(Dispatchers.IO) {
        if (isInitialized) return@withContext Result.success(Unit)
        initMutex.withLock {
            if (isInitialized) return@withContext Result.success(Unit)
            runCatching {
                val appContext = context.applicationContext
                YoutubeDL.getInstance().init(appContext)
                FFmpeg.getInstance().init(appContext)
                cleanupStaleTempDirs(appContext)
                isInitialized = true
            }
        }
    }

    private fun cleanupStaleTempDirs(context: Context) {
        runCatching {
            context.cacheDir.listFiles()
                ?.filter { it.isDirectory && it.name.startsWith("ytdlp_dl_") }
                ?.forEach { it.deleteRecursively() }
        }
    }

    suspend fun updateYtDlpEngine(context: Context): Result<String> = withContext(Dispatchers.IO) {
        ensureInitialized(context).onFailure { return@withContext Result.failure(it) }
        runCatching {
            val status = YoutubeDL.getInstance().updateYoutubeDL(
                context.applicationContext,
                YoutubeDL.UpdateChannel._STABLE
            )
            when (status) {
                YoutubeDL.UpdateStatus.DONE -> "yt-dlp engine updated to the latest version."
                YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> "yt-dlp engine is already up to date."
                else -> "Update status: ${status?.name ?: "Completed"}"
            }
        }
    }

    /**
     * Extracts the first valid URL from shared text (e.g. when sharing from TikTok or YouTube).
     */
    fun extractUrlFromText(input: String): String {
        val trimmed = input.trim()
        val urlRegex = Regex("""https?://[^\s"<>]+""", RegexOption.IGNORE_CASE)
        val matched = urlRegex.find(trimmed)?.value?.trimEnd('.', ',', ';', ')') ?: trimmed
        return if (matched.startsWith("http://", ignoreCase = true)) {
            "https://" + matched.substring(7)
        } else {
            matched
        }
    }

    fun validateVideoUrl(rawInput: String): List<String> {
        val errors = mutableListOf<String>()
        val url = extractUrlFromText(rawInput)

        if (url.isBlank()) {
            errors.add("A video URL is required.")
            return errors
        }

        if (url.startsWith("-")) {
            errors.add("Invalid URL.")
            return errors
        }

        val parsedUri = try {
            URI(url)
        } catch (_: Exception) {
            errors.add("The URL format is invalid.")
            return errors
        }

        if (parsedUri.userInfo != null) {
            errors.add("URLs with embedded credentials are not allowed.")
            return errors
        }

        val scheme = parsedUri.scheme?.lowercase(Locale.ROOT) ?: ""
        if (scheme != "http" && scheme != "https") {
            errors.add("The URL must start with https:// or http://")
            return errors
        }

        val host = parsedUri.host?.lowercase(Locale.ROOT)?.removePrefix("www.") ?: ""
        if (host.isBlank()) {
            errors.add("The URL does not contain a valid domain.")
            return errors
        }

        val isSupportedHost = SUPPORTED_DOMAINS.any { domain ->
            host == domain || host.endsWith(".$domain")
        }
        if (!isSupportedHost) {
            errors.add("Unsupported platform ($host). Try YouTube, TikTok, Instagram, Facebook, X/Twitter, Vimeo, etc.")
        }

        val fullLower = url.lowercase(Locale.ROOT)
        if (fullLower.contains("/playlist?") || (fullLower.contains("list=") && !fullLower.contains("v="))) {
            errors.add("Full playlists are not supported. Please use a single video link.")
        }

        return errors
    }

    fun detectPlatform(url: String): String {
        val host = runCatching {
            URI(url).host?.lowercase(Locale.ROOT)?.removePrefix("www.") ?: ""
        }.getOrDefault(url.lowercase(Locale.ROOT))

        return when {
            host.contains("youtube.com") || host.contains("youtu.be") -> "YouTube"
            host.contains("tiktok.com") -> "TikTok"
            host.contains("instagram.com") -> "Instagram"
            host.contains("facebook.com") || host.contains("fb.watch") -> "Facebook"
            host.contains("twitter.com") || host.contains("x.com") -> "X / Twitter"
            host.contains("vimeo.com") -> "Vimeo"
            host.contains("twitch.tv") -> "Twitch"
            else -> "Web Video"
        }
    }

    /**
     * Applies common options and platform-specific bypass profiles so videos with
     * "Sensitive Content" warnings or interstitial confirmation gates succeed automatically
     * without requiring the user to tap multiple times.
     */
    private fun applyResilientExtractorOptions(
        request: YoutubeDLRequest,
        platform: String,
        attemptIndex: Int
    ) {
        request.addOption("--no-playlist")
        request.addOption("--no-warnings")
        request.addOption("--ignore-errors")
        request.addOption("--age-limit", "99")
        request.addOption("--extractor-retries", "5")
        request.addOption("--retries", "5")
        request.addOption("--fragment-retries", "5")
        request.addOption("--socket-timeout", "20")

        when (platform) {
            "TikTok" -> {
                when (attemptIndex) {
                    1 -> request.addOption(
                        "--extractor-args",
                        "tiktok:api_hostname=api22-normal-c-useast2a.tiktokv.com"
                    )
                    2 -> request.addOption(
                        "--extractor-args",
                        "tiktok:api_hostname=api16-normal-c-useast1a.tiktokv.com"
                    )
                }
            }
            "YouTube" -> {
                when (attemptIndex) {
                    1 -> request.addOption(
                        "--extractor-args",
                        "youtube:player_client=tv_embedded,web_embedded,mweb,web;player_skip=configs"
                    )
                    2 -> request.addOption(
                        "--extractor-args",
                        "youtube:player_client=android_vr,tv,mweb,web"
                    )
                }
            }
        }
    }

    suspend fun analyzeVideo(
        context: Context,
        rawInput: String,
        onStatusUpdate: ((String) -> Unit)? = null
    ): Result<AnalyzedVideo> = withContext(Dispatchers.IO) {
        val cleanUrl = extractUrlFromText(rawInput)
        val validationErrors = validateVideoUrl(cleanUrl)
        if (validationErrors.isNotEmpty()) {
            return@withContext Result.failure(IllegalArgumentException(validationErrors.joinToString("\n")))
        }

        ensureInitialized(context).onFailure { return@withContext Result.failure(it) }

        val platform = detectPlatform(cleanUrl)
        var lastError: Throwable? = null

        for (attempt in 0..2) {
            if (attempt > 0) {
                onStatusUpdate?.invoke("Bypassing content warning / retrying (${attempt + 1}/3)...")
                delay(400L * attempt)
            }

            val attemptResult = runCatching {
                val request = YoutubeDLRequest(cleanUrl).apply {
                    applyResilientExtractorOptions(this, platform, attempt)
                }

                val info: VideoInfo = YoutubeDL.getInstance().getInfo(request)
                val title = info.title?.takeIf { it.isNotBlank() } ?: "Untitled video"
                val uploader = info.uploader?.takeIf { it.isNotBlank() }
                    ?: info.extractorKey?.takeIf { it.isNotBlank() }
                    ?: platform
                val duration = info.duration
                val thumbnail = info.thumbnail?.let { thumb ->
                    if (thumb.startsWith("http://", ignoreCase = true)) {
                        "https://" + thumb.substring(7)
                    } else {
                        thumb
                    }
                }
                val resolvedUrl = info.webpageUrl
                    ?.takeIf { it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true) }
                    ?.takeIf { validateVideoUrl(it).isEmpty() }
                    ?: cleanUrl

                val options = buildDownloadOptions(info, platform)

                AnalyzedVideo(
                    originalUrl = cleanUrl,
                    resolvedUrl = resolvedUrl,
                    title = title,
                    uploader = uploader,
                    durationSeconds = duration,
                    thumbnailUrl = thumbnail,
                    platform = platform,
                    options = options
                )
            }

            if (attemptResult.isSuccess) {
                return@withContext attemptResult
            }

            val error = attemptResult.exceptionOrNull()
            if (error is CancellationException || error is YoutubeDL.CanceledException || error is InterruptedException) {
                return@withContext Result.failure(error)
            }
            lastError = error
        }

        Result.failure(
            lastError ?: IllegalStateException("Could not analyze the video link. Please verify the URL or update yt-dlp.")
        )
    }

    private fun buildDownloadOptions(info: VideoInfo, platform: String): List<DownloadOption> {
        val formats = info.formats.orEmpty()
        val options = mutableListOf<DownloadOption>()

        val bestAudioSize = formats
            .filter { isAudioOnly(it) }
            .maxOfOrNull { getFormatFileSize(it) } ?: 0L

        val videoFormats = formats.filter { isVideoFormat(it) && (it.height > 0 || it.width > 0) }

        data class ResolutionGroup(
            val displayRes: Int,
            val maxHeight: Int,
            val bestFormat: VideoFormat,
            val hasEmbeddedAudio: Boolean,
            val estimatedBytes: Long
        )

        val groupedByRes = videoFormats
            .groupBy { format ->
                if (format.width > 0 && format.height > 0) {
                    minOf(format.width, format.height)
                } else {
                    maxOf(format.height, format.width)
                }
            }
            .filterKeys { it >= 144 }
            .map { (displayRes, groupFormats) ->
                val sorted = groupFormats.sortedWith(
                    compareByDescending<VideoFormat> { isH264(it) }
                        .thenByDescending { it.ext == "mp4" }
                        .thenByDescending { hasAudio(it) }
                        .thenByDescending { getFormatFileSize(it) }
                        .thenByDescending { it.tbr ?: 0 }
                )
                val chosen = sorted.first()
                val maxHeightForTier = groupFormats.maxOf { it.height }.takeIf { it > 0 } ?: displayRes
                val chosenSize = getFormatFileSize(chosen)
                val embeddedAudio = hasAudio(chosen)
                val totalEst = when {
                    chosenSize > 0L && !embeddedAudio -> chosenSize + bestAudioSize
                    chosenSize > 0L -> chosenSize
                    else -> 0L
                }
                ResolutionGroup(
                    displayRes = displayRes,
                    maxHeight = maxHeightForTier,
                    bestFormat = chosen,
                    hasEmbeddedAudio = embeddedAudio,
                    estimatedBytes = totalEst
                )
            }
            .sortedByDescending { it.displayRes }

        if (groupedByRes.isNotEmpty()) {
            groupedByRes.forEachIndexed { index, group ->
                val qualityTag = when {
                    group.displayRes >= 2160 -> "4K Ultra HD"
                    group.displayRes >= 1440 -> "2K QHD"
                    group.displayRes >= 1080 -> "Full HD"
                    group.displayRes >= 720 -> "HD"
                    group.displayRes >= 480 -> "Medium Quality"
                    else -> "Light Quality"
                }
                val recommendedSuffix = if (index == 0) " • Best quality" else ""
                val sizeText = if (group.estimatedBytes > 0L) {
                    "~${formatBytes(group.estimatedBytes)}"
                } else {
                    "Variable size"
                }
                val mergeInfo = if (group.hasEmbeddedAudio) {
                    "Direct MP4 download"
                } else {
                    "Video + Audio merged with FFmpeg"
                }

                val h = group.maxHeight
                val selector = if (group.hasEmbeddedAudio) {
                    "best[height<=$h][ext=mp4]/bv*[height<=$h][ext=mp4]+ba[ext=m4a]/bv*[height<=$h]+ba/best[height<=$h]/best"
                } else {
                    "bv*[height<=$h][vcodec^=avc1]+ba[ext=m4a]/bv*[height<=$h][ext=mp4]+ba[ext=m4a]/bv*[height<=$h]+ba/best[height<=$h]/best"
                }

                options.add(
                    DownloadOption(
                        id = "video_${group.displayRes}p",
                        label = "Video ${group.displayRes}p ($qualityTag)",
                        subtitle = "$sizeText • $mergeInfo$recommendedSuffix",
                        mediaType = MediaType.VIDEO_MP4,
                        formatSelector = selector,
                        targetExtension = "mp4",
                        resolutionBadge = "${group.displayRes}p",
                        estimatedSizeBytes = group.estimatedBytes
                    )
                )
            }
        } else {
            options.add(
                DownloadOption(
                    id = "video_best",
                    label = "High Quality Video (MP4)",
                    subtitle = "Best available quality on $platform",
                    mediaType = MediaType.VIDEO_MP4,
                    formatSelector = "bv*[ext=mp4]+ba[ext=m4a]/bv*+ba/best",
                    targetExtension = "mp4",
                    resolutionBadge = "MAX",
                    estimatedSizeBytes = 0L
                )
            )
            options.add(
                DownloadOption(
                    id = "video_720",
                    label = "Medium Quality Video 720p (MP4)",
                    subtitle = "Balanced quality and storage space",
                    mediaType = MediaType.VIDEO_MP4,
                    formatSelector = "bv*[height<=720]+ba/best[height<=720]/best",
                    targetExtension = "mp4",
                    resolutionBadge = "720p",
                    estimatedSizeBytes = 0L
                )
            )
            options.add(
                DownloadOption(
                    id = "video_480",
                    label = "Low Quality Video 480p (MP4)",
                    subtitle = "Fast and lightweight download",
                    mediaType = MediaType.VIDEO_MP4,
                    formatSelector = "bv*[height<=480]+ba/best[height<=480]/worst",
                    targetExtension = "mp4",
                    resolutionBadge = "480p",
                    estimatedSizeBytes = 0L
                )
            )
        }

        val audioSizeText = if (bestAudioSize > 0L) "~${formatBytes(bestAudioSize)} • " else ""
        options.add(
            DownloadOption(
                id = "audio_mp3_320",
                label = "Audio Only MP3 (320 kbps)",
                subtitle = "${audioSizeText}Extracted and converted to MP3 with FFmpeg",
                mediaType = MediaType.AUDIO_MP3,
                formatSelector = "bestaudio/best",
                targetExtension = "mp3",
                resolutionBadge = "MP3",
                estimatedSizeBytes = bestAudioSize
            )
        )

        options.add(
            DownloadOption(
                id = "audio_m4a_fast",
                label = "Audio Only M4A (Fast)",
                subtitle = "${audioSizeText}Original audio track without re-encoding",
                mediaType = MediaType.AUDIO_M4A,
                formatSelector = "bestaudio[ext=m4a]/bestaudio/best",
                targetExtension = "m4a",
                resolutionBadge = "M4A",
                estimatedSizeBytes = bestAudioSize
            )
        )

        return options
    }

    suspend fun downloadAndSaveToDownloads(
        context: Context,
        analyzedVideo: AnalyzedVideo,
        option: DownloadOption,
        processId: String,
        onProgress: (progressPercent: Float, statusText: String) -> Unit
    ): Result<SavedDownloadResult> = withContext(Dispatchers.IO) {
        require(SAFE_PROCESS_ID_REGEX.matches(processId)) { "Invalid process identifier." }
        ensureInitialized(context).onFailure { return@withContext Result.failure(it) }

        val tempDir = File(context.cacheDir, "ytdlp_dl_${UUID.randomUUID()}")
        if (!tempDir.exists()) {
            tempDir.mkdirs()
        }

        try {
            val cleanTitle = sanitizeFileName(analyzedVideo.title)
                .takeIf { it.isNotBlank() } ?: "video_${System.currentTimeMillis()}"
            val qualitySuffix = option.resolutionBadge.lowercase(Locale.ROOT)
            val baseFileName = "${cleanTitle}_${qualitySuffix}"

            val outTemplate = File(tempDir, "output_media.%(ext)s").absolutePath

            fun configureDownloadFormat(req: YoutubeDLRequest) {
                req.addOption("-o", outTemplate)
                req.addOption("--newline")
                when (option.mediaType) {
                    MediaType.VIDEO_MP4 -> {
                        req.addOption("-f", option.formatSelector)
                        req.addOption("--merge-output-format", "mp4")
                    }
                    MediaType.AUDIO_MP3 -> {
                        req.addOption("-f", option.formatSelector)
                        req.addOption("-x")
                        req.addOption("--audio-format", "mp3")
                        req.addOption("--audio-quality", "320K")
                    }
                    MediaType.AUDIO_M4A -> {
                        req.addOption("-f", option.formatSelector)
                        req.addOption("-x")
                        req.addOption("--audio-format", "m4a")
                    }
                }
            }

            val progressCallback: (Float, Long, String) -> Unit = { progress, etaInSeconds, line ->
                val safeProgress = progress.coerceIn(0f, 100f)
                val statusMsg = when {
                    line.contains("[Merger]", ignoreCase = true) ||
                        line.contains("Merging", ignoreCase = true) ->
                        "Merging video and audio with FFmpeg..."
                    line.contains("[ExtractAudio]", ignoreCase = true) ->
                        "Converting audio with FFmpeg..."
                    etaInSeconds > 0 ->
                        "Downloading (${safeProgress.toInt()}%) • ~${etaInSeconds}s left"
                    safeProgress > 0f ->
                        "Downloading (${safeProgress.toInt()}%)..."
                    else ->
                        "Processing media stream..."
                }
                onProgress(safeProgress, statusMsg)
            }

            fun findDownloadedMediaFile(): File? {
                return tempDir.listFiles()
                    ?.filter {
                        it.isFile &&
                            !it.name.endsWith(".json") &&
                            !it.name.endsWith(".part") &&
                            !it.name.endsWith(".ytdl") &&
                            !it.name.endsWith(".temp")
                    }
                    ?.maxByOrNull { it.length() }
                    ?.takeIf { it.length() > 0L }
            }

            onProgress(0f, "Starting local download with yt-dlp...")

            var downloadedFile: File? = null
            var lastError: Throwable? = null
            val targetUrl = analyzedVideo.resolvedUrl.ifBlank { analyzedVideo.originalUrl }

            for (attempt in 0..2) {
                if (attempt > 0) {
                    onProgress(0f, "Bypassing content warning / retrying (${attempt + 1}/3)...")
                    delay(450L * attempt)
                }

                // Clean partial files before retrying
                tempDir.listFiles()
                    ?.filter { it.isFile }
                    ?.forEach { runCatching { it.delete() } }

                val attemptRes = runCatching {
                    val request = YoutubeDLRequest(targetUrl).apply {
                        applyResilientExtractorOptions(this, analyzedVideo.platform, attempt)
                        configureDownloadFormat(this)
                    }
                    try {
                        YoutubeDL.getInstance().execute(request, processId, progressCallback)
                    } catch (execErr: Exception) {
                        if (execErr is CancellationException ||
                            execErr is YoutubeDL.CanceledException ||
                            execErr is InterruptedException
                        ) {
                            throw execErr
                        }
                        // If yt-dlp exited with a non-zero warning code but the media file was already written, accept it
                        findDownloadedMediaFile() ?: throw execErr
                    }
                    findDownloadedMediaFile()
                        ?: throw IllegalStateException("Downloaded media file was not found in temporary cache.")
                }

                if (attemptRes.isSuccess) {
                    downloadedFile = attemptRes.getOrThrow()
                    break
                }

                val err = attemptRes.exceptionOrNull()
                if (err is CancellationException || err is YoutubeDL.CanceledException || err is InterruptedException) {
                    throw err
                }
                lastError = err
            }

            val finalMediaFile = downloadedFile
                ?: throw (lastError ?: IllegalStateException("Failed to download media file."))

            onProgress(99f, "Saving file to phone's Downloads folder...")

            val finalExtension = finalMediaFile.extension.ifBlank { option.targetExtension }
            val finalFileName = "$baseFileName.$finalExtension"
            val mimeType = when (finalExtension.lowercase(Locale.ROOT)) {
                "mp3" -> "audio/mpeg"
                "m4a" -> "audio/mp4"
                "webm" -> "video/webm"
                "mkv" -> "video/x-matroska"
                else -> "video/mp4"
            }

            val savedUri = saveFileToPublicDownloads(
                context = context.applicationContext,
                sourceFile = finalMediaFile,
                fileName = finalFileName,
                mimeType = mimeType
            )

            val fileSize = finalMediaFile.length()
            onProgress(100f, "Saved to Downloads/$finalFileName!")

            Result.success(
                SavedDownloadResult(
                    title = analyzedVideo.title,
                    fileName = finalFileName,
                    displayPath = "Downloads/$finalFileName",
                    mimeType = mimeType,
                    fileSizeBytes = fileSize,
                    contentUri = savedUri
                )
            )
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            runCatching { tempDir.deleteRecursively() }
        }
    }

    fun cancelDownload(processId: String) {
        if (!SAFE_PROCESS_ID_REGEX.matches(processId)) return
        runCatching {
            YoutubeDL.getInstance().destroyProcessById(processId)
        }
    }

    private fun saveFileToPublicDownloads(
        context: Context,
        sourceFile: File,
        fileName: String,
        mimeType: String
    ): Uri? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val contentValues = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.SIZE, sourceFile.length())
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }

            val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val itemUri = resolver.insert(collection, contentValues)
                ?: throw IllegalStateException("Could not create entry in Downloads folder.")

            try {
                resolver.openOutputStream(itemUri)?.use { outputStream ->
                    FileInputStream(sourceFile).use { inputStream ->
                        inputStream.copyTo(outputStream, bufferSize = 64 * 1024)
                    }
                } ?: throw IllegalStateException("Could not open output stream for Downloads folder.")

                val publishValues = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                resolver.update(itemUri, publishValues, null, null)
                itemUri
            } catch (e: Exception) {
                runCatching { resolver.delete(itemUri, null, null) }
                throw e
            }
        } else {
            @Suppress("DEPRECATION")
            val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (!downloadsDir.exists()) {
                downloadsDir.mkdirs()
            }
            val safeName = sanitizeFileName(fileName.substringBeforeLast('.'))
                .ifBlank { "video" } + "." + fileName.substringAfterLast('.', "mp4")
            var targetFile = File(downloadsDir, safeName)
            val canonicalDownloads = downloadsDir.canonicalPath
            if (!targetFile.canonicalPath.startsWith(canonicalDownloads)) {
                throw SecurityException("Invalid target path outside Downloads directory.")
            }
            if (targetFile.exists()) {
                val nameWithoutExt = targetFile.nameWithoutExtension
                val ext = targetFile.extension
                targetFile = File(downloadsDir, "${nameWithoutExt}_${System.currentTimeMillis()}.$ext")
            }

            FileInputStream(sourceFile).use { input ->
                FileOutputStream(targetFile).use { output ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                }
            }

            MediaScannerConnection.scanFile(
                context,
                arrayOf(targetFile.absolutePath),
                arrayOf(mimeType),
                null
            )
            null
        }
    }

    private fun isVideoFormat(format: VideoFormat): Boolean {
        val vcodec = format.vcodec?.lowercase(Locale.ROOT) ?: ""
        return vcodec.isNotBlank() && vcodec != "none"
    }

    private fun isH264(format: VideoFormat): Boolean {
        val vcodec = format.vcodec?.lowercase(Locale.ROOT) ?: ""
        return vcodec.startsWith("avc1") || vcodec.contains("h264")
    }

    private fun hasAudio(format: VideoFormat): Boolean {
        val acodec = format.acodec?.lowercase(Locale.ROOT) ?: ""
        return acodec.isNotBlank() && acodec != "none"
    }

    private fun isAudioOnly(format: VideoFormat): Boolean {
        return !isVideoFormat(format) && hasAudio(format)
    }

    private fun getFormatFileSize(format: VideoFormat): Long {
        return when {
            format.fileSize > 0L -> format.fileSize
            format.fileSizeApproximate > 0L -> format.fileSizeApproximate
            else -> 0L
        }
    }

    private fun sanitizeFileName(raw: String): String {
        return raw
            .replace(Regex("""[\\/*?:"<>|%\p{Cntrl}]"""), "")
            .replace("..", "")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .trimStart('.')
            .take(85)
    }

    fun formatBytes(bytes: Long): String {
        if (bytes <= 0L) return ""
        val mb = bytes.toDouble() / (1024.0 * 1024.0)
        return if (mb >= 1.0) {
            String.format(Locale.US, "%.1f MB", mb)
        } else {
            val kb = bytes.toDouble() / 1024.0
            String.format(Locale.US, "%.0f KB", kb)
        }
    }

    fun formatDuration(seconds: Int): String {
        if (seconds <= 0) return ""
        val hrs = seconds / 3600
        val mins = (seconds % 3600) / 60
        val secs = seconds % 60
        return if (hrs > 0) {
            String.format(Locale.US, "%d:%02d:%02d", hrs, mins, secs)
        } else {
            String.format(Locale.US, "%02d:%02d", mins, secs)
        }
    }
}
