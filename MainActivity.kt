package com.pocketbookstools.app

import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.WebResourceResponse
import android.widget.Toast
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.view.Gravity
import android.view.ViewGroup
import android.graphics.Color
import android.webkit.JsResult
import android.webkit.JsPromptResult
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import androidx.webkit.WebViewAssetLoader

class MainActivity : Activity() {
    private lateinit var webView: WebView
    private lateinit var assetLoader: WebViewAssetLoader
    private var fileChooser: ValueCallback<Array<Uri>>? = null
    private val fileChooserRequest = 4102
    @Volatile private var userAgent: String = "Mozilla/5.0 (Linux; Android) PocketBooksTools"
    private val appHost = "appassets.androidplatform.net"
    private val libraryDir by lazy { File(filesDir, "library").apply { mkdirs() } }
    private val netCacheDir by lazy { File(cacheDir, "netcache").apply { mkdirs() } }
    private val nativeLog = java.util.Collections.synchronizedList(ArrayList<String>())
    private var nativeFails = 0
    @Volatile private var nativeOffUntil = 0L

    private fun logNet(url: String, msg: String) {
        val host = try { Uri.parse(url).host } catch (_: Exception) { null }
        nativeLog.add("$host: $msg")
        while (nativeLog.size > 20) nativeLog.removeAt(0)
    }

    /* ---- In-app browser: websites and PDF links open on top of the app, never in another browser ---- */
    private var overlayRoot: FrameLayout? = null
    private var overlayWeb: WebView? = null

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    @Suppress("SetJavaScriptEnabled")
    private fun showInApp(url: String) {
        if (!url.startsWith("http", ignoreCase = true)) return
        val existing = overlayWeb
        if (existing != null) { existing.loadUrl(url); return }
        val root = FrameLayout(this)
        root.setBackgroundColor(Color.WHITE)
        root.fitsSystemWindows = true
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.gravity = Gravity.CENTER_VERTICAL
        bar.setBackgroundColor(0xFF1B1B2F.toInt())
        bar.setPadding(dp(8), dp(4), dp(8), dp(4))
        val back = Button(this)
        back.text = "‹ Back"
        back.setOnClickListener { overlayBack() }
        val title = TextView(this)
        title.setTextColor(Color.WHITE)
        title.maxLines = 1
        title.ellipsize = android.text.TextUtils.TruncateAt.END
        title.setPadding(dp(8), 0, dp(8), 0)
        val close = Button(this)
        close.text = "✕ Close"
        close.setOnClickListener { closeOverlay() }
        bar.addView(back, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        bar.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(close, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        val wv = WebView(this)
        with(wv.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            builtInZoomControls = true
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val sch = request?.url?.scheme?.lowercase()
                return !(sch == "http" || sch == "https" || sch == "about" || sch == "data" || sch == "blob")
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                title.text = view?.title ?: url ?: ""
            }
        }
        wv.setDownloadListener(downloadListener { wv.url })
        col.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        col.addView(wv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        addContentView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        overlayRoot = root
        overlayWeb = wv
        wv.loadUrl(url)
    }

    private fun overlayBack() {
        val w = overlayWeb ?: return
        if (w.canGoBack()) w.goBack() else closeOverlay()
    }

    private fun closeOverlay() {
        val r = overlayRoot
        val w = overlayWeb
        overlayRoot = null
        overlayWeb = null
        if (r != null) (r.parent as? ViewGroup)?.removeView(r)
        if (w != null) {
            w.stopLoading()
            w.destroy()
        }
    }

    /** Indian government sites (ncert.nic.in etc.) often send an incomplete certificate chain.
     *  Chrome/WebView repairs that itself, Android's HttpURLConnection does not. */
    private fun isGovHost(host: String?): Boolean {
        val h = host?.lowercase() ?: return false
        return h == "nic.in" || h.endsWith(".nic.in") || h == "gov.in" || h.endsWith(".gov.in")
    }

    private fun lenientTrust(): javax.net.ssl.SSLSocketFactory {
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        }
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf<TrustManager>(tm), SecureRandom())
        return ctx.socketFactory
    }

