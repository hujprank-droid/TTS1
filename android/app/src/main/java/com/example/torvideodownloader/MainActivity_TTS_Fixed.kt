package com.example.torvideodownloader

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature

import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request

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

    private val sources = linkedSetOf<String>()
    private val downloadExecutor = Executors.newSingleThreadExecutor()

    @Volatile
    private var activeCall: Call? = null

    private var pendingDownloadUrl: String? = null

    companion object {
        private const val REQUEST_WRITE_STORAGE = 4102
        private const val TOR_SOCKS_PROXY = "socks://127.0.0.1:9050"
    }

    // OkHttp video downloads now use Orbot's local SOCKS proxy.
    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .proxy(
                Proxy(
                    Proxy.Type.SOCKS,
                    InetSocketAddress("127.0.0.1", 9050)
                )
            )
            .connectTimeout(45, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(45, TimeUnit.SECONDS)
            .build()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        )

        window.statusBarColor = Color.rgb(17, 17, 24)
        window.navigationBarColor = Color.rgb(17, 17, 24)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(8))
            setBackgroundColor(Color.rgb(17, 17, 24))
        }

        fun makeText(value: String, size: Float) =
            TextView(this).apply {
                text = value
                textSize = size
                setTextColor(Color.WHITE)
            }

        root.addView(makeText("TTS", 21f))

        root.addView(
            makeText(
                "Load a video page through Tor and inspect accessible media.",
                13f
            )
        )

        urlInput = EditText(this).apply {
            hint = "Paste video page URL"
            setHintTextColor(Color.LTGRAY)
            setTextColor(Color.WHITE)
            setSingleLine(true)
            inputType =
                android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_URI
            isFocusable = true
            isFocusableInTouchMode = true
        }

        root.addView(urlInput)

        root.addView(Button(this).apply {
            text = "Load webpage & detect video"
            setOnClickListener { loadPage() }
        })

        status = makeText(
            "Tor: Connect Orbot and make sure its SOCKS proxy is running.",
            13f
        )

        root.addView(status)

        root.addView(Button(this).apply {
            text = "Cancel current download"
            setOnClickListener {
                activeCall?.cancel()
                status.text = "Cancelling download…"
            }
        })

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

            CookieManager.getInstance()
                .setAcceptThirdPartyCookies(this, true)

            webChromeClient = WebChromeClient()

            webViewClient = object : WebViewClient() {

                override fun onPageStarted(
                    view: WebView?,
                    url: String?,
                    favicon: android.graphics.Bitmap?
                ) {
                    status.text = "Loading webpage through Tor…"
                }

                override fun onPageFinished(
                    view: WebView?,
                    url: String?
                ) {
                    status.text = "Page loaded. Inspecting player…"
                    inspectPage()
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    if (request?.isForMainFrame == true) {
                        status.text =
                            "Page error: ${error?.description ?: "Unable to load page"}"
                    }
                }
            }

            addJavascriptInterface(SourceBridge(), "AndroidVideo")
        }

        root.addView(
            webView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )

        root.addView(makeText("Detected media sources", 15f))

        results = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(2), dp(4), dp(2))
        }

        val resultsScroll = ScrollView(this).apply {
            isFillViewport = true

            addView(
                results,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }

        root.addView(
            resultsScroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(110)
            )
        )

        setContentView(root)
    }

    // Configure WebView to use Orbot's SOCKS proxy.
    private fun configureTorProxy(onReady: () -> Unit) {

        if (!WebViewFeature.isFeatureSupported(
                WebViewFeature.PROXY_OVERRIDE
            )
        ) {
            status.text =
                "Your WebView does not support proxy configuration. Update Android System WebView."
            return
        }

        try {

            val proxyConfig = ProxyConfig.Builder()
                .addProxyRule(TOR_SOCKS_PROXY)
                .build()

            ProxyController.getInstance().setProxyOverride(
                proxyConfig,

                Executor { command ->
                    runOnUiThread {
                        command.run()
                    }
                },

                Runnable {
                    if (!isFinishing && !isDestroyed) {
                        onReady()
                    }
                }
            )

        } catch (e: Exception) {
            status.text =
                "Tor proxy configuration failed: ${e.message}"
        }
    }

    private fun loadPage() {

        val url = urlInput.text.toString().trim()

        if (!url.startsWith("http://", true) &&
            !url.startsWith("https://", true)
        ) {
            status.text = "Enter a valid webpage URL."
            return
        }

        sources.clear()
        results.removeAllViews()

        status.text = "Configuring Tor SOCKS5 proxy…"

        configureTorProxy {
            status.text = "Connecting to website through Tor…"
            webView.loadUrl(url)
        }
    }

    private fun inspectPage() {

        val js = """
            (function() {
              const found = new Set();

              document.querySelectorAll('video').forEach(v => {
                if (v.currentSrc) found.add(v.currentSrc);
                if (v.src) found.add(v.src);

                v.querySelectorAll('source').forEach(s => {
                  if (s.src) found.add(s.src);
                });
              });

              document.querySelectorAll('source').forEach(s => {
                if (s.src) found.add(s.src);
              });

              performance.getEntriesByType('resource').forEach(r => {
                if (/\.(mp4|webm|m3u8)(\?|$)/i.test(r.name)) {
                  found.add(r.name);
                }
              });

              if (window.AndroidVideo && AndroidVideo.report) {
                AndroidVideo.report(JSON.stringify(Array.from(found)));
              }
            })();
        """.trimIndent()

        webView.evaluateJavascript(js, null)
    }

    inner class SourceBridge {

        @JavascriptInterface
        fun report(json: String) {

            runOnUiThread {

                val found = Regex("\"(https?://[^\"\\\\]+)\"")
                    .findAll(json)
                    .map { it.groupValues[1] }
                    .toList()

                found.forEach { addSource(it) }

                status.text = if (found.isEmpty()) {
                    "Page loaded. No direct media URL detected; player may use protected or unsupported streaming."
                } else {
                    "Found ${found.size} accessible media source(s)."
                }
            }
        }
    }

    private fun addSource(url: String) {

        if (!sources.add(url)) return

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(5), 0, dp(5))
        }

        row.addView(TextView(this).apply {
            text = url.take(110) +
                if (url.length > 110) "…" else ""

            setTextColor(Color.LTGRAY)
            textSize = 12f
        })

        row.addView(Button(this).apply {
            text = "Download source"
            setOnClickListener {
                beginDownload(url)
            }
        })

        results.addView(row)
    }

    private fun beginDownload(url: String) {

        if (url.substringBefore("?").endsWith(".m3u8", true)) {
            status.text =
                "This is an HLS playlist (.m3u8). This version downloads direct MP4/WebM files only."
            return
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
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
        super.onRequestPermissionsResult(
            requestCode,
            permissions,
            grantResults
        )

        if (requestCode == REQUEST_WRITE_STORAGE) {

            val url = pendingDownloadUrl
            pendingDownloadUrl = null

            if (grantResults.isNotEmpty() &&
                grantResults[0] == PackageManager.PERMISSION_GRANTED &&
                url != null
            ) {
                startDownload(url)
            } else {
                status.text = "Storage permission was not granted."
            }
        }
    }

    // Existing downloader, with the SOCKS-configured httpClient above.
    private fun startDownload(url: String) {

        if (activeCall != null) {
            status.text =
                "A download is already running. Cancel it before starting another."
            return
        }

        val referer = webView.url ?: url
        val userAgent = webView.settings.userAgentString
        val cookieHeader = CookieManager.getInstance().getCookie(url)

        status.text = "Connecting through TTS network…"

        downloadExecutor.execute {

            var savedUri: Uri? = null
            var savedFile: File? = null

            try {

                val builder = Request.Builder()
                    .url(url)
                    .get()
                    .header("User-Agent", userAgent)
                    .header("Referer", referer)

                if (!cookieHeader.isNullOrBlank()) {
                    builder.header("Cookie", cookieHeader)
                }

                val call = httpClient.newCall(builder.build())
                activeCall = call

                call.execute().use { response ->

                    if (!response.isSuccessful) {
                        throw IOException(
                            "Server returned HTTP ${response.code}"
                        )
                    }

                    val body = response.body
                        ?: throw IOException("Empty response body")

                    val mime =
                        body.contentType()?.toString() ?: "video/mp4"

                    val lowerMime = mime.lowercase()

                    if (lowerMime.contains("text/html") ||
                        lowerMime.contains("application/json")
                    ) {
                        throw IOException(
                            "Server returned a webpage, not a video file. The media link may require a player session."
                        )
                    }

                    val extension = when {
                        lowerMime.contains("webm") -> "webm"
                        lowerMime.contains("quicktime") -> "mov"
                        else -> "mp4"
                    }

                    val fileName =
                        "TTS-${System.currentTimeMillis()}.$extension"

                    val total = body.contentLength()

                    val output = if (
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                    ) {

                        val values = ContentValues().apply {
                            put(
                                MediaStore.Downloads.DISPLAY_NAME,
                                fileName
                            )

                            put(
                                MediaStore.Downloads.MIME_TYPE,
                                mime
                            )

                            put(
                                MediaStore.Downloads.RELATIVE_PATH,
                                Environment.DIRECTORY_DOWNLOADS
                            )

                            put(
                                MediaStore.Downloads.IS_PENDING,
                                1
                            )
                        }

                        val uri = contentResolver.insert(
                            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                            values
                        ) ?: throw IOException(
                            "Could not create file in Downloads"
                        )

                        savedUri = uri

                        contentResolver.openOutputStream(uri)
                            ?: throw IOException(
                                "Could not open destination file"
                            )

                    } else {

                        val folder =
                            Environment.getExternalStoragePublicDirectory(
                                Environment.DIRECTORY_DOWNLOADS
                            )

                        if (!folder.exists() && !folder.mkdirs()) {
                            throw IOException(
                                "Could not create Downloads folder"
                            )
                        }

                        val file = File(folder, fileName)
                        savedFile = file

                        FileOutputStream(file)
                    }

                    output.use { out ->

                        body.byteStream().use { input ->

                            val buffer = ByteArray(32 * 1024)

                            var received = 0L
                            var lastUpdate = 0L

                            while (true) {

                                if (call.isCanceled()) {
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

                                    runOnUiThread {
                                        status.text =
                                            "Downloading… $progress"
                                    }
                                }
                            }

                            out.flush()
                        }
                    }

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {

                        val values = ContentValues().apply {
                            put(MediaStore.Downloads.IS_PENDING, 0)
                        }

                        contentResolver.update(
                            savedUri!!,
                            values,
                            null,
                            null
                        )
                    }

                    runOnUiThread {
                        status.text =
                            "Download complete: $fileName (Downloads folder)"
                    }
                }

            } catch (e: Exception) {

                savedUri?.let {
                    try {
                        contentResolver.delete(it, null, null)
                    } catch (_: Exception) {
                    }
                }

                savedFile?.let {
                    if (it.exists()) it.delete()
                }

                val message =
                    e.message ?: e.javaClass.simpleName

                runOnUiThread {
                    status.text = "Download failed: $message"
                }

            } finally {
                activeCall = null
            }
        }
    }

    private fun dp(value: Int): Int {
        return (
            value * resources.displayMetrics.density
        ).toInt()
    }

    override fun onDestroy() {

        activeCall?.cancel()
        downloadExecutor.shutdownNow()

        webView.stopLoading()
        webView.destroy()

        super.onDestroy()
    }
}
