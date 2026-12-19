package com.example.torvideodownloader

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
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

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MainActivity : Activity() {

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
    @Volatile private var mainFrameLoadError: String? = null
    private var pendingDownloadUrl: String? = null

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
        // Resize the app above the Android keyboard instead of letting the keyboard
        // cover the browser. Keep the URL field/browser usable while the IME is open.
        window.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
        )
        window.statusBarColor = BG
        window.navigationBarColor = BG

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(15), dp(10), dp(15), dp(9))
            setBackgroundColor(BG)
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
        root.addView(header)

        val inputPanel = panel().apply { setPadding(dp(12), dp(11), dp(12), dp(12)) }
        inputPanel.addView(label("VIDEO PAGE"))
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
        }
        inputPanel.addView(urlInput, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(46)
        ).apply { topMargin = dp(7) })

        loadButton = button("Load page & find videos", ACCENT, BG)
        inputPanel.addView(loadButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(44)
        ).apply { topMargin = dp(9) })
        loadButton.setOnClickListener { loadPage() }
        root.addView(inputPanel)

        val statusPanel = panel().apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(11), dp(9), dp(11), dp(9))
        }
        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleSmall).apply {
            visibility = View.GONE
            indeterminateTintList = android.content.res.ColorStateList.valueOf(ACCENT)
        }
        statusPanel.addView(progressBar, LinearLayout.LayoutParams(dp(19), dp(19)))
        status = TextView(this).apply {
            text = "Connect Orbot, then load a video page."
            textSize = 12f
            setTextColor(MUTED)
            setPadding(dp(8), 0, 0, 0)
        }
        statusPanel.addView(status, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ))
        root.addView(statusPanel, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(9) })

        root.addView(label("BROWSER"), LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10); bottomMargin = dp(5) })

        webView = WebView(this).apply {
            setBackgroundColor(Color.WHITE)
            isFocusable = true
            isFocusableInTouchMode = true
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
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
            webChromeClient = WebChromeClient()

            webViewClient = object : WebViewClient() {
                override fun onPageStarted(
                    view: WebView?, url: String?, favicon: android.graphics.Bitmap?
                ) {
                    mainFrameLoadError = null
                    setBusy(true)
                    setStatus("Loading page through Tor…")
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    setBusy(false)

                    // WebView may call onPageFinished for its own "Webpage not available"
                    // error page. Never scan that error page or report it as a success.
                    val loadError = mainFrameLoadError
                    if (loadError != null) {
                        setStatus("Page did not load: $loadError")
                        return
                    }

                    setStatus("Website loaded. Checking for video sources…")
                    installKeyboardAssist()
                    inspectPage()
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    if (request?.isForMainFrame == true) {
                        val description = error?.description?.toString()
                            ?: "Unable to reach the website"
                        mainFrameLoadError = description
                        setBusy(false)
                        setStatus("Page did not load: $description")
                    }
                }

                @Suppress("DEPRECATION")
                override fun onReceivedError(
                    view: WebView?, errorCode: Int, description: String?, failingUrl: String?
                ) {
                    // Compatibility callback for older Android WebView versions.
                    // The modern callback above handles main-frame errors on supported versions.
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
                        val message = description ?: "Unable to reach the website (error $errorCode)"
                        mainFrameLoadError = message
                        setBusy(false)
                        setStatus("Page did not load: $message")
                    }
                }

                override fun onReceivedHttpError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    errorResponse: WebResourceResponse?
                ) {
                    if (request?.isForMainFrame == true) {
                        val code = errorResponse?.statusCode
                        val reason = errorResponse?.reasonPhrase ?: "HTTP error"
                        val message = "Website returned HTTP ${code ?: ""} $reason".trim()
                        mainFrameLoadError = message
                        setBusy(false)
                        setStatus("Page did not load: $message")
                    }
                }
            }

            addJavascriptInterface(SourceBridge(), "AndroidVideo")
        }

        root.addView(webView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        val mediaHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(9), dp(2), dp(5))
        }
        mediaHeader.addView(label("DETECTED MEDIA"), LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        ))
        mediaHeader.addView(TextView(this).apply {
            text = "Copy links to test in Tor Browser"
            textSize = 10f
            setTextColor(MUTED)
        })
        root.addView(mediaHeader)

        results = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(3))
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(results, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(112)
        ))

        val cancel = button("Cancel current download", PANEL_LIGHT, TEXT)
        cancel.setOnClickListener {
            val call = activeCall
            if (call != null) {
                call.cancel()
                setStatus("Cancelling download…")
            } else {
                setStatus("There is no active download.")
            }
        }
        root.addView(cancel, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(40)
        ).apply { topMargin = dp(7) })

        setContentView(root)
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
            if (!::progressBar.isInitialized || !::loadButton.isInitialized) return@runOnUiThread
            progressBar.visibility = if (value) View.VISIBLE else View.GONE
            loadButton.isEnabled = !value
            loadButton.alpha = if (value) 0.6f else 1f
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
            setStatus("This Android System WebView does not support proxy override. Update Android System WebView and try again.")
            return
        }
        try {
            val config = ProxyConfig.Builder().addProxyRule(TOR_SOCKS_PROXY).build()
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
        mainFrameLoadError = null
        setBusy(true)
        setStatus("Preparing Tor connection…")
        configureTorProxy {
            setStatus("Connecting to website through Tor…")
            webView.loadUrl(url)
        }
    }

    private fun installKeyboardAssist() {
        // Many sites use fixed-height containers. When the Android keyboard opens,
        // bring the active username/password/CAPTCHA field above it.
        val js = """
            (function() {
              if (window.__ttsKeyboardAssistInstalled) return;
              window.__ttsKeyboardAssistInstalled = true;

              // Prevent browsers from showing an empty required field as an error
              // merely because it received focus. Real validation on form submit
              // remains enabled; fields explicitly marked aria-invalid are untouched.
              var validationStyle = document.createElement('style');
              validationStyle.id = 'tts-neutral-invalid-focus';
              validationStyle.textContent = `
                input:focus:invalid:not([aria-invalid="true"]),
                textarea:focus:invalid:not([aria-invalid="true"]),
                select:focus:invalid:not([aria-invalid="true"]) {
                  border-color: #888888 !important;
                  outline-color: #888888 !important;
                  box-shadow: none !important;
                  background-color: inherit !important;
                }
              `;
              (document.head || document.documentElement).appendChild(validationStyle);

              function revealFocusedField() {
                var el = document.activeElement;
                if (!el) return;
                var tag = (el.tagName || '').toLowerCase();
                var editable = tag === 'input' || tag === 'textarea' ||
                    tag === 'select' || el.isContentEditable;
                if (!editable) return;

                setTimeout(function() {
                  try {
                    el.scrollIntoView({behavior: 'smooth', block: 'center', inline: 'nearest'});
                    if (window.scrollBy) {
                      var rect = el.getBoundingClientRect();
                      var visibleHeight = window.visualViewport
                        ? window.visualViewport.height : window.innerHeight;
                      if (rect.bottom > visibleHeight - 24) {
                        window.scrollBy(0, rect.bottom - visibleHeight + 40);
                      } else if (rect.top < 8) {
                        window.scrollBy(0, rect.top - 24);
                      }
                    }
                  } catch (e) {}
                }, 250);
              }

              document.addEventListener('focusin', revealFocusedField, true);
              if (window.visualViewport) {
                window.visualViewport.addEventListener('resize', revealFocusedField);
              }
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }

    private fun inspectPage() {
        val js = """
            (function() {
              const found = new Set();
              document.querySelectorAll('video').forEach(v => {
                if (v.currentSrc) found.add(v.currentSrc);
                if (v.src) found.add(v.src);
                v.querySelectorAll('source').forEach(s => { if (s.src) found.add(s.src); });
              });
              document.querySelectorAll('source').forEach(s => { if (s.src) found.add(s.src); });
              performance.getEntriesByType('resource').forEach(r => {
                if (/\.(mp4|webm|m3u8|mov)(\?|$)/i.test(r.name)) found.add(r.name);
              });
              if (window.AndroidVideo && AndroidVideo.report)
                AndroidVideo.report(JSON.stringify(Array.from(found)));
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }

    inner class SourceBridge {
        @JavascriptInterface
        fun report(json: String) {
            runOnUiThread {
                // A late JavaScript callback must not overwrite a main-frame failure.
                if (mainFrameLoadError != null) return@runOnUiThread

                val found = Regex("\"(https?://[^\"\\\\]+)\"")
                    .findAll(json).map { it.groupValues[1] }.toList()
                found.forEach { addSource(it) }
                setStatus(if (found.isEmpty()) {
                    "Website loaded, but no direct video link was found. The player may use protected or segmented streaming."
                } else {
                    "Found ${found.size} media source(s)."
                })
            }
        }
    }

    private fun addSource(url: String) {
        if (!sources.add(url)) return
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(9), dp(7), dp(9), dp(7))
            background = rounded(PANEL, 9)
        }
        card.addView(TextView(this).apply {
            text = url
            setTextColor(TEXT)
            textSize = 11f
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val copy = button("Copy URL", PANEL_LIGHT, TEXT)
        copy.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Video URL", url))
            Toast.makeText(this, "Video URL copied", Toast.LENGTH_SHORT).show()
        }
        actions.addView(copy, LinearLayout.LayoutParams(0, dp(34), 1f).apply {
            rightMargin = dp(5)
        })
        val download = button("Download", ACCENT, BG)
        download.setOnClickListener { beginDownload(url) }
        actions.addView(download, LinearLayout.LayoutParams(0, dp(34), 1f))
        card.addView(actions, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(34)
        ).apply { topMargin = dp(6) })
        results.addView(card, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(5) })
    }

    private fun beginDownload(url: String) {
        if (url.substringBefore("?").endsWith(".m3u8", true)) {
            setStatus("This is an HLS playlist (.m3u8). This version downloads direct video files only.")
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingDownloadUrl = url
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), REQUEST_WRITE_STORAGE)
            return
        }
        startDownload(url)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_WRITE_STORAGE) {
            val url = pendingDownloadUrl
            pendingDownloadUrl = null
            if (grantResults.isNotEmpty() &&
                grantResults[0] == PackageManager.PERMISSION_GRANTED && url != null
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
        val referer = webView.url ?: url
        val userAgent = webView.settings.userAgentString
        val cookieHeader = CookieManager.getInstance().getCookie(url)
        setStatus("Connecting to video server through Tor…")
        setBusy(true)

        downloadExecutor.execute {
            var savedUri: Uri? = null
            var savedFile: File? = null
            try {
                val request = Request.Builder().url(url).get()
                    .header("User-Agent", userAgent)
                    .header("Referer", referer)
                    .apply {
                        if (!cookieHeader.isNullOrBlank()) header("Cookie", cookieHeader)
                    }.build()

                var response: Response? = null
                var lastError: IOException? = null

                for (attempt in 1..MAX_CONNECT_ATTEMPTS) {
                    if (Thread.currentThread().isInterrupted) {
                        throw IOException("Download cancelled")
                    }
                    val call = httpClient.newCall(request)
                    activeCall = call
                    try {
                        response = call.execute()
                        lastError = null
                        break
                    } catch (e: IOException) {
                        lastError = e
                        if (call.isCanceled()) throw IOException("Download cancelled")
                        if (attempt < MAX_CONNECT_ATTEMPTS) {
                            setStatus("Video server connection failed. Retrying (${attempt + 1}/$MAX_CONNECT_ATTEMPTS)…")
                            Thread.sleep(attempt * 1200L)
                        }
                    }
                }
                if (response == null) {
                    throw lastError ?: IOException("Could not connect to video server.")
                }

                response.use { res ->
                    if (!res.isSuccessful) throw IOException("Video server returned HTTP ${res.code}")
                    val body = res.body ?: throw IOException("Empty response body")
                    val mime = body.contentType()?.toString() ?: "application/octet-stream"
                    val lowerMime = mime.lowercase()
                    if (lowerMime.contains("text/html") ||
                        lowerMime.contains("application/json") ||
                        lowerMime.contains("text/plain")
                    ) {
                        throw IOException("Server returned a webpage or text, not a video. The link may have expired or the server may require a session.")
                    }

                    val extension = when {
                        lowerMime.contains("webm") -> "webm"
                        lowerMime.contains("quicktime") -> "mov"
                        else -> "mp4"
                    }
                    val fileName = "TTS-${System.currentTimeMillis()}.$extension"
                    val total = body.contentLength()

                    val output = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val values = ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                            put(MediaStore.Downloads.MIME_TYPE, mime)
                            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                            put(MediaStore.Downloads.IS_PENDING, 1)
                        }
                        val uri = contentResolver.insert(
                            MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
                        ) ?: throw IOException("Could not create file in Downloads")
                        savedUri = uri
                        contentResolver.openOutputStream(uri)
                            ?: throw IOException("Could not open destination file")
                    } else {
                        val folder = Environment.getExternalStoragePublicDirectory(
                            Environment.DIRECTORY_DOWNLOADS
                        )
                        if (!folder.exists() && !folder.mkdirs()) {
                            throw IOException("Could not create Downloads folder")
                        }
                        val file = File(folder, fileName)
                        savedFile = file
                        FileOutputStream(file)
                    }

                    var received = 0L
                    output.use { out ->
                        body.byteStream().use { input ->
                            val buffer = ByteArray(32 * 1024)
                            var lastUpdate = 0L
                            while (true) {
                                if (activeCall?.isCanceled() == true) {
                                    throw IOException("Download cancelled")
                                }
                                val count = input.read(buffer)
                                if (count < 0) break
                                out.write(buffer, 0, count)
                                received += count
                                val now = System.currentTimeMillis()
                                if (now - lastUpdate >= 500) {
                                    lastUpdate = now
                                    val progress = if (total > 0) {
                                        "${(received * 100 / total).coerceIn(0, 100)}%"
                                    } else {
                                        "${received / 1024} KB"
                                    }
                                    setStatus("Downloading $fileName · $progress")
                                }
                            }
                            out.flush()
                        }
                    }

                    if (received == 0L) throw IOException("The server returned an empty video file.")

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val values = ContentValues().apply {
                            put(MediaStore.Downloads.IS_PENDING, 0)
                        }
                        contentResolver.update(savedUri!!, values, null, null)
                    }
                    setStatus("Download complete: $fileName · saved in Downloads")
                }
            } catch (e: Exception) {
                savedUri?.let {
                    try { contentResolver.delete(it, null, null) } catch (_: Exception) {}
                }
                savedFile?.let { if (it.exists()) it.delete() }
                val message = when {
                    e.message?.contains("Host unreachable", true) == true ->
                        "Tor cannot reach the video server. The onion server may be offline or temporarily unreachable."
                    e.message?.contains("cancel", true) == true ->
                        "Download cancelled."
                    e is InterruptedException ->
                        "Download cancelled."
                    else ->
                        "Download failed: ${e.message ?: e.javaClass.simpleName}"
                }
                setStatus(message)
            } finally {
                activeCall = null
                downloadInProgress = false
                setBusy(false)
            }
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        activeCall?.cancel()
        downloadExecutor.shutdownNow()
        if (::webView.isInitialized) {
            webView.stopLoading()
            webView.destroy()
        }
        super.onDestroy()
    }
}
