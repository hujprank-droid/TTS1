package com.example.torvideodownloader

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.*
import org.json.JSONArray
import org.json.JSONException
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private data class PendingDownload(
        val url: String,
        val filename: String,
        val mimeType: String?,
        val title: String
    )

    private lateinit var urlInput: EditText
    private lateinit var status: TextView
    private lateinit var results: LinearLayout
    private lateinit var webView: WebView
    private lateinit var contentRoot: FrameLayout
    private lateinit var mainContent: LinearLayout
    private lateinit var backButton: Button
    private lateinit var forwardButton: Button
    private lateinit var reloadButton: Button
    private lateinit var thirdPartyCookieToggle: Switch
    private val sources = linkedSetOf<String>()
    private val sourceMimeTypes = mutableMapOf<String, String>()
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var previousSystemUiVisibility = 0
    private var previousStatusBarsVisible = true
    private var previousNavigationBarsVisible = true
    private var previousSystemBarsBehavior = 0
    private var previousRequestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    private var pageGeneration = 0L
    private var currentMainFrameUrl: String? = null
    private var pageLoadError: String? = null
    private var pendingDownload: PendingDownload? = null
    private val confirmedInsecureOrigins = mutableSetOf<String>()
    private var allowThirdPartyCookies = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(17, 17, 24)
        window.navigationBarColor = Color.rgb(17, 17, 24)
        allowThirdPartyCookies =
            getPreferences(MODE_PRIVATE).getBoolean(THIRD_PARTY_COOKIES_KEY, false)

        contentRoot = FrameLayout(this)
        mainContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(18, 12, 18, 8)
            setBackgroundColor(Color.rgb(17, 17, 24))
        }
        fun makeText(value: String, size: Float) = TextView(this).apply {
            text = value
            textSize = size
            setTextColor(Color.WHITE)
        }
        fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

        mainContent.addView(makeText("TTS", 21f))
        mainContent.addView(makeText("Browse webpages and inspect accessible media.", 13f))

        val navigation = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        backButton = Button(this).apply {
            text = "Back"
            setOnClickListener {
                if (webView.canGoBack()) webView.goBack()
            }
        }
        forwardButton = Button(this).apply {
            text = "Forward"
            setOnClickListener {
                if (webView.canGoForward()) webView.goForward()
            }
        }
        reloadButton = Button(this).apply {
            text = "Reload"
            setOnClickListener {
                if (webView.url != null) webView.reload() else loadPage()
            }
        }
        navigation.addView(backButton)
        navigation.addView(forwardButton)
        navigation.addView(reloadButton)
        mainContent.addView(navigation)
        thirdPartyCookieToggle = Switch(this).apply {
            text = "Allow third-party cookies"
            isChecked = allowThirdPartyCookies
            setOnCheckedChangeListener { _, isChecked ->
                allowThirdPartyCookies = isChecked
                CookieManager.getInstance().setAcceptThirdPartyCookies(webView, isChecked)
                getPreferences(MODE_PRIVATE).edit()
                    .putBoolean(THIRD_PARTY_COOKIES_KEY, isChecked)
                    .apply()
                status.text = if (isChecked) {
                    "Third-party cookies enabled for website compatibility."
                } else {
                    "Third-party cookies blocked."
                }
            }
        }
        mainContent.addView(thirdPartyCookieToggle)

        urlInput = EditText(this).apply {
            hint = "Enter website URL"
            setHintTextColor(Color.LTGRAY)
            setTextColor(Color.WHITE)
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_GO
            setOnEditorActionListener { _, actionId, event ->
                val enterPressed = event?.keyCode == KeyEvent.KEYCODE_ENTER &&
                    event.action == KeyEvent.ACTION_DOWN
                if (actionId == EditorInfo.IME_ACTION_GO || enterPressed) {
                    loadPage()
                    true
                } else {
                    false
                }
            }
        }
        mainContent.addView(urlInput)
        mainContent.addView(Button(this).apply {
            text = "Load webpage & detect media"
            setOnClickListener { loadPage() }
        })
        mainContent.addView(Button(this).apply {
            text = "Inspect current page media"
            setOnClickListener {
                if (webView.url == null) {
                    status.text = "Load a webpage before inspecting media."
                } else {
                    inspectPage()
                }
            }
        })
        status = makeText("Ready.", 13f)
        mainContent.addView(status)

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            val cookieManager = CookieManager.getInstance()
            cookieManager.setAcceptCookie(true)
            cookieManager.setAcceptThirdPartyCookies(this, allowThirdPartyCookies)
            webChromeClient = object : WebChromeClient() {
                override fun onShowCustomView(
                    view: View,
                    callback: WebChromeClient.CustomViewCallback
                ) {
                    if (customView != null) {
                        callback.onCustomViewHidden()
                        return
                    }
                    customView = view
                    customViewCallback = callback
                    captureSystemUiState()
                    previousRequestedOrientation = requestedOrientation
                    mainContent.visibility = View.GONE
                    contentRoot.addView(
                        view,
                        FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    )
                    requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    applyFullscreenSystemUi()
                }

                @Deprecated("Deprecated in Android")
                override fun onShowCustomView(
                    view: View,
                    requestedOrientation: Int,
                    callback: WebChromeClient.CustomViewCallback
                ) {
                    onShowCustomView(view, callback)
                }

                override fun onHideCustomView() {
                    hideCustomView()
                }
            }
            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    pageLoadError = null
                    resetMediaForNavigation(url)
                    url?.let { urlInput.setText(it) }
                    status.text = "Loading webpage…"
                    updateNavigationButtons()
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    if (url != null && url != webView.url) return
                    url?.let {
                        currentMainFrameUrl = it
                        urlInput.setText(it)
                    }
                    updateNavigationButtons()
                    val loadError = pageLoadError
                    if (loadError == null) {
                        status.text = "Page loaded. Inspecting media…"
                        inspectPage()
                    } else {
                        status.text = loadError
                    }
                }

                override fun doUpdateVisitedHistory(
                    view: WebView?,
                    url: String?,
                    isReload: Boolean
                ) {
                    if (url == null) return
                    urlInput.setText(url)
                    if (url != currentMainFrameUrl) {
                        resetMediaForNavigation(url)
                        pageLoadError = null
                        val generation = pageGeneration
                        webView.postDelayed({
                            if (generation == pageGeneration &&
                                webView.url == url &&
                                pageLoadError == null
                            ) {
                                inspectPage()
                            }
                        }, SPA_INSPECTION_DELAY_MS)
                    }
                    updateNavigationButtons()
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest
                ): Boolean {
                    val uri = request.url
                    val scheme = uri.scheme?.lowercase(Locale.ROOT)
                    if (scheme == "http" || scheme == "https") {
                        if (scheme == "http" && !isInsecureOriginConfirmed(uri)) {
                            if (request.isForMainFrame) {
                                confirmInsecureNavigation(uri.toString()) {
                                    view?.loadUrl(uri.toString())
                                }
                            }
                            return true
                        }
                        return false
                    }
                    if (!request.isForMainFrame) return true
                    return openExternalUri(uri)
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    if (request == null || !request.isForMainFrame ||
                        !isCurrentRequest(request.url)
                    ) return
                    pageLoadError = "Page failed to load: ${error?.description ?: "network error"}"
                    status.text = pageLoadError
                }

                override fun onReceivedHttpError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    errorResponse: WebResourceResponse?
                ) {
                    if (request == null || !request.isForMainFrame ||
                        !isCurrentRequest(request.url)
                    ) return
                    val code = errorResponse?.statusCode ?: return
                    if (code >= 400) {
                        pageLoadError = "Page returned HTTP $code."
                        status.text = pageLoadError
                    }
                }

                override fun onReceivedSslError(
                    view: WebView?,
                    handler: SslErrorHandler?,
                    error: android.net.http.SslError?
                ) {
                    val failedUrl = error?.url?.let(Uri::parse)
                    if (failedUrl != null && !isCurrentRequest(failedUrl)) {
                        handler?.cancel()
                        return
                    }
                    pageLoadError = "Secure connection failed. Check the website certificate."
                    status.text = pageLoadError
                    handler?.cancel()
                }
            }
        }
        mainContent.addView(webView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            0,
            1f
        ))

        mainContent.addView(makeText("Detected media sources", 17f))
        results = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        mainContent.addView(
            ScrollView(this).apply { addView(results) },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(140)
            )
        )
        contentRoot.addView(
            mainContent,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        setContentView(contentRoot)

        val restoredState = savedInstanceState?.let { webView.restoreState(it) }
        if (restoredState != null) {
            webView.url?.let {
                currentMainFrameUrl = it
                urlInput.setText(it)
            }
            status.text = "Restored webpage."
            updateNavigationButtons()
            webView.post { inspectPage() }
        } else {
            updateNavigationButtons()
        }
    }

    private fun loadPage() {
        val url = urlInput.text.toString().trim()
        val uri = Uri.parse(url)
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if ((scheme != "http" && scheme != "https") || uri.host.isNullOrBlank()) {
            status.text = "Enter a valid webpage URL beginning with http:// or https://."
            return
        }
        if (scheme == "http" && !isInsecureOriginConfirmed(uri)) {
            confirmInsecureNavigation(url) { navigateTo(url) }
            return
        }
        navigateTo(url)
    }

    private fun navigateTo(url: String) {
        pageLoadError = null
        resetMediaForNavigation(null)
        status.text = "Loading webpage…"
        webView.loadUrl(url)
    }

    private fun confirmInsecureNavigation(url: String, onContinue: () -> Unit) {
        if (isFinishing || isDestroyed) return
        val uri = Uri.parse(url)
        val host = uri.host ?: url
        AlertDialog.Builder(this)
            .setTitle("Insecure HTTP connection")
            .setMessage(
                "$host does not use HTTPS. Information may be visible to others on the network."
            )
            .setNegativeButton("Cancel") { _, _ ->
                status.text = "HTTP navigation cancelled."
            }
            .setPositiveButton("Continue") { _, _ ->
                originOf(uri)?.let { confirmedInsecureOrigins.add(it) }
                onContinue()
            }
            .show()
    }

    private fun openExternalUri(uri: Uri): Boolean {
        val intent = when (uri.scheme?.lowercase(Locale.ROOT)) {
            "mailto" -> Intent(Intent.ACTION_SENDTO, uri)
            "tel" -> Intent(Intent.ACTION_DIAL, uri)
            "sms", "smsto" -> Intent(Intent.ACTION_SENDTO, uri)
            "geo" -> Intent(Intent.ACTION_VIEW, uri)
            else -> {
                status.text = "This link type is not supported."
                return true
            }
        }
        return try {
            startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            status.text = "No app is available to open this link."
            true
        } catch (_: SecurityException) {
            status.text = "Android blocked opening this link."
            true
        }
    }

    private fun isCurrentRequest(uri: Uri): Boolean {
        val requestUrl = uri.toString()
        return requestUrl == webView.url || requestUrl == currentMainFrameUrl
    }

    private fun isInsecureOriginConfirmed(uri: Uri): Boolean =
        originOf(uri)?.let { it in confirmedInsecureOrigins } == true

    private fun resetMediaForNavigation(url: String?) {
        pageGeneration += 1
        currentMainFrameUrl = url
        sources.clear()
        sourceMimeTypes.clear()
        results.removeAllViews()
    }

    private fun updateNavigationButtons() {
        backButton.isEnabled = webView.canGoBack()
        forwardButton.isEnabled = webView.canGoForward()
        reloadButton.isEnabled = webView.url != null
    }

    private fun captureSystemUiState() {
        previousSystemUiVisibility = window.decorView.systemUiVisibility
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val insets = window.decorView.rootWindowInsets
            previousStatusBarsVisible = insets?.isVisible(WindowInsets.Type.statusBars()) ?: true
            previousNavigationBarsVisible =
                insets?.isVisible(WindowInsets.Type.navigationBars()) ?: true
            window.insetsController?.let {
                previousSystemBarsBehavior = it.systemBarsBehavior
            }
        }
    }

    private fun applyFullscreenSystemUi() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val controller = window.insetsController
            if (controller != null) {
                controller.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                controller.hide(WindowInsets.Type.systemBars())
            } else {
                applyLegacyFullscreenSystemUi()
            }
        } else {
            applyLegacyFullscreenSystemUi()
        }
    }

    private fun applyLegacyFullscreenSystemUi() {
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
    }

    private fun restoreSystemUi() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val controller = window.insetsController
            if (controller != null) {
                controller.systemBarsBehavior = previousSystemBarsBehavior
                var showTypes = 0
                var hideTypes = 0
                if (previousStatusBarsVisible) {
                    showTypes = showTypes or WindowInsets.Type.statusBars()
                } else {
                    hideTypes = hideTypes or WindowInsets.Type.statusBars()
                }
                if (previousNavigationBarsVisible) {
                    showTypes = showTypes or WindowInsets.Type.navigationBars()
                } else {
                    hideTypes = hideTypes or WindowInsets.Type.navigationBars()
                }
                if (showTypes != 0) controller.show(showTypes)
                if (hideTypes != 0) controller.hide(hideTypes)
            } else {
                window.decorView.systemUiVisibility = previousSystemUiVisibility
            }
        } else {
            window.decorView.systemUiVisibility = previousSystemUiVisibility
        }
    }

    private fun hideCustomView() {
        val view = customView ?: return
        contentRoot.removeView(view)
        customView = null
        mainContent.visibility = View.VISIBLE
        requestedOrientation = previousRequestedOrientation
        restoreSystemUi()
        val callback = customViewCallback
        customViewCallback = null
        callback?.onCustomViewHidden()
    }

    override fun onBackPressed() {
        if (customView != null) {
            hideCustomView()
        } else if (webView.canGoBack()) {
            webView.goBack()
        } else {
            super.onBackPressed()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && customView != null) applyFullscreenSystemUi()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        contentRoot.requestLayout()
        if (customView != null) applyFullscreenSystemUi()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        webView.saveState(outState)
        super.onSaveInstanceState(outState)
    }

    override fun onPause() {
        webView.onPause()
        cookieFlushExecutor.execute { CookieManager.getInstance().flush() }
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
    }

    override fun onDestroy() {
        if (customView != null) hideCustomView()
        webView.stopLoading()
        webView.destroy()
        super.onDestroy()
    }

    private fun inspectPage() {
        val generation = pageGeneration
        val inspectedUrl = webView.url ?: return
        val js = """
            (function() {
              const found = new Map();
              const mediaPattern = /\.(?:mp4|m4v|mov|webm|mkv|ogv|3gp|ts|mp3|m4a|aac|oga|ogg|opus|wav|flac|m3u8|mpd)(?:[?#]|$)/i;
              const add = (value, mimeType = '') => {
                if (!value) return;
                try {
                  const url = new URL(value, document.baseURI);
                  if (url.protocol === 'http:' || url.protocol === 'https:') {
                    if (!found.has(url.href) || (!found.get(url.href) && mimeType)) {
                      found.set(url.href, mimeType);
                    }
                  }
                } catch (_) {}
              };
              document.querySelectorAll('video, audio').forEach(media => {
                const mediaType = media.getAttribute('type') || '';
                add(media.currentSrc, mediaType);
                add(media.src, mediaType);
                media.querySelectorAll('source').forEach(source => {
                  add(source.src, source.type || mediaType);
                });
              });
              document.querySelectorAll('source').forEach(source => add(source.src, source.type));
              performance.getEntriesByType('resource').forEach(resource => {
                if (mediaPattern.test(resource.name)) add(resource.name);
              });
              return Array.from(found, ([url, mimeType]) => ({ url, mimeType }))
                .slice(0, $MAX_MEDIA_SOURCES);
            })();
        """.trimIndent()
        webView.evaluateJavascript(js) { result ->
            if (generation != pageGeneration || inspectedUrl != webView.url ||
                isFinishing || isDestroyed
            ) {
                return@evaluateJavascript
            }
            if (result.isNullOrBlank() || result == "null") {
                status.text = "Media inspection returned no results."
                return@evaluateJavascript
            }
            try {
                val mediaUrls = JSONArray(result)
                for (index in 0 until mediaUrls.length()) {
                    val media = mediaUrls.optJSONObject(index) ?: continue
                    val mimeType = media.optString("mimeType").takeIf { it.isNotBlank() }
                    addSource(media.optString("url"), mimeType)
                }
                status.text = if (sources.isEmpty()) {
                    "No direct media URL detected. Player may use protected or unsupported streaming."
                } else {
                    "Found ${sources.size} accessible media source(s)."
                }
            } catch (_: JSONException) {
                status.text = "Could not read detected media sources."
            }
        }
    }

    private fun addSource(url: String, mimeType: String? = null): Boolean {
        if (url.length > MAX_MEDIA_URL_LENGTH) return false
        val uri = Uri.parse(url)
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if ((scheme != "http" && scheme != "https") || uri.host.isNullOrBlank()) return false
        val validMimeType = mimeType?.takeIf {
            it.startsWith("audio/") || it.startsWith("video/")
        }
        if (sources.contains(url)) {
            if (sourceMimeTypes[url] == null && validMimeType != null) {
                sourceMimeTypes[url] = validMimeType
            }
            return false
        }
        if (sources.size >= MAX_MEDIA_SOURCES) return false
        sources.add(url)
        validMimeType?.let { sourceMimeTypes[url] = it }

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 8, 0, 8)
        }
        row.addView(TextView(this).apply {
            text = url.take(110) + if (url.length > 110) "…" else ""
            setTextColor(Color.LTGRAY)
            textSize = 12f
        })
        row.addView(Button(this).apply {
            text = "Download source"
            setOnClickListener { download(url, sourceMimeTypes[url]) }
        })
        results.addView(row)
        return true
    }

    private fun download(url: String, detectedMimeType: String?) {
        val uri = Uri.parse(url)
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if ((scheme != "http" && scheme != "https") || uri.host.isNullOrBlank()) {
            status.text = "Only HTTP and HTTPS media URLs can be downloaded."
            return
        }
        if (scheme == "http" && !isInsecureOriginConfirmed(uri)) {
            confirmInsecureNavigation(url) { download(url, detectedMimeType) }
            return
        }

        val extension = uri.lastPathSegment
            ?.substringAfterLast('.', "")
            ?.lowercase(Locale.ROOT)
        if (extension == "m3u8" || extension == "mpd") {
            status.text = "Streaming playlist found. This version supports direct media files only."
            return
        }
        val urlExtension = extension?.takeIf {
            it in AUDIO_EXTENSIONS || it in VIDEO_EXTENSIONS
        }
        val normalizedMimeType = detectedMimeType
            ?.substringBefore(';')
            ?.lowercase(Locale.ROOT)
            ?.takeIf { it.startsWith("audio/") || it.startsWith("video/") }
        val mimeExtension = normalizedMimeType?.let {
            MimeTypeMap.getSingleton().getExtensionFromMimeType(it)?.lowercase(Locale.ROOT)
        }
        val safeExtension = urlExtension ?: mimeExtension?.takeIf {
            it in AUDIO_EXTENSIONS || it in VIDEO_EXTENSIONS
        }
        val mimeType = safeExtension?.let {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(it)
        } ?: normalizedMimeType
        val filename = "TTS-${System.currentTimeMillis()}.${safeExtension ?: "bin"}"
        val title = if (safeExtension != null && safeExtension in AUDIO_EXTENSIONS) {
            "Audio download"
        } else {
            "Media download"
        }
        val item = PendingDownload(url, filename, mimeType, title)

        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            if (pendingDownload != null) {
                status.text = "A storage permission request is already pending."
                return
            }
            pendingDownload = item
            requestPermissions(
                arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                WRITE_STORAGE_PERMISSION_REQUEST
            )
            status.text = "Storage permission is required to save to Downloads."
            return
        }
        enqueueDownload(item)
    }

    private fun enqueueDownload(item: PendingDownload) {
        try {
            val request = DownloadManager.Request(Uri.parse(item.url))
                .setTitle(item.title)
                .setDescription("Downloading accessible media")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, item.filename)
            item.mimeType?.let { request.setMimeType(it) }

            CookieManager.getInstance().getCookie(item.url)
                ?.takeIf { it.isNotBlank() }
                ?.let { request.addRequestHeader("Cookie", it) }
            buildRefererHeader(webView.url, item.url)?.let {
                request.addRequestHeader("Referer", it)
            }

            (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
            status.text = "Download queued. Check Android notifications."
        } catch (error: SecurityException) {
            status.text = "Download failed because Android denied storage or network access."
        } catch (error: IllegalArgumentException) {
            status.text = "Download failed: ${error.message ?: "invalid media request"}"
        }
    }

    private fun buildRefererHeader(pageUrl: String?, mediaUrl: String): String? {
        val page = pageUrl?.let(Uri::parse) ?: return null
        val media = Uri.parse(mediaUrl)
        val pageScheme = page.scheme?.lowercase(Locale.ROOT) ?: return null
        val mediaScheme = media.scheme?.lowercase(Locale.ROOT) ?: return null
        if (pageScheme !in HTTP_SCHEMES || mediaScheme !in HTTP_SCHEMES) return null
        if (pageScheme == "https" && mediaScheme == "http") return null

        val pageOrigin = originOf(page) ?: return null
        val mediaOrigin = originOf(media) ?: return null
        if (pageOrigin == mediaOrigin) {
            val path = page.encodedPath?.takeIf { it.isNotEmpty() } ?: "/"
            val query = page.encodedQuery?.let { "?$it" } ?: ""
            return "$pageOrigin${path.removePrefix("/")}$query"
        }
        return pageOrigin
    }

    private fun originOf(uri: Uri): String? {
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        val formattedHost = if (host.contains(':')) "[$host]" else host
        val port = uri.port
        val isDefaultPort = (scheme == "http" && port == 80) ||
            (scheme == "https" && port == 443) || port == -1
        val authority = if (isDefaultPort) formattedHost else "$formattedHost:$port"
        return "$scheme://$authority/"
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != WRITE_STORAGE_PERMISSION_REQUEST) return
        val item = pendingDownload
        pendingDownload = null
        if (item == null) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            enqueueDownload(item)
        } else {
            status.text = "Storage permission denied. The media was not downloaded."
        }
    }

    companion object {
        private const val WRITE_STORAGE_PERMISSION_REQUEST = 1001
        private const val THIRD_PARTY_COOKIES_KEY = "allow_third_party_cookies"
        private const val MAX_MEDIA_SOURCES = 50
        private const val MAX_MEDIA_URL_LENGTH = 4096
        private const val SPA_INSPECTION_DELAY_MS = 250L
        private val cookieFlushExecutor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "TTS-CookieFlush").apply { isDaemon = true }
        }
        private val HTTP_SCHEMES = setOf("http", "https")
        private val AUDIO_EXTENSIONS = setOf(
            "mp3", "m4a", "aac", "oga", "ogg", "opus", "wav", "flac"
        )
        private val VIDEO_EXTENSIONS = setOf(
            "mp4", "m4v", "mov", "webm", "mkv", "ogv", "3gp", "ts"
        )
    }
}
