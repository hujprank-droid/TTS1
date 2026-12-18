package com.example.torvideodownloader

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.trackselection.TrackSelector
import androidx.media3.transformer.DefaultAssetLoaderFactory
import androidx.media3.transformer.DefaultDecoderFactory
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import com.google.common.util.concurrent.MoreExecutors
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request as HttpRequest
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.regex.Pattern

@OptIn(UnstableApi::class)
internal class MediaDownloadManager(
    context: Context,
    private val callbackExecutor: Executor,
    private val listener: (Update) -> Unit
) {
    internal data class Request(
        val url: String,
        val title: String,
        val mimeType: String?,
        val pageUrl: String?,
        val userAgent: String,
        val routeThroughTor: Boolean,
        val torSocksPort: Int?
    )

    internal data class Update(
        val id: String,
        val title: String,
        val message: String,
        val progress: Int?,
        val finished: Boolean
    )

    private class Task(val id: String, val request: Request) {
        val cancelled = AtomicBoolean(false)
        val finished = AtomicBoolean(false)
        @Volatile var call: Call? = null
        @Volatile var transformer: Transformer? = null
        @Volatile var progressPoll: Runnable? = null
        @Volatile var temporaryFile: File? = null
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newFixedThreadPool(2)
    private val listeningExecutor = MoreExecutors.listeningDecorator(executor)
    private val ids = AtomicLong()
    private val tasks = ConcurrentHashMap<String, Task>()

    fun enqueue(request: Request): String {
        val id = "tts-download-${ids.incrementAndGet()}"
        val task = Task(id, request)
        tasks[id] = task
        publish(Update(id, request.title, "Queued", 0, false))
        executor.execute {
            if (task.cancelled.get() || task.finished.get()) return@execute
            runCatching {
                validateRequest(request)
                if (isHlsRequest(request)) {
                    downloadHls(task)
                } else {
                    downloadFile(task)
                }
            }.onFailure { error ->
                if (task.cancelled.get()) {
                    finish(task, "Cancelled", null)
                } else {
                    finish(task, error.message ?: "Download failed", null)
                }
            }
        }
        return id
    }

    fun cancel(id: String) {
        val task = tasks[id] ?: return
        if (!task.cancelled.compareAndSet(false, true)) return
        task.call?.cancel()
        mainHandler.post {
            task.transformer?.cancel()
            task.progressPoll?.let(mainHandler::removeCallbacks)
            task.temporaryFile?.delete()
            finish(task, "Cancelled", null)
        }
    }

    fun shutdown() {
        tasks.values.toList().forEach { cancel(it.id) }
        executor.shutdownNow()
    }

    private fun validateRequest(request: Request) {
        val uri = Uri.parse(request.url)
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if ((scheme != "http" && scheme != "https") || uri.host.isNullOrBlank()) {
            throw IOException("Only HTTP and HTTPS media URLs can be downloaded.")
        }
        val needsTor = request.routeThroughTor || isOnionHost(uri.host)
        if (needsTor && (request.torSocksPort == null ||
                request.torSocksPort !in 1..65535)
        ) {
            throw IOException("Tor is not ready; the media was not sent over a direct connection.")
        }
    }

    private fun isHlsRequest(request: Request): Boolean {
        val path = Uri.parse(request.url).lastPathSegment.orEmpty()
        val mime = request.mimeType.orEmpty().lowercase(Locale.ROOT)
        return path.substringAfterLast('.', "").equals("m3u8", ignoreCase = true) ||
            mime.contains("mpegurl") || mime.contains("vnd.apple.mpegurl")
    }

    private fun downloadFile(task: Task) {
        val request = task.request
        val call = createClient(request).newCall(buildHttpRequest(request, request.url))
        task.call = call
        publish(Update(task.id, request.title, "Connecting…", null, false))
        call.execute().use { response ->
            ensureSuccessful(response)
            val body = response.body ?: throw IOException("The server returned an empty response.")
            val contentType = response.header("Content-Type")?.substringBefore(';')
                ?.trim()?.lowercase(Locale.ROOT)
            if (contentType?.contains("mpegurl") == true) {
                return downloadHls(task)
            }
            val urlExtension = mediaExtension(request.url)
            if (contentType == "text/html" || contentType == "application/json") {
                throw IOException("The server returned a webpage instead of a media file.")
            }
            val detectedType = contentType ?: request.mimeType
            if (detectedType?.startsWith("audio/") != true &&
                detectedType?.startsWith("video/") != true &&
                urlExtension == null &&
                contentType != "application/octet-stream"
            ) {
                throw IOException("The response does not appear to be a supported media file.")
            }

            val mimeType = normalizedMimeType(contentType, request.mimeType, urlExtension)
            val filename = filenameFor(
                response.header("Content-Disposition"),
                response.request.url.toString(),
                mimeType,
                request.title
            )
            val temporaryFile = File.createTempFile("tts-media-", ".part", appContext.cacheDir)
            task.temporaryFile = temporaryFile
            val totalBytes = body.contentLength().takeIf { it > 0 }
            var receivedBytes = 0L
            var lastProgressUpdateAt = 0L
            body.byteStream().use { input ->
                FileOutputStream(temporaryFile).use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        if (task.cancelled.get()) throw IOException("Download cancelled.")
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        receivedBytes += read
                        val now = System.currentTimeMillis()
                        if (now - lastProgressUpdateAt >= PROGRESS_UPDATE_INTERVAL_MS ||
                            receivedBytes == totalBytes
                        ) {
                            lastProgressUpdateAt = now
                            if (totalBytes != null) {
                                val percentage = (receivedBytes * 90 / totalBytes)
                                    .toInt().coerceIn(0, 90)
                                publish(
                                    Update(
                                        task.id,
                                        request.title,
                                        "Downloading ${formatBytes(receivedBytes)} of ${formatBytes(totalBytes)}",
                                        percentage,
                                        false
                                    )
                                )
                            } else {
                                publish(
                                    Update(
                                        task.id,
                                        request.title,
                                        "Downloaded ${formatBytes(receivedBytes)}",
                                        null,
                                        false
                                    )
                                )
                            }
                        }
                    }
                    output.fd.sync()
                }
            }
            if (temporaryFile.length() == 0L) {
                throw IOException("The server returned an empty media file.")
            }
            if (task.cancelled.get()) throw IOException("Download cancelled.")
            publishFile(task, temporaryFile, filename, mimeType)
        }
    }

    private fun downloadHls(task: Task) {
        val request = task.request
        val client = createClient(request)
        publish(Update(task.id, request.title, "Checking HLS playlist…", null, false))
        val playlistUrl = inspectHlsPlaylist(task, client, request.url)
        if (task.cancelled.get()) throw IOException("Download cancelled.")

        val dataSourceFactory: DataSource.Factory = OkHttpDataSource.Factory(client)
            .setDefaultRequestProperties(defaultHeaders(request, playlistUrl))
        val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory)
        val trackSelectorFactory = TrackSelector.Factory { selectorContext ->
            val parameters = DefaultTrackSelector.ParametersBuilder(selectorContext)
                .setForceHighestSupportedBitrate(true)
                .build()
            DefaultTrackSelector(selectorContext, parameters)
        }
        val assetLoaderFactory = DefaultAssetLoaderFactory(
            appContext,
            DefaultDecoderFactory.Builder(appContext).build(),
            Clock.DEFAULT,
            mediaSourceFactory,
            DataSourceBitmapLoader(listeningExecutor, dataSourceFactory),
            trackSelectorFactory
        )
        val outputFile = File.createTempFile("tts-hls-", ".mp4", appContext.cacheDir)
        outputFile.delete()
        task.temporaryFile = outputFile
        val listener = object : Transformer.Listener {
            override fun onCompleted(
                composition: androidx.media3.transformer.Composition,
                exportResult: androidx.media3.transformer.ExportResult
            ) {
                task.progressPoll?.let(mainHandler::removeCallbacks)
                if (task.cancelled.get()) {
                    outputFile.delete()
                    finish(task, "Cancelled", null)
                    return
                }
                executor.execute {
                    try {
                        publishFile(
                            task,
                            outputFile,
                            filenameFor(null, request.url, "video/mp4", request.title),
                            "video/mp4"
                        )
                    } catch (error: Exception) {
                        finish(task, error.message ?: "Could not save the HLS video.", null)
                    }
                }
            }

            override fun onError(
                composition: androidx.media3.transformer.Composition,
                exportResult: androidx.media3.transformer.ExportResult,
                exportException: androidx.media3.transformer.ExportException
            ) {
                task.progressPoll?.let(mainHandler::removeCallbacks)
                outputFile.delete()
                val message = exportException.message
                    ?: "HLS conversion failed."
                finish(task, message, null)
            }
        }
        mainHandler.post {
            if (task.cancelled.get() || task.finished.get()) {
                outputFile.delete()
                return@post
            }
            try {
                val transformer = Transformer.Builder(appContext)
                    .setAssetLoaderFactory(assetLoaderFactory)
                    .addListener(listener)
                    .build()
                task.transformer = transformer
                val mediaItem = MediaItem.Builder()
                    .setUri(playlistUrl)
                    .setMimeType(MimeTypes.APPLICATION_M3U8)
                    .build()
                transformer.start(mediaItem, outputFile.absolutePath)
                publish(Update(task.id, request.title, "Downloading HLS video…", 0, false))
                scheduleProgress(task)
            } catch (error: Exception) {
                outputFile.delete()
                finish(task, error.message ?: "Could not start HLS download.", null)
            }
        }
    }

    private fun scheduleProgress(task: Task) {
        val poll = object : Runnable {
            override fun run() {
                if (task.finished.get() || task.cancelled.get()) return
                val transformer = task.transformer ?: return
                val holder = ProgressHolder()
                if (transformer.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                    val percentage = holder.progress.coerceIn(0, 100)
                    publish(
                        Update(task.id, task.request.title, "Downloading HLS video…", percentage, false)
                    )
                }
                mainHandler.postDelayed(this, HLS_PROGRESS_INTERVAL_MS)
            }
        }
        task.progressPoll = poll
        mainHandler.postDelayed(poll, HLS_PROGRESS_INTERVAL_MS)
    }

    private fun inspectHlsPlaylist(task: Task, client: OkHttpClient, initialUrl: String): String {
        val firstUrl = fetchPlaylist(task, client, initialUrl)
        val firstContent = firstUrl.second
        ensurePlaylist(firstContent)
        rejectEncryptedPlaylist(firstContent)
        val variants = parseVariants(firstContent, firstUrl.first)
        if (variants.isEmpty()) {
            if (firstContent.contains("#EXT-X-STREAM-INF", ignoreCase = true)) {
                throw IOException("The HLS master playlist has no usable video variants.")
            }
            ensureVodPlaylist(firstContent)
            return firstUrl.first
        }
        if (variants.size > MAX_HLS_VARIANTS) {
            throw IOException("The HLS master playlist has too many renditions to inspect safely.")
        }
        val checkedAudioUrls = mutableSetOf<String>()
        val audioGroups = variants.mapNotNull { it.audioGroup }.toSet()
        variants.forEach { variant ->
            val rendition = fetchPlaylist(task, client, variant.url)
            ensurePlaylist(rendition.second)
            rejectEncryptedPlaylist(rendition.second)
            ensureVodPlaylist(rendition.second)
        }
        findAudioPlaylists(firstContent, firstUrl.first, audioGroups).forEach { audioUrl ->
            if (checkedAudioUrls.add(audioUrl)) {
                val audioPlaylist = fetchPlaylist(task, client, audioUrl)
                ensurePlaylist(audioPlaylist.second)
                rejectEncryptedPlaylist(audioPlaylist.second)
                ensureVodPlaylist(audioPlaylist.second)
            }
        }
        return firstUrl.first
    }

    private fun fetchPlaylist(
        task: Task,
        client: OkHttpClient,
        url: String
    ): Pair<String, String> {
        if (task.cancelled.get()) throw IOException("Download cancelled.")
        val call = client.newCall(buildHttpRequest(task.request, url))
        task.call = call
        call.execute().use { response ->
            ensureSuccessful(response)
            val body = response.body ?: throw IOException("The HLS playlist was empty.")
            val content = body.byteStream().use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var totalBytes = 0
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    totalBytes += read
                    if (totalBytes > MAX_PLAYLIST_BYTES) {
                        throw IOException("The HLS playlist is too large to inspect safely.")
                    }
                    output.write(buffer, 0, read)
                }
                val bytes = output.toByteArray()
                String(bytes, StandardCharsets.UTF_8)
            }
            if (contentTypeLooksLikeHtml(response.header("Content-Type")) ||
                !content.trimStart().startsWith("#EXTM3U")
            ) {
                throw IOException("The server did not return a valid HLS playlist.")
            }
            return response.request.url.toString() to content
        }
    }

    private data class Variant(val url: String, val bandwidth: Long, val audioGroup: String?)

    private fun parseVariants(content: String, playlistUrl: String): List<Variant> {
        val lines = content.lineSequence().map(String::trim).toList()
        val variants = mutableListOf<Variant>()
        var index = 0
        while (index < lines.size) {
            val line = lines[index]
            if (line.startsWith("#EXT-X-STREAM-INF:", ignoreCase = true)) {
                val attributes = parseAttributes(line.substringAfter(':'))
                var uriIndex = index + 1
                while (uriIndex < lines.size &&
                    (lines[uriIndex].isBlank() || lines[uriIndex].startsWith("#"))
                ) {
                    uriIndex++
                }
                val uriLine = lines.getOrNull(uriIndex)
                    ?: throw IOException("The HLS master playlist contains an invalid variant.")
                val base = Uri.parse(playlistUrl)
                val variantUri = resolveUrl(base, uriLine)
                    ?: throw IOException("The HLS playlist contains an invalid variant URL.")
                val bandwidth = (attributes["AVERAGE-BANDWIDTH"] ?: attributes["BANDWIDTH"])
                    ?.toLongOrNull() ?: 0L
                val audioGroup = attributes["AUDIO"]
                if (bandwidth > 0) variants.add(Variant(variantUri, bandwidth, audioGroup))
                index = uriIndex
            }
            index++
        }
        return variants
    }

    private fun findAudioPlaylists(
        content: String,
        playlistUrl: String,
        groups: Set<String>
    ): List<String> {
        val audioUrls = mutableListOf<String>()
        for (line in content.lineSequence().map(String::trim)) {
            if (!line.startsWith("#EXT-X-MEDIA:", ignoreCase = true)) continue
            val attributes = parseAttributes(line.substringAfter(':'))
            if (attributes["TYPE"]?.equals("AUDIO", ignoreCase = true) != true ||
                attributes["GROUP-ID"]?.let { it in groups } != true
            ) continue
            val uri = attributes["URI"] ?: continue
            audioUrls.add(resolveUrl(Uri.parse(playlistUrl), uri)
                ?: throw IOException("The HLS audio playlist URL is invalid.")
            )
        }
        return audioUrls
    }

    private fun parseAttributes(value: String): Map<String, String> {
        val pattern = Pattern.compile("""([A-Z0-9-]+)=("[^"]*"|[^,]*)""", Pattern.CASE_INSENSITIVE)
        val matcher = pattern.matcher(value)
        val attributes = mutableMapOf<String, String>()
        while (matcher.find()) {
            attributes[matcher.group(1).uppercase(Locale.ROOT)] =
                matcher.group(2).trim('"')
        }
        return attributes
    }

    private fun resolveUrl(base: Uri, relativeUrl: String): String? {
        return runCatching {
            java.net.URI(base.toString()).resolve(relativeUrl).toString()
        }.getOrNull()?.takeIf {
            val scheme = Uri.parse(it).scheme?.lowercase(Locale.ROOT)
            scheme == "http" || scheme == "https"
        }
    }

    private fun rejectEncryptedPlaylist(content: String) {
        val keyPattern = Pattern.compile(
            """#EXT-X-(?:SESSION-)?KEY:([^\r\n]+)""",
            Pattern.CASE_INSENSITIVE
        )
        val matcher = keyPattern.matcher(content)
        while (matcher.find()) {
            val method = parseAttributes(matcher.group(1))["METHOD"]
            if (method == null || !method.equals("NONE", ignoreCase = true)) {
                throw IOException("Encrypted or DRM-protected HLS streams are not supported.")
            }
        }
    }

    private fun ensurePlaylist(content: String) {
        if (!content.trimStart().startsWith("#EXTM3U")) {
            throw IOException("The HLS playlist is invalid.")
        }
    }

    private fun ensureVodPlaylist(content: String) {
        if (!content.lineSequence().any { it.trim().equals("#EXT-X-ENDLIST", true) }) {
            throw IOException("Live or incomplete HLS streams cannot be downloaded.")
        }
    }

    private fun buildHttpRequest(request: Request, url: String): HttpRequest {
        val builder = HttpRequest.Builder()
            .url(url)
            .get()
            .header("User-Agent", request.userAgent)
        buildReferer(request.pageUrl, url)?.let { builder.header("Referer", it) }
        return builder.build()
    }

    private fun createClient(request: Request): OkHttpClient {
        val needsTor = request.routeThroughTor || isOnionHost(Uri.parse(request.url).host)
        if (needsTor && (request.torSocksPort == null ||
                request.torSocksPort !in 1..65535)
        ) {
            throw IOException("Tor is unavailable; refusing to connect directly.")
        }
        val builder = OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .addNetworkInterceptor { chain ->
                val outgoing = chain.request()
                if (isOnionHost(outgoing.url.host) && !needsTor) {
                    throw IOException("An .onion URL requires Tor; direct routing is blocked.")
                }
                val cookie = CookieManager.getInstance().getCookie(outgoing.url.toString())
                val requestBuilder = outgoing.newBuilder()
                if (!cookie.isNullOrBlank() && outgoing.header("Cookie") == null) {
                    requestBuilder.header("Cookie", cookie)
                }
                chain.proceed(requestBuilder.build())
            }
        if (needsTor) {
            builder.proxy(
                Proxy(
                    Proxy.Type.SOCKS,
                    InetSocketAddress("127.0.0.1", request.torSocksPort!!)
                )
            )
        }
        return builder.build()
    }

    private fun defaultHeaders(request: Request, mediaUrl: String): Map<String, String> {
        val headers = mutableMapOf("User-Agent" to request.userAgent)
        buildReferer(request.pageUrl, mediaUrl)?.let { headers["Referer"] = it }
        return headers
    }

    private fun buildReferer(pageUrl: String?, mediaUrl: String): String? {
        val page = pageUrl?.let(Uri::parse) ?: return null
        val media = Uri.parse(mediaUrl)
        val pageScheme = page.scheme?.lowercase(Locale.ROOT) ?: return null
        val mediaScheme = media.scheme?.lowercase(Locale.ROOT) ?: return null
        if (pageScheme !in HTTP_SCHEMES || mediaScheme !in HTTP_SCHEMES) return null
        if (pageScheme == "https" && mediaScheme == "http") return null
        val pageOrigin = origin(page) ?: return null
        if (pageOrigin != origin(media)) return pageOrigin
        val path = page.encodedPath?.takeIf { it.isNotEmpty() } ?: "/"
        return pageOrigin.removeSuffix("/") + path
    }

    private fun origin(uri: Uri): String? {
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        val host = uri.host ?: return null
        val port = uri.port
        val defaultPort = (scheme == "http" && port == 80) ||
            (scheme == "https" && port == 443) || port == -1
        val formattedHost = if (host.contains(':')) "[$host]" else host
        return "$scheme://${if (defaultPort) formattedHost else "$formattedHost:$port"}/"
    }

    private fun publishFile(task: Task, file: File, filename: String, mimeType: String?) {
        if (task.cancelled.get()) throw IOException("Download cancelled.")
        publish(Update(task.id, task.request.title, "Saving to Downloads…", 95, false))
        var insertedUri: Uri? = null
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
                    put(MediaStore.MediaColumns.MIME_TYPE, mimeType ?: "application/octet-stream")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                insertedUri = appContext.contentResolver.insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    values
                ) ?: throw IOException("Android could not create a Downloads entry.")
                appContext.contentResolver.openOutputStream(insertedUri, "w")?.use { output ->
                    copyWithProgress(task, file, output)
                } ?: throw IOException("Android could not open the Downloads entry.")
                if (task.cancelled.get()) throw IOException("Download cancelled.")
                val completeValues = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                appContext.contentResolver.update(insertedUri, completeValues, null, null)
            } else {
                val directory = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOWNLOADS
                )
                if (!directory.exists() && !directory.mkdirs()) {
                    throw IOException("Android could not create the Downloads directory.")
                }
                val output = uniqueLegacyFile(directory, filename)
                FileOutputStream(output).use { copyWithProgress(task, file, it) }
                if (task.cancelled.get()) {
                    output.delete()
                    throw IOException("Download cancelled.")
                }
            }
            file.delete()
            finish(task, "Saved to Downloads", 100)
        } catch (error: Exception) {
            insertedUri?.let { runCatching { appContext.contentResolver.delete(it, null, null) } }
            throw error
        }
    }

    private fun copyWithProgress(task: Task, file: File, output: java.io.OutputStream) {
        val total = file.length().coerceAtLeast(1L)
        var copied = 0L
        var lastProgressUpdateAt = 0L
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                if (task.cancelled.get()) throw IOException("Download cancelled.")
                val read = input.read(buffer)
                if (read < 0) break
                output.write(buffer, 0, read)
                copied += read
                val now = System.currentTimeMillis()
                if (now - lastProgressUpdateAt >= PROGRESS_UPDATE_INTERVAL_MS || copied == total) {
                    lastProgressUpdateAt = now
                    publish(
                        Update(
                            task.id,
                            task.request.title,
                            "Saving ${formatBytes(copied)} of ${formatBytes(total)}",
                            (95 + copied * 4 / total).toInt().coerceIn(95, 99),
                            false
                        )
                    )
                }
            }
            output.flush()
        }
    }

    private fun uniqueLegacyFile(directory: File, filename: String): File {
        var candidate = File(directory, filename)
        var suffix = 1
        while (candidate.exists()) {
            val base = filename.substringBeforeLast('.', filename)
            val extension = filename.substringAfterLast('.', "")
            candidate = File(directory, "$base ($suffix).$extension")
            suffix++
        }
        return candidate
    }

    private fun filenameFor(
        contentDisposition: String?,
        url: String,
        mimeType: String?,
        fallbackTitle: String
    ): String {
        val fromHeader = contentDisposition?.let(::filenameFromContentDisposition)
        val fromUrl = Uri.parse(url).lastPathSegment?.takeIf { it.contains('.') }
        val candidate = sanitizeFilename(fromHeader ?: fromUrl ?: fallbackTitle)
        val urlExtension = candidate.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val mimeExtension = mimeType?.let { MIME_EXTENSIONS[it] }
            ?: mimeType?.let {
                MimeTypeMap.getSingleton().getExtensionFromMimeType(it)?.lowercase(Locale.ROOT)
            }
        val extension = urlExtension.takeIf { it in MEDIA_EXTENSIONS }
            ?: mimeExtension?.takeIf { it in MEDIA_EXTENSIONS }
            ?: "bin"
        val base = candidate.substringBeforeLast('.', candidate)
            .take(80).ifBlank { "media" }
        return "TTS-${System.currentTimeMillis()}-$base.$extension"
    }

    private fun filenameFromContentDisposition(value: String): String? {
        val utf8Matcher = Pattern.compile(
            """filename\*\s*=\s*UTF-8''([^;]+)""",
            Pattern.CASE_INSENSITIVE
        ).matcher(value)
        if (utf8Matcher.find()) {
            return runCatching {
                URLDecoder.decode(utf8Matcher.group(1), StandardCharsets.UTF_8.name())
            }.getOrNull()
        }
        val matcher = Pattern.compile(
            """filename\s*=\s*"?([^";]+)"?""",
            Pattern.CASE_INSENSITIVE
        ).matcher(value)
        return if (matcher.find()) matcher.group(1).trim() else null
    }

    private fun sanitizeFilename(value: String): String =
        value.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^A-Za-z0-9._ -]"), "_")
            .trim('.', ' ')
            .take(100)

    private fun normalizedMimeType(
        responseMime: String?,
        detectedMime: String?,
        extension: String?
    ): String? {
        return sequenceOf(responseMime, detectedMime)
            .filterNotNull()
            .map { it.substringBefore(';').trim().lowercase(Locale.ROOT) }
            .firstOrNull { it.startsWith("audio/") || it.startsWith("video/") }
            ?: extension?.let { MimeTypeMap.getSingleton().getMimeTypeFromExtension(it) }
    }

    private fun mediaExtension(url: String): String? =
        Uri.parse(url).lastPathSegment?.substringAfterLast('.', "")
            ?.lowercase(Locale.ROOT)?.takeIf { it in MEDIA_EXTENSIONS }

    private fun ensureSuccessful(response: Response) {
        if (!response.isSuccessful) {
            throw IOException("Media server returned HTTP ${response.code}.")
        }
    }

    private fun contentTypeLooksLikeHtml(value: String?): Boolean =
        value?.substringBefore(';')?.trim()?.equals("text/html", ignoreCase = true) == true

    private fun isOnionHost(host: String?): Boolean =
        host?.trimEnd('.')?.lowercase(Locale.ROOT)?.endsWith(".onion") == true

    private fun formatBytes(bytes: Long): String {
        val units = arrayOf("B", "KB", "MB", "GB")
        var size = bytes.toDouble()
        var unit = 0
        while (size >= 1024 && unit < units.lastIndex) {
            size /= 1024
            unit++
        }
        return String.format(Locale.ROOT, "%.1f %s", size, units[unit])
    }

    private fun publish(update: Update) {
        callbackExecutor.execute { listener(update) }
    }

    private fun finish(task: Task, message: String, progress: Int?) {
        if (!task.finished.compareAndSet(false, true)) return
        task.progressPoll?.let(mainHandler::removeCallbacks)
        task.temporaryFile?.delete()
        tasks.remove(task.id)
        publish(Update(task.id, task.request.title, message, progress, true))
    }

    companion object {
        private const val MAX_PLAYLIST_BYTES = 2 * 1024 * 1024
        private const val MAX_HLS_VARIANTS = 32
        private const val HLS_PROGRESS_INTERVAL_MS = 500L
        private const val PROGRESS_UPDATE_INTERVAL_MS = 300L
        private val HTTP_SCHEMES = setOf("http", "https")
        private val MIME_EXTENSIONS = mapOf(
            "audio/mpeg" to "mp3",
            "audio/mp4" to "m4a",
            "audio/x-wav" to "wav",
            "audio/ogg" to "ogg",
            "audio/flac" to "flac",
            "video/mp2t" to "ts",
            "video/x-matroska" to "mkv",
            "video/quicktime" to "mov",
            "video/ogg" to "ogv",
            "video/3gpp" to "3gp"
        )
        private val MEDIA_EXTENSIONS = setOf(
            "aac", "flac", "m4a", "m4v", "mkv", "mov", "mp3", "mp4", "oga", "ogg",
            "ogv", "opus", "ts", "wav", "webm", "3gp"
        )
    }
}