    @Suppress("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/library/", WebViewAssetLoader.InternalStoragePathHandler(this, libraryDir))
            .addPathHandler("/netcache/", WebViewAssetLoader.InternalStoragePathHandler(this, netCacheDir))
            .build()
        netCacheDir.listFiles()?.forEach { it.delete() }
        webView = WebView(this)
        setContentView(webView)
        userAgent = webView.settings.userAgentString ?: userAgent
        webView.addJavascriptInterface(LibraryBridge(), "PBTNative")

        with(webView.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = false
            allowContentAccess = true
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            cacheMode = WebSettings.LOAD_DEFAULT
            builtInZoomControls = true
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
        webView.webChromeClient = object : WebChromeClient() {
            // Without these, JavaScript confirm()/alert()/prompt() are silently cancelled on Android,
            // which is why Delete buttons did nothing.
            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                AlertDialog.Builder(this@MainActivity).setMessage(message)
                    .setPositiveButton("OK") { _, _ -> result?.confirm() }
                    .setOnCancelListener { result?.cancel() }.show()
                return true
            }

            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                AlertDialog.Builder(this@MainActivity).setMessage(message)
                    .setPositiveButton("OK") { _, _ -> result?.confirm() }
                    .setNegativeButton("Cancel") { _, _ -> result?.cancel() }
                    .setOnCancelListener { result?.cancel() }.show()
                return true
            }

            override fun onJsPrompt(view: WebView?, url: String?, message: String?, defaultValue: String?, result: JsPromptResult?): Boolean {
                val input = EditText(this@MainActivity)
                input.setText(defaultValue ?: "")
                AlertDialog.Builder(this@MainActivity).setMessage(message).setView(input)
                    .setPositiveButton("OK") { _, _ -> result?.confirm(input.text.toString()) }
                    .setNegativeButton("Cancel") { _, _ -> result?.cancel() }
                    .setOnCancelListener { result?.cancel() }.show()
                return true
            }

