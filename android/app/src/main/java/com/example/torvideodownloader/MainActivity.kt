package com.example.torvideodownloader

import android.app.Activity
import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.*
import android.graphics.Color

class MainActivity : Activity() {
    private lateinit var urlInput: EditText
    private lateinit var status: TextView
    private lateinit var results: LinearLayout
    private lateinit var webView: WebView
    private val sources = linkedSetOf<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(17, 17, 24)
        window.navigationBarColor = Color.rgb(17, 17, 24)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(18, 22, 18, 12)
            setBackgroundColor(Color.rgb(17, 17, 24))
        }
        fun makeText(value: String, size: Float) = TextView(this).apply {
            text = value; textSize = size; setTextColor(Color.WHITE)
        }
        root.addView(makeText("TTS", 21f))
        root.addView(makeText("Load a video page through Tor and inspect accessible media.", 13f))
        urlInput = EditText(this).apply {
            hint = "Paste .onion video page URL"
            setHintTextColor(Color.LTGRAY); setTextColor(Color.WHITE); setSingleLine(true)
        }
        root.addView(urlInput)
        root.addView(Button(this).apply {
            text = "Load webpage & detect video"
            setOnClickListener { loadPage() }
        })
        status = makeText("Tor: Connect Orbot in VPN mode and route this app through it.", 13f)
        root.addView(status)
        root.addView(makeText("Detected media sources", 17f))
        results = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(this).apply { addView(results) },
            LinearLayout.LayoutParams(-1, 0, 1f))
        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    status.text = "Page loaded. Inspecting player…"
                    inspectPage()
                }
            }
            addJavascriptInterface(SourceBridge(), "AndroidVideo")
        }
        root.addView(webView, LinearLayout.LayoutParams(1, 1))
        setContentView(root)
    }

    private fun loadPage() {
        val url = urlInput.text.toString().trim()
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            status.text = "Enter a valid webpage URL."
            return
        }
        sources.clear(); results.removeAllViews()
        status.text = "Loading. Ensure Orbot VPN is connected and includes this app."
        webView.loadUrl(url)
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
                if (/\.(mp4|webm|m3u8)(\?|$)/i.test(r.name)) found.add(r.name);
              });
              AndroidVideo.report(JSON.stringify(Array.from(found)));
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }

    inner class SourceBridge {
        @JavascriptInterface fun report(json: String) {
            runOnUiThread {
                val found = Regex("\"(https?://[^\"\\\\]+)\"")
                    .findAll(json).map { it.groupValues[1] }.toList()
                found.forEach { addSource(it) }
                status.text = if (found.isEmpty())
                    "No direct media URL detected. Player may use protected or unsupported streaming."
                else "Found ${found.size} accessible media source(s)."
            }
        }
    }

    private fun addSource(url: String) {
        if (!sources.add(url)) return
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(0, 8, 0, 8)
        }
        row.addView(TextView(this).apply {
            text = url.take(110) + if (url.length > 110) "…" else ""
            setTextColor(Color.LTGRAY); textSize = 12f
        })
        row.addView(Button(this).apply {
            text = "Download source"
            setOnClickListener { download(url) }
        })
        results.addView(row)
    }

    private fun download(url: String) {
        if (url.substringBefore("?").endsWith(".m3u8", true)) {
            status.text = "HLS playlist found. This first version supports direct files only."
            return
        }
        try {
            val request = DownloadManager.Request(Uri.parse(url))
                .setTitle("Video download")
                .setDescription("Downloading accessible media")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS,
                    "TTS-${System.currentTimeMillis()}.mp4")
            (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
            status.text = "Download queued. Check Android notifications."
        } catch (e: Exception) {
            status.text = "Download failed: ${e.message}"
        }
    }
}
