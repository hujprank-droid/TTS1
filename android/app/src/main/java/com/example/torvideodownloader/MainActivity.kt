package com.example.torvideodownloader

import android.app.Activity
import android.app.DownloadManager
import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Environment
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
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var urlInput: EditText
    private lateinit var status: TextView
    private lateinit var results: LinearLayout
    private lateinit var webView: WebView

    private val sources = linkedSetOf<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Let the Android keyboard resize the screen instead of covering the page.
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        window.statusBarColor = Color.rgb(17, 17, 24)
        window.navigationBarColor = Color.rgb(17, 17, 24)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(8))
            setBackgroundColor(Color.rgb(17, 17, 24))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        fun makeText(value: String, size: Float): TextView {
            return TextView(this).apply {
                text = value
                textSize = size
                setTextColor(Color.WHITE)
            }
        }

        root.addView(makeText("TTS", 21f))
        root.addView(
            makeText(
                "Load a video page through Tor and inspect accessible media.",
                13f
            )
        )

        urlInput = EditText(this).apply {
            hint = "Paste .onion video page URL"
            setHintTextColor(Color.LTGRAY)
            setTextColor(Color.WHITE)
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_URI
            isFocusable = true
            isFocusableInTouchMode = true
        }
        root.addView(
            urlInput,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        )

        val loadButton = Button(this).apply {
            text = "Load webpage & detect video"
            setOnClickListener { loadPage() }
        }
        root.addView(loadButton)

        status = makeText(
            "Tor: Connect Orbot in VPN mode and route this app through it.",
            13f
        )
        root.addView(
            status,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(4)
                bottomMargin = dp(4)
            }
        )

        // Create the WebView before adding it to the screen.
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

            webChromeClient = WebChromeClient()

            webViewClient = object : WebViewClient() {
                override fun onPageStarted(
                    view: WebView?,
                    url: String?,
                    favicon: android.graphics.Bitmap?
                ) {
                    status.text = "Loading webpage…"
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    status.text = "Page loaded. Inspecting player…"
                    inspectPage()
                }

                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    if (request?.isForMainFrame == true) {
                        status.text = "Page error: ${error?.description ?: "Unable to load page"}"
                    }
                }
            }

            addJavascriptInterface(SourceBridge(), "AndroidVideo")
        }

        // IMPORTANT: The WebView must occupy real screen space.
        // The old 1 x 1 pixel size made the loaded website invisible.
        root.addView(
            webView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )

        val resultsTitle = makeText("Detected media sources", 15f)
        root.addView(
            resultsTitle,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(6)
            }
        )

        results = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(2), dp(4), dp(2))
        }

        val resultsScroll = ScrollView(this).apply {
            isFillViewport = true
            addView(
                results,
                ScrollView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }

        // Keep the results panel compact so the webpage remains visible.
        root.addView(
            resultsScroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(112)
            )
        )

        setContentView(root)
    }

    private fun loadPage() {
        val url = urlInput.text.toString().trim()

        if (!url.startsWith("http://", ignoreCase = true) &&
            !url.startsWith("https://", ignoreCase = true)
        ) {
            status.text = "Enter a valid webpage URL."
            return
        }

        sources.clear()
        results.removeAllViews()
        status.text = "Loading. Ensure Orbot VPN is connected and includes this app."

        // Keep the keyboard available for login fields inside the webpage.
        webView.requestFocus(ViewGroup.FOCUS_DOWN)
        webView.loadUrl(url)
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
                    "Page loaded. No direct media URL detected; the player may use protected or unsupported streaming."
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
            text = url.take(110) + if (url.length > 110) "…" else ""
            setTextColor(Color.LTGRAY)
            textSize = 12f
        })

        row.addView(Button(this).apply {
            text = "Download source"
            setOnClickListener { download(url) }
        })

        results.addView(row)
    }

    private fun download(url: String) {
        if (url.substringBefore("?").endsWith(".m3u8", ignoreCase = true)) {
            status.text = "HLS playlist found. This version supports direct files only."
            return
        }

        try {
            val request = DownloadManager.Request(Uri.parse(url))
                .setTitle("Video download")
                .setDescription("Downloading accessible media")
                .setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                )
                .setDestinationInExternalPublicDir(
                    Environment.DIRECTORY_DOWNLOADS,
                    "TTS-${System.currentTimeMillis()}.mp4"
                )

            (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager)
                .enqueue(request)

            status.text = "Download queued. Check Android notifications."
        } catch (e: Exception) {
            status.text = "Download failed: ${e.message}"
        }
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    override fun onDestroy() {
        if (::webView.isInitialized) {
            webView.removeJavascriptInterface("AndroidVideo")
            webView.stopLoading()
            webView.destroy()
        }
        super.onDestroy()
    }
}