            override fun onShowFileChooser(
                view: WebView?, callback: ValueCallback<Array<Uri>>?, params: FileChooserParams?
            ): Boolean {
                fileChooser?.onReceiveValue(null)
                fileChooser = callback
                val intent = params?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                }
                return try {
                    startActivityForResult(intent, fileChooserRequest)
                    true
                } catch (_: Exception) {
                    fileChooser = null
                    Toast.makeText(this@MainActivity, "No file picker is available", Toast.LENGTH_SHORT).show()
                    false
                }
            }
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                assetLoader.shouldInterceptRequest(request.url)?.let { return it }
                return if (shouldProxy(request)) nativeFetch(request) else null
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val uri = request.url
                return when (uri.scheme?.lowercase()) {
                    "http", "https" ->
                        if (!request.isForMainFrame || uri.host.equals(appHost, ignoreCase = true)) false
                        else { showInApp(uri.toString()); true }
                    "file", "content", "about", "data" -> false
                    else -> try {
                        startActivity(Intent(Intent.ACTION_VIEW, uri)); true
                    } catch (_: Exception) {
                        Toast.makeText(this@MainActivity, "No app found to open this link", Toast.LENGTH_SHORT).show()
                        true
                    }
                }
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) {
                    Toast.makeText(this@MainActivity, "Page could not load. Check your internet connection and retry.", Toast.LENGTH_LONG).show()
                }
            }
        }
        webView.setDownloadListener(downloadListener { webView.url })
        if (savedInstanceState == null) webView.loadUrl("https://appassets.androidplatform.net/assets/index.html")
        else webView.restoreState(savedInstanceState)
    }

    private fun downloadListener(currentUrl: () -> String?) = DownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
        if (isPdf(url, contentDisposition, mimeType)) {
            savePdfToLibrary(url, contentDisposition, mimeType, userAgent, currentUrl(), overlayWeb != null)
            return@DownloadListener
        }
        try {
            val request = DownloadManager.Request(Uri.parse(url)).apply {
                setMimeType(mimeType)
                addRequestHeader("User-Agent", userAgent)
                CookieManager.getInstance().getCookie(url)?.let { addRequestHeader("Cookie", it) }
                setTitle(android.webkit.URLUtil.guessFileName(url, contentDisposition, mimeType))
                setDescription("Downloading with Pocket Books Tools")
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalPublicDir(
                    Environment.DIRECTORY_DOWNLOADS,
                    android.webkit.URLUtil.guessFileName(url, contentDisposition, mimeType)
                )
            }
            (getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
            Toast.makeText(this, "Download started. Check Downloads.", Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
            Toast.makeText(this, "Unable to start download. Open the source page and try again.", Toast.LENGTH_LONG).show()
        }
    }

    /* ---- Network: load cross-site data natively so CORS does not block books ---- */
    private fun shouldProxy(request: WebResourceRequest): Boolean {
        if (request.isForMainFrame) return false
        if (System.currentTimeMillis() < nativeOffUntil) return false
        val scheme = request.url.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false
        if (request.url.host.equals(appHost, ignoreCase = true)) return false
        if (!request.method.equals("GET", ignoreCase = true)) return false
        val accept = request.requestHeaders.entries
            .firstOrNull { it.key.equals("Accept", ignoreCase = true) }?.value ?: "*/*"
        if (accept.startsWith("image/") || accept.contains("text/html") || accept.startsWith("text/css")) return false
        return true
    }

    private fun openWithRedirects(
        start: String, headers: Map<String, String>,
        connectMs: Int = 8000, readMs: Int = 25000, lenientGov: Boolean = false
    ): HttpURLConnection {
        var url = URL(start)
        var hops = 0
        while (true) {
            val conn = url.openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            conn.connectTimeout = connectMs
            conn.readTimeout = readMs
            if (lenientGov && conn is HttpsURLConnection && isGovHost(url.host)) conn.sslSocketFactory = lenientTrust()
            for ((k, v) in headers) {
                val lk = k.lowercase()
                if (lk == "origin" || lk == "accept-encoding" || lk == "host") continue
                conn.setRequestProperty(k, v)
            }
            if (conn.getRequestProperty("User-Agent") == null) conn.setRequestProperty("User-Agent", userAgent)
            val code = conn.responseCode
            val location = conn.getHeaderField("Location")
            if (code in 300..399 && location != null && hops < 8) {
                conn.disconnect()
                url = URL(url, location)
                hops++
                continue
            }
            return conn
        }
    }

    private fun nativeFetch(request: WebResourceRequest): WebResourceResponse? {
        return try {
            val conn = openWithRedirects(request.url.toString(), request.requestHeaders)
            val code = conn.responseCode
            if (code >= 400 || code < 100 || code in 300..399) {
                // Let the WebView's own network stack try; many APIs already allow CORS.
                logNet(request.url.toString(), "HTTP $code")
                conn.disconnect()
                return null
            }
            nativeFails = 0
            val contentType = conn.contentType ?: "application/octet-stream"
            val mime = contentType.substringBefore(';').trim().ifEmpty { "application/octet-stream" }
            val charset = Regex("charset=([^;]+)", RegexOption.IGNORE_CASE)
                .find(contentType)?.groupValues?.get(1)?.trim()?.trim('"')
            val headers = HashMap<String, String>()
            for ((k, v) in conn.headerFields) {
                if (k == null || v.isNullOrEmpty()) continue
                val lk = k.lowercase()
                if (lk.startsWith("access-control-") || lk == "content-encoding" || lk == "content-length" ||
                    lk == "transfer-encoding" || lk == "set-cookie" || lk == "content-security-policy" ||
                    lk == "x-frame-options") continue
                headers[k] = v.joinToString(", ")
            }
            headers["Access-Control-Allow-Origin"] = "*"
            headers["Access-Control-Expose-Headers"] = "*"
            val body = if (code >= 400) (conn.errorStream ?: ByteArrayInputStream(ByteArray(0))) else conn.inputStream
            val reason = conn.responseMessage?.takeIf { it.isNotBlank() } ?: "OK"
            WebResourceResponse(mime, charset, code, reason, headers, body)
        } catch (e: Exception) {
            logNet(request.url.toString(), e.javaClass.simpleName + ": " + (e.message ?: "").take(80))
            if (++nativeFails >= 3) {
                nativeFails = 0
                nativeOffUntil = System.currentTimeMillis() + 60000
            }
            null
        }
    }

    /* ---- PDFs are saved inside the app (Library tab), not in phone Downloads ---- */
    private fun isPdf(url: String, contentDisposition: String?, mimeType: String?): Boolean {
        if (mimeType?.contains("pdf", ignoreCase = true) == true) return true
        if (URLUtil.guessFileName(url, contentDisposition, mimeType).endsWith(".pdf", ignoreCase = true)) return true
        return Uri.parse(url).path?.endsWith(".pdf", ignoreCase = true) == true
    }

    private fun savePdfToLibrary(url: String, contentDisposition: String?, mimeType: String?, ua: String?, referer: String?, fromBrowser: Boolean) {
        if (!url.startsWith("http", ignoreCase = true)) {
            Toast.makeText(this, "This PDF link cannot be downloaded.", Toast.LENGTH_LONG).show()
            return
        }
        Toast.makeText(this, "Downloading PDF into the app Library…", Toast.LENGTH_SHORT).show()
        Thread {
            var target: File? = null
            try {
                var base = URLUtil.guessFileName(url, contentDisposition, mimeType)
                    .replace(Regex("[^A-Za-z0-9._-]"), "_")
                if (!base.endsWith(".pdf", ignoreCase = true)) base += ".pdf"
                var file = File(libraryDir, base)
                var i = 1
                while (file.exists()) {
                    file = File(libraryDir, base.dropLast(4) + "_" + i + ".pdf")
                    i++
                }
                target = file
                val headers = HashMap<String, String>()
                CookieManager.getInstance().getCookie(url)?.let { headers["Cookie"] = it }
                if (!ua.isNullOrBlank()) headers["User-Agent"] = ua
                headers["Accept"] = "application/pdf,*/*"
                if (!referer.isNullOrBlank() && referer.startsWith("http", true) &&
                    Uri.parse(referer).host?.equals(appHost, true) != true) headers["Referer"] = referer
                val conn = try {
                    openWithRedirects(url, headers, 15000, 60000)
                } catch (e: javax.net.ssl.SSLException) {
                    if (!isGovHost(Uri.parse(url).host)) throw e
                    openWithRedirects(url, headers, 15000, 60000, lenientGov = true)
                }
                if (conn.responseCode !in 200..299) throw IllegalStateException("HTTP " + conn.responseCode)
                conn.inputStream.use { input -> file.outputStream().use { output -> input.copyTo(output) } }
                conn.disconnect()
                val magic = ByteArray(5)
                file.inputStream().use { it.read(magic) }
                if (String(magic, Charsets.ISO_8859_1) != "%PDF-") throw IllegalStateException("server did not return a PDF file")
                val size = file.length()
                val localUrl = "https://$appHost/library/" + Uri.encode(file.name)
                runOnUiThread {
                    if (fromBrowser) closeOverlay()
                    Toast.makeText(this, "PDF saved in the app Library", Toast.LENGTH_LONG).show()
                    if (::webView.isInitialized) {
                        webView.evaluateJavascript(
                            "window.PBT_onPdfSaved&&PBT_onPdfSaved(" + JSONObject.quote(file.name) + "," +
                                JSONObject.quote(localUrl) + "," + size + "," + fromBrowser + ")", null
                        )
                    }
                }
            } catch (e: Exception) {
                target?.delete()
                logNet(url, "PDF " + e.javaClass.simpleName + ": " + (e.message ?: "").take(80))
                runOnUiThread {
                    Toast.makeText(this, "PDF download failed (" + e.javaClass.simpleName + ": " +
                        (e.message ?: "").take(60) + "). Check internet and try again.", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    inner class LibraryBridge {
        /** Download a web address natively (no CORS limits) and tell the page when it is ready. */
        @JavascriptInterface
        fun httpGet(reqId: String, url: String) {
            if (!url.startsWith("http", ignoreCase = true)) return
            Thread {
                var ok = false
                var value = ""
                try {
                    val headers = HashMap<String, String>()
                    headers["Accept"] = "*/*"
                    headers["User-Agent"] = userAgent
                    val conn = try {
                        openWithRedirects(url, headers, 12000, 40000)
                    } catch (e: javax.net.ssl.SSLException) {
                        if (!isGovHost(Uri.parse(url).host)) throw e
                        openWithRedirects(url, headers, 12000, 40000, lenientGov = true)
                    }
                    if (conn.responseCode !in 200..299) {
                        val ra = conn.getHeaderField("Retry-After")
                        throw IllegalStateException("HTTP " + conn.responseCode + (if (ra != null) " retry-after=" + ra else ""))
                    }
                    val f = File(netCacheDir, "r_" + reqId.filter { it.isLetterOrDigit() } + ".txt")
                    conn.inputStream.use { input -> f.outputStream().use { output -> input.copyTo(output) } }
                    conn.disconnect()
                    value = "https://$appHost/netcache/" + f.name
                    ok = true
                } catch (e: Exception) {
                    value = e.javaClass.simpleName + ": " + (e.message ?: "").take(80)
                    logNet(url, "bridge " + value)
                }
                val js = "window.PBT_httpDone&&PBT_httpDone(" + JSONObject.quote(reqId) + "," + ok + "," + JSONObject.quote(value) + ")"
                runOnUiThread { if (::webView.isInitialized) webView.evaluateJavascript(js, null) }
            }.start()
        }

        /** Save a PDF from a web address into the app Library (offline). */
        @JavascriptInterface
        fun savePdf(url: String) {
            runOnUiThread { this@MainActivity.savePdfToLibrary(url, null, "application/pdf", userAgent, null, false) }
        }

        @JavascriptInterface
        fun dropNet(name: String) {
            if (name.contains("/") || name.contains("..")) return
            File(netCacheDir, name).delete()
        }

        @JavascriptInterface
        fun openInApp(url: String) {
            runOnUiThread { this@MainActivity.showInApp(url) }
        }

        @JavascriptInterface
        fun netLog(): String = synchronized(nativeLog) { nativeLog.joinToString("\n").ifEmpty { "no native errors" } }

        @JavascriptInterface
        fun listLibrary(): String {
            val arr = JSONArray()
            libraryDir.listFiles()?.filter { it.isFile && it.name.endsWith(".pdf", ignoreCase = true) }
                ?.sortedBy { it.lastModified() }
                ?.forEach { f ->
                    arr.put(JSONObject().apply {
                        put("name", f.name)
                        put("url", "https://$appHost/library/" + Uri.encode(f.name))
                        put("size", f.length())
                    })
                }
            return arr.toString()
        }

        @JavascriptInterface
        fun deleteLibraryFile(name: String): Boolean {
            val clean = Uri.decode(name)
            if (clean.contains("/") || clean.contains("..")) return false
            return File(libraryDir, clean).delete()
        }
    }

    @Deprecated("Deprecated Android callback retained for broad device compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == fileChooserRequest) {
            val result = if (resultCode == RESULT_OK) WebChromeClient.FileChooserParams.parseResult(resultCode, data) else null
            fileChooser?.onReceiveValue(result)
            fileChooser = null
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        webView.saveState(outState)
        super.onSaveInstanceState(outState)
    }

    @Deprecated("Deprecated Android API retained for backward compatibility")
    override fun onBackPressed() {
        if (overlayWeb != null) overlayBack()
        else if (::webView.isInitialized && webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }

    override fun onDestroy() {
        closeOverlay()
        fileChooser?.onReceiveValue(null)
        fileChooser = null
        if (::webView.isInitialized) {
            webView.stopLoading()
            webView.loadUrl("about:blank")
            webView.removeAllViews()
            webView.destroy()
        }
        super.onDestroy()
    }
}
