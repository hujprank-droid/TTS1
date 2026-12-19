package com.example.torvideodownloader

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature

import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

import org.json.JSONArray

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MainActivity : Activity() {

    private lateinit var rootLayout: LinearLayout
    private lateinit var headerView: View
    private lateinit var inputPanel: View
    private lateinit var statusPanel: View
    private lateinit var browserLabel: View
    private lateinit var mediaHeader: View
    private lateinit var resultsScroll: View
    private lateinit var cancelButton: Button

    private lateinit var urlInput: EditText
    private lateinit var status: TextView
    private lateinit var results: LinearLayout
    private lateinit var webView: WebView
    private lateinit var progressBar: ProgressBar
    private lateinit var loadButton: Button

    private val sources = linkedSetOf<String>()
    private val downloadExecutor = Executors.newSingleThreadExecutor()

    @Volatile private var activeCall: Call? = null
    @Volatile private var downloadInProgress = false
    @Volatile private var downloadCancelled = false
    @Volatile private var pageLoadFailed = false

    private var pendingDownloadUrl: String? = null
    private var keyboardVisible = false
    private var initialRootHeight = 0
    private var lastWebsiteUrl: String? = null
    private var isStandalonePlayer = false
    private var fullscreenVideoView: View? = null
    private var fullscreenVideoContainer: FrameLayout? = null
    private var fullscreenVideoCallback: WebChromeClient.CustomViewCallback? = null
    private var previousSystemUiVisibility = 0

    companion object {
        private const val REQUEST_WRITE_STORAGE = 4102
        private const val TOR_SOCKS_PROXY = "socks://127.0.0.1:9050"
        private const val MAX_CONNECT_ATTEMPTS = 3

        private const val BG = 0xFF0D111B.toInt()
        private const val PANEL = 0xFF171F2E.toInt()
        private const val PANEL_LIGHT = 0xFF202B3D.toInt()
        private const val ACCENT = 0xFF9BB2FF.toInt()
        private const val TEXT = 0xFFF3F5FA.toInt()
        private const val MUTED = 0xFFAAB5C7.toInt()
    }

    private data class HlsPlan(
        val initSegmentUrl: String?,
        val segmentUrls: List<String>,
        val encrypted: Boolean,
        val unsupportedReason: String?
    )

    private data class DownloadTarget(
        val fileName: String,
        val mimeType: String,
        val output: OutputStream,
        val uri: Uri? = null,
        val file: File? = null
    )

    // All downloader HTTP traffic uses Orbot's local SOCKS proxy.
    // SOCKS performs destination DNS resolution through Tor, including .onion hosts.
    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", 9050)))
            .connectTimeout(45, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(45, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        window.statusBarColor = BG
        window.navigationBarColor = BG

        rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(15), dp(10), dp(15), dp(9))
            setBackgroundColor(BG)
            isFocusableInTouchMode = true
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(3), 0, dp(11))
        }
        header.addView(TextView(this).apply {
            text = "TTS"
            textSize = 27f
            setTextColor(TEXT)
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
        })
        header.addView(TextView(this).apply {
            text = "  TOR VIDEO DOWNLOADER"
            textSize = 10f
            letterSpacing = 0.08f
            setTextColor(MUTED)
            typeface = Typeface.DEFAULT_BOLD
        })
        headerView = header
        rootLayout.addView(headerView)

        val input = panel().apply { setPadding(dp(12), dp(11), dp(12), dp(12)) }
        input.addView(label("VIDEO PAGE"))
        urlInput = EditText(this).apply {
            hint = "Paste a webpage URL"
            setHintTextColor(MUTED)
            setTextColor(TEXT)
            textSize = 14f
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_URI
            setPadding(dp(11), dp(8), dp(11), dp(8))
            background = rounded(PANEL_LIGHT, 9)
            isFocusable = true
            isFocusableInTouchMode = true
        }
        input.addView(urlInput, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(46)
        ).apply { topMargin = dp(7) })

        loadButton = button("Load page & find videos", ACCENT, BG)
        input.addView(loadButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(44)
        ).apply { topMargin = dp(9) })
        loadButton.setOnClickListener { loadPage() }
        inputPanel = input
        rootLayout.addView(inputPanel)

        val statusContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(11), dp(9), dp(11), dp(9))
            background = rounded(PANEL, 13)
        }
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleSmall).apply {
            visibility = View.GONE
            indeterminateTintList = android.content.res.ColorStateList.valueOf(ACCENT)
        }
        statusContainer.addView(progressBar, LinearLayout.LayoutParams(dp(19), dp(19)))
        status = TextView(this).apply {
            text = "Connect Orbot, then load a video page."
            textSize = 12f
            setTextColor(MUTED)
            setPadding(dp(8), 0, 0, 0)
        }
        statusContainer.addView(status, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ))
        statusPanel = statusContainer
        rootLayout.addView(statusPanel, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(9) })

        browserLabel = label("BROWSER")
        rootLayout.addView(browserLabel, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10); bottomMargin = dp(5) })

        webView = WebView(this).apply {
            setBackgroundColor(Color.WHITE)
            isFocusable = true
            isFocusableInTouchMode = true

            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.javaScriptCanOpenWindowsAutomatically = true
            settings.setSupportMultipleWindows(false)
            settings.loadsImagesAutomatically = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true

            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)

            webChromeClient = object : WebChromeClient() {
                override fun onShowCustomView(
                    view: View,
                    callback: CustomViewCallback
                ) {
                    showFullscreenVideo(view, callback)
                }

                override fun onHideCustomView() {
                    hideFullscreenVideo()
                }
            }
            webViewClient = object : WebViewClient() {

                override fun onPageStarted(
                    view: WebView?, url: String?, favicon: android.graphics.Bitmap?
                ) {
                    pageLoadFailed = false
                    setBusy(true)
                    setStatus(if (isStandalonePlayer) "Opening video player…" else "Loading page through Tor…")
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    if (pageLoadFailed) return

                    setBusy(false)
                    if (isStandalonePlayer) {
                        setStatus("Video player ready. Press Play in the video controls.")
                        return
                    }

                    if (!url.isNullOrBlank()) lastWebsiteUrl = url
                    applyInputFocusStyle()
                    installFocusedFieldAutoScroll()
                    setStatus("Website loaded. Checking for accessible media…")
                    inspectPage()
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    super.onReceivedError(view, request, error)
                    if (request?.isForMainFrame == true) {
                        pageLoadFailed = true
                        setBusy(false)
                        setStatus("Page error: ${error?.description ?: "Unable to load page"}")
                    }
                }

                @Suppress("DEPRECATION")
                override fun onReceivedError(
                    view: WebView?,
                    errorCode: Int,
                    description: String?,
                    failingUrl: String?
                ) {
                    super.onReceivedError(view, errorCode, description, failingUrl)
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
                        pageLoadFailed = true
                        setBusy(false)
                        setStatus("Page error: ${description ?: "Unable to load page"}")
                    }
                }

                override fun onReceivedHttpError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    errorResponse: WebResourceResponse?
                ) {
                    super.onReceivedHttpError(view, request, errorResponse)
                    if (request?.isForMainFrame == true) {
                        pageLoadFailed = true
                        setBusy(false)
                        setStatus("Website returned HTTP ${errorResponse?.statusCode ?: "error"}.")
                    }
                }
            }

            addJavascriptInterface(SourceBridge(), "AndroidVideo")
        }

        rootLayout.addView(webView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        val mediaHeaderContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(9), dp(2), dp(5))
        }
        mediaHeaderContainer.addView(label("DETECTED MEDIA"), LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ))
        mediaHeaderContainer.addView(TextView(this).apply {
            text = "Detected does not always mean playable"
            textSize = 10f
            setTextColor(MUTED)
        })
        mediaHeader = mediaHeaderContainer
        rootLayout.addView(mediaHeader)

        results = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(3))
        }
        resultsScroll = ScrollView(this).apply {
            isFillViewport = true
            addView(results, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
        rootLayout.addView(resultsScroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(112)
        ))

        cancelButton = button("Cancel current download", PANEL_LIGHT, TEXT)
        cancelButton.setOnClickListener {
            if (downloadInProgress) {
                downloadCancelled = true
                activeCall?.cancel()
                setStatus("Cancelling download…")
            } else {
                setStatus("There is no active download.")
            }
        }
        rootLayout.addView(cancelButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(40)
        ).apply { topMargin = dp(7) })

        setContentView(rootLayout)
        urlInput.clearFocus()
        webView.requestFocus()

        // Use the root's measured height change: this works with adjustResize
        // and avoids using screen coordinates that can hide the WebView by mistake.
        rootLayout.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            val newHeight = bottom - top
            val oldHeight = oldBottom - oldTop
            if (newHeight <= 0) return@addOnLayoutChangeListener

            if (initialRootHeight == 0 || (!keyboardVisible && newHeight > initialRootHeight)) {
                initialRootHeight = newHeight
            }
            val heightReduction = initialRootHeight - newHeight
            val showing = heightReduction > dp(150) || (oldHeight - newHeight) > dp(150)

            if (showing != keyboardVisible && (showing || heightReduction < dp(90))) {
                keyboardVisible = showing
                updateKeyboardLayout()
            }
            if (!keyboardVisible && newHeight > initialRootHeight) {
                initialRootHeight = newHeight
            }
        }
    }

    private fun updateKeyboardLayout() {
        // Do not collapse the address controls while the app's own URL box is being edited.
        val compactBrowserMode = keyboardVisible && !urlInput.hasFocus()
        val otherVisibility = if (compactBrowserMode) View.GONE else View.VISIBLE

        headerView.visibility = otherVisibility
        inputPanel.visibility = otherVisibility
        statusPanel.visibility = otherVisibility
        browserLabel.visibility = otherVisibility
        mediaHeader.visibility = otherVisibility
        resultsScroll.visibility = otherVisibility
        cancelButton.visibility = otherVisibility

        webView.visibility = View.VISIBLE
        val params = webView.layoutParams as LinearLayout.LayoutParams
        params.height = 0
        params.weight = 1f
        webView.layoutParams = params
        webView.requestLayout()
    }

    private fun showFullscreenVideo(
        view: View,
        callback: WebChromeClient.CustomViewCallback
    ) {
        if (fullscreenVideoView != null) {
            callback.onCustomViewHidden()
            return
        }

        val decor = window.decorView as ViewGroup
        previousSystemUiVisibility = decor.systemUiVisibility
        fullscreenVideoView = view
        fullscreenVideoCallback = callback

        val container = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(view, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ))
        }
        fullscreenVideoContainer = container
        decor.addView(container, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))

        decor.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        )
    }

    private fun hideFullscreenVideo() {
        val decor = window.decorView as ViewGroup
        fullscreenVideoContainer?.let { container ->
            try {
                decor.removeView(container)
            } catch (_: Exception) {
            }
        }
        fullscreenVideoContainer = null
        fullscreenVideoView = null

        decor.systemUiVisibility = previousSystemUiVisibility
        fullscreenVideoCallback?.onCustomViewHidden()
        fullscreenVideoCallback = null
    }

    private fun panel() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(PANEL, 13)
    }

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun label(value: String) = TextView(this).apply {
        text = value
        textSize = 10f
        letterSpacing = 0.08f
        setTextColor(MUTED)
        typeface = Typeface.DEFAULT_BOLD
    }

    private fun button(value: String, bg: Int, fg: Int) = Button(this).apply {
        text = value
        textSize = 13f
        isAllCaps = false
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(fg)
        background = rounded(bg, 9)
        stateListAnimator = null
        minHeight = 0
        minimumHeight = 0
        setPadding(dp(10), 0, dp(10), 0)
    }

    private fun setBusy(value: Boolean) {
        runOnUiThread {
            if (::progressBar.isInitialized) {
                progressBar.visibility = if (value) View.VISIBLE else View.GONE
            }
            if (::loadButton.isInitialized) {
                loadButton.isEnabled = !value
                loadButton.alpha = if (value) 0.6f else 1f
            }
        }
    }

    private fun setStatus(value: String) {
        runOnUiThread {
            if (::status.isInitialized) status.text = value
        }
    }

    private fun configureTorProxy(onReady: () -> Unit) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            setBusy(false)
            setStatus("WebView proxy override is unsupported. Update Android System WebView.")
            return
        }
        try {
            val config = ProxyConfig.Builder()
                .addProxyRule(TOR_SOCKS_PROXY)
                .build()

            ProxyController.getInstance().setProxyOverride(
                config,
                Executor { command -> runOnUiThread { command.run() } },
                Runnable { if (!isFinishing && !isDestroyed) onReady() }
            )
        } catch (e: Exception) {
            setBusy(false)
            setStatus("Tor proxy setup failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun loadPage() {
        val url = urlInput.text.toString().trim()
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) {
            setStatus("Enter a valid webpage URL beginning with http:// or https://.")
            return
        }

        sources.clear()
        results.removeAllViews()
        pageLoadFailed = false
        isStandalonePlayer = false
        urlInput.clearFocus()
        webView.requestFocus()
        if (keyboardVisible) updateKeyboardLayout()
        setBusy(true)
        setStatus("Preparing Tor connection…")

        configureTorProxy {
            setStatus("Connecting to website through Tor…")
            webView.loadUrl(url)
        }
    }

    private fun applyInputFocusStyle() {
        val javascript = """
            (function() {
                var styleId = 'tts-neutral-invalid-focus';
                if (document.getElementById(styleId)) return;
                var style = document.createElement('style');
                style.id = styleId;
                style.textContent =
                    'input:focus:invalid, textarea:focus:invalid, select:focus:invalid {' +
                    'border-color: #888888 !important;' +
                    'outline-color: #888888 !important;' +
                    'box-shadow: none !important;' +
                    '}';
                (document.head || document.documentElement).appendChild(style);
            })();
        """.trimIndent()
        webView.evaluateJavascript(javascript, null)
    }

    private fun installFocusedFieldAutoScroll() {
        val javascript = """
            (function() {
                if (window.__ttsFocusScrollInstalled) return;
                window.__ttsFocusScrollInstalled = true;

                function bringFocusedFieldIntoView() {
                    var el = document.activeElement;
                    if (!el) return;
                    var tag = (el.tagName || '').toLowerCase();
                    if (tag === 'input' || tag === 'textarea' || tag === 'select') {
                        setTimeout(function() {
                            try {
                                el.scrollIntoView({block: 'center', inline: 'nearest'});
                            } catch (e) {
                                el.scrollIntoView(false);
                            }
                        }, 180);
                    }
                }

                document.addEventListener('focusin', bringFocusedFieldIntoView, true);
                if (window.visualViewport) {
                    window.visualViewport.addEventListener('resize', bringFocusedFieldIntoView);
                }
                window.addEventListener('resize', bringFocusedFieldIntoView);
            })();
        """.trimIndent()
        webView.evaluateJavascript(javascript, null)
    }

    private fun inspectPage() {
        if (pageLoadFailed || isStandalonePlayer) return

        val javascript = """
            (function() {
              const found = new Set();

              function add(value) {
                if (!value) return;
                try {
                  const absolute = new URL(value, document.baseURI).href;
                  if (/^https?:/i.test(absolute)) found.add(absolute);
                } catch (e) {}
              }

              document.querySelectorAll('video').forEach(function(v) {
                add(v.currentSrc);
                add(v.src);
                v.querySelectorAll('source').forEach(function(s) { add(s.src); });
              });

              document.querySelectorAll('audio source, source').forEach(function(s) {
                add(s.src);
              });

              performance.getEntriesByType('resource').forEach(function(r) {
                if (/\.(mp4|webm|m3u8|mov|m4v|mpd)(\?|#|$)/i.test(r.name)) add(r.name);
              });

              if (window.AndroidVideo && AndroidVideo.report) {
                AndroidVideo.report(JSON.stringify(Array.from(found)));
              }
            })();
        """.trimIndent()

        webView.evaluateJavascript(javascript, null)
    }

    inner class SourceBridge {

        @JavascriptInterface
        fun report(json: String) {
            runOnUiThread {
                if (pageLoadFailed || isFinishing || isDestroyed) return@runOnUiThread

                try {
                    val array = JSONArray(json)
                    var added = 0
                    for (index in 0 until array.length()) {
                        val url = array.optString(index)
                        if (url.startsWith("http://", true) ||
                            url.startsWith("https://", true)
                        ) {
                            val before = sources.size
                            addSource(url)
                            if (sources.size > before) added++
                        }
                    }

                    setStatus(
                        if (sources.isEmpty()) {
                            "Website loaded, but no accessible media URL was found. The player may use protected, encrypted, or segmented streaming."
                        } else {
                            "Found ${sources.size} media URL(s). Playability still depends on the format and server."
                        }
                    )
                } catch (_: Exception) {
                    setStatus("Website loaded, but the media list could not be read.")
                }
            }
        }

        @JavascriptInterface
        fun playbackStatus(message: String) {
            setStatus(message.take(220))
        }

        @JavascriptInterface
        fun returnToSite() {
            runOnUiThread { returnToWebsite() }
        }
    }

    private fun addSource(url: String) {
        if (!sources.add(url)) return

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(9), dp(7), dp(9), dp(7))
            background = rounded(PANEL, 9)
        }

        val kind = when {
            isHlsUrl(url) -> "HLS PLAYLIST"
            isDashUrl(url) -> "DASH MANIFEST"
            else -> "MEDIA URL — format not verified"
        }

        card.addView(TextView(this).apply {
            text = kind
            setTextColor(ACCENT)
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
        })
        card.addView(TextView(this).apply {
            text = url
            setTextColor(TEXT)
            textSize = 11f
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(3), 0, 0)
        })

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val copy = button("Copy URL", PANEL_LIGHT, TEXT)
        copy.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Video URL", url))
            Toast.makeText(this, "Media URL copied", Toast.LENGTH_SHORT).show()
        }
        actions.addView(copy, LinearLayout.LayoutParams(0, dp(34), 1f).apply {
            rightMargin = dp(4)
        })

        val play = button("Play", PANEL_LIGHT, TEXT)
        play.setOnClickListener { playMedia(url) }
        actions.addView(play, LinearLayout.LayoutParams(0, dp(34), 1f).apply {
            rightMargin = dp(4)
        })

        val downloadLabel = if (isHlsUrl(url)) "Download HLS" else "Download"
        val download = button(downloadLabel, ACCENT, BG)
        download.setOnClickListener { beginDownload(url) }
        actions.addView(download, LinearLayout.LayoutParams(0, dp(34), 1f))

        card.addView(actions, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(34)
        ).apply { topMargin = dp(6) })

        results.addView(card, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(5) })
    }

    private fun playMedia(url: String) {
        if (isDashUrl(url)) {
            setStatus("DASH playback is not built into this player. The website's own player may support it.")
            return
        }

        val pageBase = lastWebsiteUrl ?: webView.url ?: url
        val safeUrl = url
            .replace("&", "&amp;")
            .replace("\"", "&quot;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")

        val html = """
            <!doctype html>
            <html>
            <head>
              <meta name="viewport" content="width=device-width, initial-scale=1, maximum-scale=1">
              <style>
                html, body { margin:0; padding:0; width:100%; height:100%; background:#000; color:#fff; font-family:sans-serif; }
                .wrap { display:flex; flex-direction:column; height:100%; justify-content:center; }
                video { width:100%; max-height:88vh; background:#000; }
                .bar { padding:12px; text-align:center; }
                button { border:0; border-radius:8px; padding:10px 18px; background:#9bb2ff; color:#101522; font-size:15px; }
                p { font-size:13px; color:#bbb; }
              </style>
            </head>
            <body>
              <div class="wrap">
                <video id="ttsVideo" controls playsinline preload="metadata" src="$safeUrl"></video>
                <div class="bar">
                  <button onclick="AndroidVideo.returnToSite()">Back to website</button>
                  <p id="message">If playback does not start, this format may not be supported by Android WebView.</p>
                </div>
              </div>
              <script>
                const v = document.getElementById('ttsVideo');
                v.addEventListener('canplay', function() {
                  document.getElementById('message').textContent = 'Video is ready to play.';
                  AndroidVideo.playbackStatus('Video stream is ready. Press Play in the controls.');
                });
                v.addEventListener('error', function() {
                  document.getElementById('message').textContent = 'Playback failed. The URL may be expired, blocked, encrypted, or unsupported.';
                  AndroidVideo.playbackStatus('Playback failed: the server, stream format, or device codec may not be supported.');
                });
                v.addEventListener('playing', function() {
                  AndroidVideo.playbackStatus('Video is playing.');
                });
              </script>
            </body>
            </html>
        """.trimIndent()

        isStandalonePlayer = true
        setStatus("Opening media player…")
        webView.loadDataWithBaseURL(pageBase, html, "text/html", "UTF-8", null)
    }

    private fun returnToWebsite() {
        val site = lastWebsiteUrl
        isStandalonePlayer = false
        if (!site.isNullOrBlank()) {
            webView.loadUrl(site)
        } else if (webView.canGoBack()) {
            webView.goBack()
        } else {
            setStatus("No previously loaded webpage is available.")
        }
    }

    private fun beginDownload(url: String) {
        if (isDashUrl(url)) {
            setStatus("MPEG-DASH (.mpd) is detected but this downloader does not yet package DASH segments.")
            return
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingDownloadUrl = url
            requestPermissions(
                arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                REQUEST_WRITE_STORAGE
            )
            return
        }

        startDownload(url)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_WRITE_STORAGE) {
            val url = pendingDownloadUrl
            pendingDownloadUrl = null
            if (grantResults.isNotEmpty() &&
                grantResults[0] == PackageManager.PERMISSION_GRANTED &&
                url != null
            ) {
                startDownload(url)
            } else {
                setStatus("Storage permission was not granted.")
            }
        }
    }

    private fun startDownload(url: String) {
        if (downloadInProgress) {
            setStatus("A download is already running. Cancel it before starting another.")
            return
        }

        downloadInProgress = true
        downloadCancelled = false

        val pageReferer = lastWebsiteUrl ?: webView.url ?: url
        val userAgent = webView.settings.userAgentString

        setBusy(true)
        setStatus("Connecting to media server through Tor…")

        downloadExecutor.execute {
            var target: DownloadTarget? = null

            try {
                ensureDownloadActive()

                val firstResponse = executeWithRetry(
                    url = url,
                    userAgent = userAgent,
                    referer = pageReferer
                )

                firstResponse.use { response ->
                    if (!response.isSuccessful) {
                        throw IOException("Media server returned HTTP ${response.code}")
                    }

                    val body = response.body ?: throw IOException("Empty response body")
                    val mime = body.contentType()?.toString()?.lowercase(Locale.US).orEmpty()
                    val hls = isHlsUrl(url) ||
                        mime.contains("mpegurl") ||
                        mime.contains("vnd.apple.mpegurl")

                    if (hls) {
                        val playlistText = body.string()
                        downloadHls(
                            playlistUrl = response.request.url.toString(),
                            playlistText = playlistText,
                            pageReferer = pageReferer,
                            userAgent = userAgent
                        )
                        return@use
                    }

                    if (isDashUrl(url) || mime.contains("dash+xml")) {
                        throw IOException("MPEG-DASH streams are detected but not packaged by this version.")
                    }

                    if (mime.contains("text/html") ||
                        mime.contains("application/json") ||
                        mime.contains("text/xml")
                    ) {
                        throw IOException("The server returned a webpage or data response, not a video. The link may have expired or require a login session.")
                    }

                    val extension = chooseExtension(url, mime)
                    val finalMime = chooseMime(extension, mime)
                    val fileName = "TTS-${System.currentTimeMillis()}.$extension"
                    target = createDownloadTarget(fileName, finalMime)

                    val total = body.contentLength()
                    target!!.output.use { output ->
                        body.byteStream().use { input ->
                            val buffer = ByteArray(32 * 1024)
                            var received = 0L
                            var lastUpdate = 0L

                            while (true) {
                                ensureDownloadActive()
                                val count = input.read(buffer)
                                if (count < 0) break

                                output.write(buffer, 0, count)
                                received += count

                                val now = System.currentTimeMillis()
                                if (now - lastUpdate >= 500) {
                                    lastUpdate = now
                                    val progress = if (total > 0) {
                                        "${(received * 100 / total).coerceIn(0, 100)}%"
                                    } else {
                                        "${received / 1024} KB"
                                    }
                                    setStatus("Downloading ${target!!.fileName} · $progress")
                                }
                            }
                            output.flush()
                        }
                    }

                    publishDownloadTarget(target!!)
                    setStatus("Download complete: ${target!!.fileName} · saved in Downloads")
                    target = null
                }
            } catch (e: Exception) {
                target?.let { cleanupDownloadTarget(it) }
                val message = when {
                    downloadCancelled || e.message?.contains("cancel", true) == true ->
                        "Download cancelled."
                    e.message?.contains("Host unreachable", true) == true ->
                        "Tor cannot reach this media host. It may be offline or temporarily unreachable."
                    e.message?.contains("SOCKS", true) == true ->
                        "Tor SOCKS connection failed: ${e.message}. Check that Orbot is connected."
                    e.message?.contains("encrypted", true) == true ->
                        e.message ?: "This stream is encrypted and cannot be downloaded by this app."
                    else ->
                        "Download failed: ${e.message ?: e.javaClass.simpleName}"
                }
                setStatus(message)
            } finally {
                activeCall = null
                downloadInProgress = false
                downloadCancelled = false
                setBusy(false)
            }
        }
    }

    private fun downloadHls(
        playlistUrl: String,
        playlistText: String,
        pageReferer: String,
        userAgent: String
    ) {
        setStatus("Reading HLS playlist…")
        val plan = resolveHlsPlaylist(
            playlistUrl = playlistUrl,
            playlistText = playlistText,
            pageReferer = pageReferer,
            userAgent = userAgent,
            depth = 0
        )

        if (plan.unsupportedReason != null) throw IOException(plan.unsupportedReason)
        if (plan.encrypted) {
            throw IOException("This HLS playlist is encrypted. Encrypted or DRM-protected streams are not downloaded.")
        }
        if (plan.segmentUrls.isEmpty()) {
            throw IOException("The HLS playlist contains no downloadable media segments.")
        }

        val isFragmentedMp4 = plan.initSegmentUrl != null
        val extension = if (isFragmentedMp4) "mp4" else "ts"
        val mime = if (isFragmentedMp4) "video/mp4" else "video/mp2t"
        val fileName = "TTS-${System.currentTimeMillis()}.$extension"
        val target = createDownloadTarget(fileName, mime)

        try {
            target.output.use { output ->
                if (plan.initSegmentUrl != null) {
                    ensureDownloadActive()
                    setStatus("Downloading HLS initialization segment…")
                    copyResponseToOutput(
                        plan.initSegmentUrl,
                        referer = playlistUrl,
                        userAgent = userAgent,
                        output = output
                    )
                }

                plan.segmentUrls.forEachIndexed { index, segmentUrl ->
                    ensureDownloadActive()
                    setStatus("Downloading HLS segment ${index + 1}/${plan.segmentUrls.size}…")
                    copyResponseToOutput(
                        segmentUrl,
                        referer = playlistUrl,
                        userAgent = userAgent,
                        output = output
                    )
                }
                output.flush()
            }

            publishDownloadTarget(target)
            setStatus("HLS download complete: $fileName · saved in Downloads")
        } catch (e: Exception) {
            cleanupDownloadTarget(target)
            throw e
        }
    }

    private fun resolveHlsPlaylist(
        playlistUrl: String,
        playlistText: String,
        pageReferer: String,
        userAgent: String,
        depth: Int
    ): HlsPlan {
        if (depth > 3) throw IOException("HLS playlist nesting is too deep.")
        val lines = playlistText.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.isEmpty() || lines.first() != "#EXTM3U") {
            throw IOException("The server response is not a valid HLS playlist.")
        }

        val variants = mutableListOf<Pair<Long, String>>()
        var pendingBandwidth: Long? = null

        for (line in lines) {
            if (line.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) {
                val bandwidth = Regex("""(?:AVERAGE-BANDWIDTH|BANDWIDTH)=(\d+)""")
                    .find(line)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
                pendingBandwidth = bandwidth
            } else if (!line.startsWith("#") && pendingBandwidth != null) {
                variants.add(pendingBandwidth!! to resolveUrl(playlistUrl, line))
                pendingBandwidth = null
            }
        }

        if (variants.isNotEmpty()) {
            val selected = variants.maxByOrNull { it.first }?.second
                ?: variants.first().second
            setStatus("Selecting the highest-bandwidth HLS variant…")
            val response = executeWithRetry(selected, userAgent, playlistUrl)
            val nestedText = response.use {
                if (!it.isSuccessful) throw IOException("HLS variant returned HTTP ${it.code}")
                it.body?.string() ?: throw IOException("Empty HLS variant playlist")
            }
            return resolveHlsPlaylist(
                selected, nestedText, pageReferer, userAgent, depth + 1
            )
        }

        var initUrl: String? = null
        var encrypted = false
        var unsupported: String? = null
        val segments = mutableListOf<String>()

        for (line in lines) {
            when {
                line.startsWith("#EXT-X-KEY", ignoreCase = true) -> {
                    val method = Regex("""METHOD=([^,]+)""")
                        .find(line)?.groupValues?.getOrNull(1)?.trim()?.trim('"')
                    if (!method.isNullOrBlank() && !method.equals("NONE", true)) {
                        encrypted = true
                    }
                }
                line.startsWith("#EXT-X-MAP", ignoreCase = true) -> {
                    if (line.contains("BYTERANGE", true)) {
                        unsupported = "HLS byte-range initialization segments are not supported yet."
                    }
                    val mapUri = Regex("""URI="([^"]+)"""")
                        .find(line)?.groupValues?.getOrNull(1)
                    if (mapUri != null) initUrl = resolveUrl(playlistUrl, mapUri)
                }
                line.startsWith("#EXT-X-BYTERANGE", ignoreCase = true) -> {
                    unsupported = "HLS byte-range playlists are not supported yet."
                }
                line.startsWith("#") -> Unit
                else -> segments.add(resolveUrl(playlistUrl, line))
            }
        }

        return HlsPlan(initUrl, segments, encrypted, unsupported)
    }

    private fun copyResponseToOutput(
        url: String,
        referer: String,
        userAgent: String,
        output: OutputStream
    ) {
        val response = executeWithRetry(url, userAgent, referer)
        response.use {
            if (!it.isSuccessful) {
                throw IOException("HLS media server returned HTTP ${it.code}")
            }
            val body = it.body ?: throw IOException("Empty HLS segment")
            body.byteStream().use { input ->
                val buffer = ByteArray(32 * 1024)
                while (true) {
                    ensureDownloadActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                }
            }
        }
    }

    private fun executeWithRetry(
        url: String,
        userAgent: String,
        referer: String
    ): Response {
        var lastError: IOException? = null

        for (attempt in 1..MAX_CONNECT_ATTEMPTS) {
            ensureDownloadActive()

            val requestBuilder = Request.Builder()
                .url(url)
                .get()
                .header("User-Agent", userAgent)
                .header("Referer", referer)

            // Only send cookies that Android has for this exact media URL/host.
            val cookies = CookieManager.getInstance().getCookie(url)
            if (!cookies.isNullOrBlank()) {
                requestBuilder.header("Cookie", cookies)
            }

            val call = httpClient.newCall(requestBuilder.build())
            activeCall = call

            try {
                val response = call.execute()
                if ((response.code == 429 || response.code in 500..599) &&
                    attempt < MAX_CONNECT_ATTEMPTS
                ) {
                    response.close()
                    setStatus("Media server returned HTTP ${response.code}. Retrying (${attempt + 1}/$MAX_CONNECT_ATTEMPTS)…")
                    Thread.sleep(attempt * 1200L)
                    continue
                }
                return response
            } catch (e: IOException) {
                lastError = e
                if (downloadCancelled || call.isCanceled()) {
                    throw IOException("Download cancelled")
                }
                if (attempt < MAX_CONNECT_ATTEMPTS) {
                    setStatus("Media server unavailable through Tor. Retrying (${attempt + 1}/$MAX_CONNECT_ATTEMPTS)…")
                    try {
                        Thread.sleep(attempt * 1200L)
                    } catch (interrupted: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw IOException("Download cancelled")
                    }
                }
            }
        }

        throw lastError ?: IOException("Could not connect to the media server.")
    }

    private fun ensureDownloadActive() {
        if (downloadCancelled || Thread.currentThread().isInterrupted) {
            throw IOException("Download cancelled")
        }
    }

    private fun createDownloadTarget(fileName: String, mimeType: String): DownloadTarget {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }

            val uri = contentResolver.insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
            ) ?: throw IOException("Could not create file in Downloads")

            val output = contentResolver.openOutputStream(uri)
            if (output == null) {
                contentResolver.delete(uri, null, null)
                throw IOException("Could not open destination file")
            }
            DownloadTarget(fileName, mimeType, output, uri = uri)
        } else {
            val folder = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS
            )
            if (!folder.exists() && !folder.mkdirs()) {
                throw IOException("Could not create Downloads folder")
            }
            val file = File(folder, fileName)
            DownloadTarget(fileName, mimeType, FileOutputStream(file), file = file)
        }
    }

    private fun publishDownloadTarget(target: DownloadTarget) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && target.uri != null) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            contentResolver.update(target.uri, values, null, null)
        }
    }

    private fun cleanupDownloadTarget(target: DownloadTarget) {
        try {
            target.uri?.let { contentResolver.delete(it, null, null) }
        } catch (_: Exception) {
        }
        try {
            target.file?.let { if (it.exists()) it.delete() }
        } catch (_: Exception) {
        }
    }

    private fun chooseExtension(url: String, mime: String): String {
        val path = try {
            URI(url).path.orEmpty().lowercase(Locale.US)
        } catch (_: Exception) {
            url.substringBefore("?").lowercase(Locale.US)
        }

        val fromUrl = listOf("mp4", "webm", "mov", "m4v", "3gp", "mkv", "ts")
            .firstOrNull { path.endsWith(".$it") }

        return when {
            mime.contains("webm") -> "webm"
            mime.contains("quicktime") -> "mov"
            mime.contains("mp2t") -> "ts"
            mime.contains("3gpp") -> "3gp"
            mime.contains("x-matroska") -> "mkv"
            fromUrl != null -> fromUrl
            else -> "mp4"
        }
    }

    private fun chooseMime(extension: String, serverMime: String): String {
        if (serverMime.startsWith("video/")) return serverMime.substringBefore(";")
        return when (extension) {
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "m4v", "mp4" -> "video/mp4"
            "3gp" -> "video/3gpp"
            "mkv" -> "video/x-matroska"
            "ts" -> "video/mp2t"
            else -> "application/octet-stream"
        }
    }

    private fun resolveUrl(base: String, reference: String): String {
        return try {
            URI(base).resolve(reference).toString()
        } catch (e: Exception) {
            throw IOException("Could not resolve HLS media URL: $reference")
        }
    }

    private fun isHlsUrl(url: String): Boolean {
        val clean = url.substringBefore("?").substringBefore("#")
        return clean.endsWith(".m3u8", true)
    }

    private fun isDashUrl(url: String): Boolean {
        val clean = url.substringBefore("?").substringBefore("#")
        return clean.endsWith(".mpd", true)
    }

    override fun onBackPressed() {
        if (fullscreenVideoView != null) {
            hideFullscreenVideo()
        } else if (isStandalonePlayer) {
            returnToWebsite()
        } else if (::webView.isInitialized && webView.canGoBack()) {
            webView.goBack()
        } else {
            super.onBackPressed()
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        downloadCancelled = true
        activeCall?.cancel()
        downloadExecutor.shutdownNow()

        if (fullscreenVideoView != null) {
            hideFullscreenVideo()
        }
        if (::webView.isInitialized) {
            webView.stopLoading()
            webView.destroy()
        }
        super.onDestroy()
    }
}
