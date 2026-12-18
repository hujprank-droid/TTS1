package com.example.torvideodownloader

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.*
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONException
import org.torproject.jni.TorService
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Executor

class MainActivity : Activity() {
    private data class PendingDownload(
        val url: String,
        val mimeType: String?,
        val title: String,
        val pageUrl: String?,
        val userAgent: String
    )

    private data class DownloadRowView(
        val row: LinearLayout,
        val details: TextView,
        val progress: ProgressBar,
        val cancel: Button,
        var finished: Boolean = false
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
    private lateinit var torModeSwitch: Switch
    private lateinit var torStatus: TextView
    private lateinit var downloadToggle: Button
    private lateinit var downloadSummary: TextView
    private lateinit var downloadScroll: ScrollView
    private lateinit var downloadRows: LinearLayout
    private lateinit var downloadManager: MediaDownloadManager
    private val sources = linkedSetOf<String>()
    private val sourceMimeTypes = mutableMapOf<String, String>()
    private val downloadRowViews = linkedMapOf<String, DownloadRowView>()
    private val automaticDownloadUrls = linkedSetOf<String>()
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
    private var torModeEnabled = false
    private var torProxyApplied = false
    private var torProxyConfiguring = false
    private var torProxyRequestId = 0L
    private var torBootstrapped = false
    private var torServiceBound = false
    private var torStatusReceiverRegistered = false
    private var suppressTorSwitchListener = false
    private var torService: TorService? = null
    private var pendingTorNavigation: String? = null
    private var pendingRestoredState: Bundle? = null
    private val mainThreadExecutor = Executor { command: Runnable ->
        runOnUiThread(command)
    }
    private val playbackPollRunnable = Runnable { pollPlaybackQueue() }
    private val playbackObserverKey =
        "__ttsPlaybackObserver_${UUID.randomUUID().toString().replace("-", "")}"

    private val torStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.getStringExtra(TorService.EXTRA_SERVICE_PACKAGE_NAME) != packageName) {
                return
            }
            when (intent.action) {
                TorService.ACTION_STATUS -> when (intent.getStringExtra(TorService.EXTRA_STATUS)) {
                    TorService.STATUS_STARTING -> {
                        torBootstrapped = false
                        torStatus.text = "Tor: bootstrapping…"
                    }
                    TorService.STATUS_ON -> {
                        torBootstrapped = true
                        torStatus.text = "Tor: connected."
                        if (torModeEnabled) applyTorProxy()
                    }
                    TorService.STATUS_STOPPING, TorService.STATUS_OFF -> {
                        torBootstrapped = false
                        torStatus.text = "Tor: disconnected."
                    }
                }
                TorService.ACTION_ERROR -> {
                    torBootstrapped = false
                    val reason = intent.getStringExtra(Intent.EXTRA_TEXT)
                    torStatus.text = if (reason.isNullOrBlank()) {
                        "Tor failed to start."
                    } else {
                        "Tor failed to start: $reason"
                    }
                }
            }
        }
    }

    private val torServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            torService = (binder as? TorService.LocalBinder)?.service
            if (torService == null) {
                torStatus.text = "Tor service connection failed."
                return
            }
            if (!torBootstrapped) torStatus.text = "Tor: bootstrapping…"
            if (torModeEnabled && torBootstrapped) applyTorProxy()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            torService = null
            torBootstrapped = false
            torStatus.text = "Tor service disconnected."
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(17, 17, 24)
        window.navigationBarColor = Color.rgb(17, 17, 24)
        allowThirdPartyCookies =
            getPreferences(MODE_PRIVATE).getBoolean(THIRD_PARTY_COOKIES_KEY, false)
        torModeEnabled = getPreferences(MODE_PRIVATE).getBoolean(TOR_MODE_KEY, false)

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
            setOnClickListener { navigateHistory(-1) }
        }
        forwardButton = Button(this).apply {
            text = "Forward"
            setOnClickListener { navigateHistory(1) }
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
        torModeSwitch = Switch(this).apply {
            text = "Route browser through Tor"
            isChecked = torModeEnabled
            setOnCheckedChangeListener { _, isChecked ->
                if (!suppressTorSwitchListener) setTorModeEnabled(isChecked)
            }
        }
        mainContent.addView(torModeSwitch)
        torStatus = makeText("Tor: starting…", 13f)
        mainContent.addView(torStatus)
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
        downloadToggle = Button(this).apply {
            text = "Downloads"
            setOnClickListener {
                downloadScroll.visibility =
                    if (downloadScroll.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
        }
        mainContent.addView(downloadToggle)
        downloadSummary = makeText("No downloads yet.", 12f)
        mainContent.addView(downloadSummary)
        downloadRows = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        downloadScroll = ScrollView(this).apply {
            visibility = View.GONE
            addView(downloadRows)
        }
        mainContent.addView(
            downloadScroll,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(110)
            )
        )

        webView = WebView(this).apply {
            isFocusable = true
            isFocusableInTouchMode = true
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_YES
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
                    webView.removeCallbacks(playbackPollRunnable)
                    pageLoadError = null
                    resetMediaForNavigation(url)
                    url?.let { urlInput.setText(it) }
                    status.text = "Loading webpage…"
                    updateNavigationButtons()
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    if (url != null && url != webView.url) return
                    if (url == "about:blank") {
                        updateNavigationButtons()
                        return
                    }
                    url?.let {
                        currentMainFrameUrl = it
                        urlInput.setText(it)
                    }
                    updateNavigationButtons()
                    val loadError = pageLoadError
                    if (loadError == null) {
                        installPlaybackMonitor()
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
                        if (isOnionHost(uri.host) && !torModeEnabled) {
                            val target = if (request.isForMainFrame) uri.toString()
                            else webView.url
                            setTorModeEnabled(true, target)
                            return true
                        }
                        if (torModeEnabled && !torProxyApplied) {
                            pendingTorNavigation = if (request.isForMainFrame) uri.toString()
                            else webView.url
                            torStatus.text = "Tor is connecting. Waiting to load this page safely…"
                            return true
                        }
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
        downloadManager = MediaDownloadManager(
            applicationContext,
            mainThreadExecutor,
            ::updateDownloadUi
        )
        pendingDownload = savedInstanceState?.let(::restorePendingDownload)

        if (torModeEnabled) {
            pendingRestoredState = savedInstanceState
            pendingTorNavigation = savedInstanceState?.getString(PENDING_TOR_NAVIGATION_KEY)
            torStatus.text = "Tor: bootstrapping…"
        } else {
            restoreWebViewState(savedInstanceState)
        }
        registerTorStatusReceiver()
        try {
            torServiceBound = bindService(
                Intent(this, TorService::class.java),
                torServiceConnection,
                Context.BIND_AUTO_CREATE
            )
            if (!torServiceBound) torStatus.text = "Tor service could not be started."
        } catch (error: SecurityException) {
            torStatus.text = "Android prevented Tor from starting: ${error.message}"
        }
    }

    private fun registerTorStatusReceiver() {
        val filter = IntentFilter().apply {
            addAction(TorService.ACTION_STATUS)
            addAction(TorService.ACTION_ERROR)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(torStatusReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(torStatusReceiver, filter)
        }
        torStatusReceiverRegistered = true
    }

    private fun restoreWebViewState(state: Bundle?) {
        val restoredState = state?.let { webView.restoreState(it) }
        if (restoredState != null) {
            webView.url?.let {
                currentMainFrameUrl = it
                urlInput.setText(it)
            }
            status.text = "Restored webpage."
            updateNavigationButtons()
            webView.post {
                installPlaybackMonitor()
                inspectPage()
            }
        } else {
            updateNavigationButtons()
        }
    }

    private fun setTorModeEnabled(enabled: Boolean, requestedUrl: String? = null) {
        val currentUrl = webView.url?.takeIf { it != "about:blank" }
        val queuedUrl = pendingTorNavigation
        if (!enabled && isOnionUrl(currentUrl)) {
            setTorSwitchChecked(true)
            torStatus.text = "Tor mode stays on while an .onion page is open."
            return
        }

        if (enabled == torModeEnabled && enabled && torProxyApplied) {
            requestedUrl?.let(::navigateTo)
            return
        }

        torProxyRequestId += 1
        val requestId = torProxyRequestId
        if (enabled) {
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
                pendingTorNavigation = null
                setTorSwitchChecked(false)
                torStatus.text = "This Android WebView does not support Tor proxy routing."
                return
            }
            pendingTorNavigation = requestedUrl ?: currentUrl
            pendingRestoredState = null
            torModeEnabled = true
            getPreferences(MODE_PRIVATE).edit().putBoolean(TOR_MODE_KEY, true).apply()
            setTorSwitchChecked(true)
            webView.pauseTimers()
            webView.stopLoading()
            webView.loadUrl("about:blank")
            updateNavigationButtons()
            if (torBootstrapped) {
                applyTorProxy(requestId)
            } else {
                torStatus.text = "Tor: bootstrapping. Browser traffic is waiting for Tor."
            }
            return
        }

        val candidate = requestedUrl ?: queuedUrl ?: currentUrl
        val destination = candidate?.takeUnless(::isOnionUrl)
        pendingTorNavigation = destination
        webView.pauseTimers()
        webView.stopLoading()
        webView.loadUrl("about:blank")
        if (!torProxyApplied && !torProxyConfiguring) {
            torModeEnabled = false
            getPreferences(MODE_PRIVATE).edit().putBoolean(TOR_MODE_KEY, false).apply()
            setTorSwitchChecked(false)
            pendingTorNavigation = null
            webView.resumeTimers()
            destination?.let(::navigateTo)
            return
        }
        torStatus.text = "Disabling Tor routing…"
        ProxyController.getInstance().clearProxyOverride(mainThreadExecutor) {
            if (requestId != torProxyRequestId || isFinishing || isDestroyed) return@clearProxyOverride
            torProxyApplied = false
            torProxyConfiguring = false
            torModeEnabled = false
            getPreferences(MODE_PRIVATE).edit().putBoolean(TOR_MODE_KEY, false).apply()
            setTorSwitchChecked(false)
            torStatus.text = if (torBootstrapped) "Tor: connected; browser routing is off."
            else "Tor: bootstrapping; browser routing is off."
            val url = pendingTorNavigation
            pendingTorNavigation = null
            webView.resumeTimers()
            if (url != null) navigateTo(url)
        }
    }

    private fun applyTorProxy(requestId: Long = torProxyRequestId) {
        if (!torModeEnabled || torProxyApplied || torProxyConfiguring) return
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            torStatus.text = "This Android WebView does not support Tor proxy routing."
            return
        }
        val socksPort = torService?.getSocksPort() ?: 0
        if (!torBootstrapped || socksPort !in 1..65535) {
            torStatus.text = "Tor: bootstrapping. Browser traffic is waiting for Tor."
            return
        }

        val proxyConfig = ProxyConfig.Builder()
            .addProxyRule("socks5://127.0.0.1:$socksPort")
            .build()
        torProxyConfiguring = true
        try {
            ProxyController.getInstance().setProxyOverride(proxyConfig, mainThreadExecutor) {
                torProxyConfiguring = false
                if (requestId != torProxyRequestId || !torModeEnabled ||
                    isFinishing || isDestroyed
                ) {
                    ProxyController.getInstance().clearProxyOverride(mainThreadExecutor) {
                        torProxyApplied = false
                    }
                    return@setProxyOverride
                }
                torProxyApplied = true
                torStatus.text = "Tor: connected. Browser traffic is routed through Tor."
                continueTorNavigation()
            }
        } catch (error: IllegalArgumentException) {
            torProxyConfiguring = false
            torStatus.text = "Could not configure Tor routing: ${error.message}"
        } catch (error: UnsupportedOperationException) {
            torProxyConfiguring = false
            torStatus.text = "This Android WebView does not support Tor proxy routing."
        }
    }

    private fun continueTorNavigation() {
        webView.resumeTimers()
        val target = pendingTorNavigation
        if (target != null) {
            pendingTorNavigation = null
            navigateTo(target)
            return
        }
        val savedState = pendingRestoredState
        pendingRestoredState = null
        if (savedState != null) {
            restoreWebViewState(savedState)
        }
    }

    private fun setTorSwitchChecked(checked: Boolean) {
        suppressTorSwitchListener = true
        torModeSwitch.isChecked = checked
        suppressTorSwitchListener = false
    }

    private fun isOnionHost(host: String?): Boolean =
        host?.trimEnd('.')?.lowercase(Locale.ROOT)?.endsWith(".onion") == true

    private fun isOnionUrl(url: String?): Boolean =
        url?.let { isOnionHost(Uri.parse(it).host) } == true

    private fun navigateHistory(offset: Int) {
        val history = webView.copyBackForwardList()
        val targetIndex = history.currentIndex + offset
        val targetUrl = history.getItemAtIndex(targetIndex)?.url ?: return
        if (isOnionUrl(targetUrl) && !torModeEnabled) {
            setTorModeEnabled(true, targetUrl)
            return
        }
        if (torModeEnabled && !torProxyApplied) {
            pendingTorNavigation = targetUrl
            return
        }
        if (offset < 0 && webView.canGoBack()) {
            webView.goBack()
        } else if (offset > 0 && webView.canGoForward()) {
            webView.goForward()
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
        if (isOnionHost(uri.host) && !torModeEnabled) {
            setTorModeEnabled(true, url)
            return
        }
        if (torModeEnabled && !torProxyApplied) {
            pendingTorNavigation = url
            torStatus.text = "Tor is connecting. Waiting to load this page safely…"
            return
        }
        if (scheme == "http" && !isInsecureOriginConfirmed(uri)) {
            confirmInsecureNavigation(url) { navigateTo(url) }
            return
        }
        navigateTo(url)
    }

    private fun navigateTo(url: String) {
        val uri = Uri.parse(url)
        if (isOnionHost(uri.host) && !torModeEnabled) {
            setTorModeEnabled(true, url)
            return
        }
        if (torModeEnabled && !torProxyApplied) {
            pendingTorNavigation = url
            torStatus.text = "Tor is connecting. Waiting to load this page safely…"
            return
        }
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
        val routingReady = !torModeEnabled || torProxyApplied
        backButton.isEnabled = routingReady && webView.canGoBack()
        forwardButton.isEnabled = routingReady && webView.canGoForward()
        reloadButton.isEnabled = routingReady && webView.url != null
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
        } else if (torModeEnabled && !torProxyApplied) {
            torStatus.text = "Waiting for Tor before navigating."
        } else if (webView.canGoBack()) {
            navigateHistory(-1)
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
        pendingTorNavigation?.let { outState.putString(PENDING_TOR_NAVIGATION_KEY, it) }
        pendingDownload?.let { item ->
            outState.putString(PENDING_DOWNLOAD_URL_KEY, item.url)
            outState.putString(PENDING_DOWNLOAD_MIME_KEY, item.mimeType)
            outState.putString(PENDING_DOWNLOAD_TITLE_KEY, item.title)
            outState.putString(PENDING_DOWNLOAD_PAGE_KEY, item.pageUrl)
            outState.putString(PENDING_DOWNLOAD_AGENT_KEY, item.userAgent)
        }
        super.onSaveInstanceState(outState)
    }

    override fun onPause() {
        webView.removeCallbacks(playbackPollRunnable)
        webView.onPause()
        cookieFlushExecutor.execute { CookieManager.getInstance().flush() }
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
        if (webView.url != null && webView.url != "about:blank" &&
            !isFinishing && !isDestroyed
        ) {
            webView.postDelayed(playbackPollRunnable, PLAYBACK_POLL_INTERVAL_MS)
        }
    }

    override fun onDestroy() {
        webView.removeCallbacks(playbackPollRunnable)
        if (::downloadManager.isInitialized) downloadManager.shutdown()
        if (customView != null) hideCustomView()
        webView.stopLoading()
        torProxyRequestId += 1
        if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            ProxyController.getInstance().clearProxyOverride(mainThreadExecutor) {}
        }
        if (torStatusReceiverRegistered) {
            unregisterReceiver(torStatusReceiver)
            torStatusReceiverRegistered = false
        }
        if (torServiceBound) {
            unbindService(torServiceConnection)
            torServiceBound = false
        }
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
        if (extension == "mpd") {
            status.text = "DASH playlists are not supported. Direct media and HLS are supported."
            return
        }
        val normalizedMimeType = detectedMimeType
            ?.substringBefore(';')
            ?.lowercase(Locale.ROOT)
            ?.takeIf { it.startsWith("audio/") || it.startsWith("video/") }
        val isAudio = normalizedMimeType?.startsWith("audio/") == true ||
            extension?.let { it in AUDIO_EXTENSIONS } == true
        val title = if (isAudio) {
            "Audio download"
        } else if (extension == "m3u8" ||
            normalizedMimeType?.contains("mpegurl") == true
        ) {
            "HLS video download"
        } else {
            "Video download"
        }
        requestDownload(
            PendingDownload(
                url = url,
                mimeType = normalizedMimeType,
                title = title,
                pageUrl = webView.url,
                userAgent = webView.settings.userAgentString
            )
        )
    }

    private fun requestDownload(item: PendingDownload) {
        val uri = Uri.parse(item.url)
        val routeThroughTor = torModeEnabled || isOnionHost(uri.host)
        val socksPort = if (routeThroughTor) torService?.getSocksPort() else null
        if (routeThroughTor && (
                !torBootstrapped || socksPort == null || socksPort !in 1..65535
            )
        ) {
            val message = "Tor is not ready; this media will not be sent over a direct connection."
            status.text = message
            downloadSummary.text = message
            return
        }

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
        val uri = Uri.parse(item.url)
        val routeThroughTor = torModeEnabled || isOnionHost(uri.host)
        val socksPort = if (routeThroughTor) torService?.getSocksPort() else null
        val request = MediaDownloadManager.Request(
            url = item.url,
            title = item.title,
            mimeType = item.mimeType,
            pageUrl = item.pageUrl,
            userAgent = item.userAgent,
            routeThroughTor = routeThroughTor,
            torSocksPort = socksPort
        )
        downloadManager.enqueue(request)
        status.text = "Media download started."
    }

    private fun updateDownloadUi(update: MediaDownloadManager.Update) {
        if (isFinishing || isDestroyed) return
        var row = downloadRowViews[update.id]
        if (row == null) {
            val container = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, 6, 0, 6)
            }
            val details = TextView(this).apply {
                setTextColor(Color.WHITE)
                textSize = 12f
            }
            val progress = ProgressBar(
                this,
                null,
                android.R.attr.progressBarStyleHorizontal
            ).apply {
                max = 100
            }
            val cancel = Button(this).apply {
                text = "Cancel"
                setOnClickListener { downloadManager.cancel(update.id) }
            }
            container.addView(details)
            container.addView(progress)
            container.addView(cancel)
            downloadRows.addView(container)
            row = DownloadRowView(container, details, progress, cancel)
            downloadRowViews[update.id] = row
        }
        row.details.text = "${update.title}: ${update.message}"
        row.finished = update.finished
        row.cancel.visibility = if (update.finished) View.GONE else View.VISIBLE
        row.progress.isIndeterminate = update.progress == null
        if (update.progress != null) row.progress.progress = update.progress
        downloadSummary.text = "${update.title}: ${update.message}"
        downloadScroll.visibility = View.VISIBLE
        val activeDownloads = downloadRowViews.values.count { !it.finished }
        downloadToggle.text = if (activeDownloads == 0) {
            "Downloads"
        } else {
            "Downloads ($activeDownloads active)"
        }
        while (downloadRowViews.size > MAX_DOWNLOAD_ROWS) {
            val oldestFinished = downloadRowViews.entries.firstOrNull { it.value.finished }
                ?: break
            downloadRows.removeView(oldestFinished.value.row)
            downloadRowViews.remove(oldestFinished.key)
        }
    }

    private fun installPlaybackMonitor() {
        webView.removeCallbacks(playbackPollRunnable)
        val script = """
            (function() {
              const key = '$playbackObserverKey';
              if (window[key]) return;
              const queue = [];
              const seen = new Set();
              const hasSeen = seen.has.bind(seen);
              const addSeen = seen.add.bind(seen);
              const drainQueue = queue.splice.bind(queue);
              let lastGestureAt = 0;
              let lastGestureTarget = null;
              const adMarker = /(^|[\W_])(ad|ads|advert|advertisement|preroll|pre-roll|sponsored)([\W_]|$)/i;
              const rememberGesture = event => {
                if (!event.isTrusted) return;
                lastGestureAt = Date.now();
                lastGestureTarget = event.target instanceof Element ? event.target : null;
              };
              const isAdMarked = (video, mediaUrl) => {
                if (/(?:[?&](?:ad|ads|advert|preroll)=|\/(?:ads?|advert|preroll)(?:\/|[-_.]))/i.test(mediaUrl)) {
                  return true;
                }
                let element = video;
                for (let depth = 0; element && depth < 6; depth++, element = element.parentElement) {
                  if (element.hasAttribute('data-ad') || element.hasAttribute('data-advertisement')) {
                    return true;
                  }
                  const labels = [
                    element.id,
                    typeof element.className === 'string' ? element.className : '',
                    element.getAttribute('role') || '',
                    element.getAttribute('aria-label') || '',
                    element.getAttribute('title') || ''
                  ].join(' ');
                  if (adMarker.test(labels)) return true;
                }
                return false;
              };
              document.addEventListener('pointerdown', rememberGesture, true);
              document.addEventListener('touchstart', rememberGesture, true);
              document.addEventListener('keydown', rememberGesture, true);
              document.addEventListener('click', rememberGesture, true);
              const onPlaying = event => {
                const video = event.target;
                if (!event.isTrusted || !(video instanceof HTMLVideoElement) ||
                    video.paused || video.ended || !lastGestureTarget ||
                    Date.now() - lastGestureAt > 5000) return;
                const parent = video.parentElement;
                if (lastGestureTarget && lastGestureTarget !== video &&
                    !parent?.contains(lastGestureTarget)) return;
                const source = video.currentSrc || video.src;
                if (!source || source.startsWith('blob:')) return;
                try {
                  const mediaUrl = new URL(source, document.baseURI);
                  if (!['http:', 'https:'].includes(mediaUrl.protocol) ||
                      !mediaUrl.hostname || isAdMarked(video, mediaUrl.href)) return;
                  if (!hasSeen(mediaUrl.href) && queue.length < 10) {
                    addSeen(mediaUrl.href);
                    queue.push(Object.freeze({
                      url: mediaUrl.href,
                      mimeType: video.getAttribute('type') || ''
                    }));
                  }
                } catch (_) {}
              };
              document.addEventListener('playing', onPlaying, true);
              Object.defineProperty(window, key, {
                value: Object.freeze({ drain: () => drainQueue(0, queue.length) }),
                enumerable: false,
                writable: false,
                configurable: false
              });
            })();
        """.trimIndent()
        webView.evaluateJavascript(script, null)
        webView.postDelayed(playbackPollRunnable, PLAYBACK_POLL_INTERVAL_MS)
    }

    private fun pollPlaybackQueue() {
        if (isFinishing || isDestroyed || webView.url.isNullOrBlank()) return
        val generation = pageGeneration
        val pageUrl = webView.url
        val observerKey = playbackObserverKey
        webView.evaluateJavascript(
            "window['$observerKey'] ? window['$observerKey'].drain() : [];"
        ) { result ->
            if (isFinishing || isDestroyed || generation != pageGeneration ||
                pageUrl != webView.url
            ) {
                return@evaluateJavascript
            }
            try {
                if (!result.isNullOrBlank() && result != "null") {
                    val entries = JSONArray(result)
                    for (index in 0 until entries.length()) {
                        val entry = entries.optJSONObject(index) ?: continue
                        val url = entry.optString("url")
                        if (url.isNotBlank()) {
                            val mimeType = entry.optString("mimeType")
                                .takeIf { it.isNotBlank() }
                            startAutomaticDownload(url, mimeType)
                        }
                    }
                }
            } catch (_: JSONException) {
                status.text = "Could not read the video playback event."
            } finally {
                webView.postDelayed(playbackPollRunnable, PLAYBACK_POLL_INTERVAL_MS)
            }
        }
    }

    private fun startAutomaticDownload(url: String, mimeType: String?) {
        val key = url.substringBefore('#')
        if (!automaticDownloadUrls.add(key)) return
        download(url, mimeType)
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

    private fun restorePendingDownload(state: Bundle): PendingDownload? {
        val url = state.getString(PENDING_DOWNLOAD_URL_KEY) ?: return null
        return PendingDownload(
            url = url,
            mimeType = state.getString(PENDING_DOWNLOAD_MIME_KEY),
            title = state.getString(PENDING_DOWNLOAD_TITLE_KEY) ?: "Media download",
            pageUrl = state.getString(PENDING_DOWNLOAD_PAGE_KEY),
            userAgent = state.getString(PENDING_DOWNLOAD_AGENT_KEY)
                ?: webView.settings.userAgentString
        )
    }

    companion object {
        private const val WRITE_STORAGE_PERMISSION_REQUEST = 1001
        private const val THIRD_PARTY_COOKIES_KEY = "allow_third_party_cookies"
        private const val TOR_MODE_KEY = "route_browser_through_tor"
        private const val PENDING_TOR_NAVIGATION_KEY = "pending_tor_navigation"
        private const val PENDING_DOWNLOAD_URL_KEY = "pending_download_url"
        private const val PENDING_DOWNLOAD_MIME_KEY = "pending_download_mime"
        private const val PENDING_DOWNLOAD_TITLE_KEY = "pending_download_title"
        private const val PENDING_DOWNLOAD_PAGE_KEY = "pending_download_page"
        private const val PENDING_DOWNLOAD_AGENT_KEY = "pending_download_agent"
        private const val PLAYBACK_POLL_INTERVAL_MS = 750L
        private const val MAX_DOWNLOAD_ROWS = 8
        private const val MAX_MEDIA_SOURCES = 50
        private const val MAX_MEDIA_URL_LENGTH = 4096
        private const val SPA_INSPECTION_DELAY_MS = 250L
        private val cookieFlushExecutor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "TTS-CookieFlush").apply { isDaemon = true }
        }
        private val AUDIO_EXTENSIONS = setOf(
            "mp3", "m4a", "aac", "oga", "ogg", "opus", "wav", "flac"
        )
    }
}
