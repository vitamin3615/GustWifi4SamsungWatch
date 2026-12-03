package io.github.portalrelay.phone

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.Dialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.net.http.SslCertificate
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import io.github.portalrelay.protocol.PortalPaths
import io.github.portalrelay.protocol.PortalProbeClassifier
import io.github.portalrelay.protocol.Socks5Server
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Fail-closed Chromium WebView tunneled strictly through the Watch's captive Wi-Fi via SOCKS5.
 * Enforces http/https-only navigation, ephemeral per-session cookies/cache/storage,
 * single-owner ProxyController lifecycle, implicit loopback bypass removal,
 * main-frame-only self-signed cert prompts, and WebRTC leak stubbing.
 */
class PortalWebViewActivity : AppCompatActivity() {

    private var socksServer: Socks5Server? = null
    private var transport: ChannelClientTunnelTransport? = null
    private lateinit var topBar: LinearLayout
    private lateinit var webView: WebView
    private lateinit var bannerView: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var reloadBtn: Button
    private lateinit var liteBtn: Button
    private lateinit var doneBtn: Button

    private var liteNoImages = false
    private var proxyReady = false
    private var tunnelClosed = false
    private var myProxyGen: Long = 0L
    private var activeSslDialog: AlertDialog? = null
    private var activeChildDialog: Dialog? = null
    private var activeChildWebView: WebView? = null
    private val trustedSessionCerts = ConcurrentHashMap<String, String>()
    private val mainFrameHost = AtomicReference("")
    private val pendingMainFrameHost = AtomicReference("")

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val nodeId = intent.getStringExtra(EXTRA_NODE_ID)
        val startUrl = PortalProbeClassifier.sanitizeAbsoluteHttpUrl(
            intent.getStringExtra(EXTRA_PORTAL_URL)
        ) ?: PortalPaths.DEFAULT_PROBE_URL

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(16, 12, 16, 12)
            setBackgroundColor(Color.parseColor("#0F172A"))
        }

        bannerView = TextView(this).apply {
            text = "Starting fail-closed Watch SOCKS5 tunnel..."
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        topBar.addView(bannerView)

        reloadBtn = Button(this).apply {
            text = "Reload"
            isAllCaps = false
            isEnabled = false
            setOnClickListener {
                if (proxyReady && !tunnelClosed) webView.reload()
            }
        }
        topBar.addView(reloadBtn)

        liteBtn = Button(this).apply {
            text = "Lite: OFF"
            isAllCaps = false
            isEnabled = false
            setOnClickListener {
                if (!proxyReady || tunnelClosed) return@setOnClickListener
                liteNoImages = !liteNoImages
                text = if (liteNoImages) "Lite: ON" else "Lite: OFF"
                webView.settings.loadsImagesAutomatically = !liteNoImages
                webView.reload()
            }
        }
        topBar.addView(liteBtn)

        doneBtn = Button(this).apply {
            text = "Close"
            isAllCaps = false
            setOnClickListener { finish() }
        }
        topBar.addView(doneBtn)

        root.addView(topBar)

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 10)
            visibility = View.GONE
        }
        root.addView(progressBar)

        webView = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        root.addView(webView)
        setContentView(root)

        if (nodeId.isNullOrBlank()) {
            bannerView.text = "Error: No connected watch node."
            return
        }

        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            bannerView.text = "Fail-closed: Android System WebView lacks PROXY_OVERRIDE support."
            return
        }

        configureWebView(
            wv = webView,
            isChild = false,
            hostRef = mainFrameHost,
            pendingHostRef = pendingMainFrameHost,
            originLabel = bannerView,
        )

        val tx = ChannelClientTunnelTransport(this, nodeId)
        val server = Socks5Server(tx) { ev ->
            runOnUiThread {
                if (!CompanionState.watchValidated.value && !proxyReady) {
                    bannerView.text = ev
                }
            }
        }
        transport = tx
        socksServer = server
        val socksPort = server.start(0)

        // Fail-closed proxy override: NO addDirect(), NO simple-hostname bypasses, and
        // removeImplicitRules() so localhost/127.0.0.0/8/169.254.0.0/16 cannot bypass to Phone.
        val proxyConfig = ProxyConfig.Builder()
            .addProxyRule("socks5://127.0.0.1:$socksPort")
            .removeImplicitRules()
            .build()

        val gen = proxyGeneration.incrementAndGet()
        myProxyGen = gen

        ProxyController.getInstance().setProxyOverride(
            proxyConfig,
            ContextCompat.getMainExecutor(this),
        ) {
            if (isFinishing || isDestroyed || myProxyGen != proxyGeneration.get()) return@setProxyOverride
            proxyReady = true
            reloadBtn.isEnabled = true
            liteBtn.isEnabled = true
            updateOriginBanner(bannerView, startUrl)
            pendingMainFrameHost.set(extractHost(startUrl))
            clearEphemeralPortalData {
                if (!isFinishing && !isDestroyed && !tunnelClosed) {
                    webView.loadUrl(startUrl)
                }
            }
        }

        lifecycleScope.launch {
            CompanionState.watchValidated.collect { valid ->
                if (valid) {
                    topBar.setBackgroundColor(Color.parseColor("#166534"))
                    bannerView.text = "Connected! Watch Wi-Fi is validated."
                    doneBtn.text = "Done"
                    if (!tunnelClosed) {
                        delay(2_000L)
                        closeTunnelOnly()
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val nextUrl = PortalProbeClassifier.sanitizeAbsoluteHttpUrl(
            intent.getStringExtra(EXTRA_PORTAL_URL)
        ) ?: return
        if (tunnelClosed) {
            recreate()
            return
        }
        if (proxyReady) {
            pendingMainFrameHost.set(extractHost(nextUrl))
            updateOriginBanner(bannerView, nextUrl)
            webView.loadUrl(nextUrl)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView(
        wv: WebView,
        isChild: Boolean,
        hostRef: AtomicReference<String>,
        pendingHostRef: AtomicReference<String>,
        originLabel: TextView,
    ) {
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false
            setSupportMultipleWindows(!isChild)
            javaScriptCanOpenWindowsAutomatically = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            loadsImagesAutomatically = !liteNoImages
            cacheMode = WebSettings.LOAD_NO_CACHE
        }

        val hasDocStartScript = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        if (hasDocStartScript) {
            WebViewCompat.addDocumentStartJavaScript(wv, WEBRTC_STUB_JS, setOf("*"))
        }

        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest,
            ): Boolean {
                val scheme = request.url?.scheme?.lowercase()
                if (scheme != "http" && scheme != "https") {
                    return true
                }
                if (request.isForMainFrame) {
                    pendingHostRef.set(request.url?.host?.lowercase().orEmpty())
                }
                return false
            }

            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest,
            ): WebResourceResponse? {
                val uri = request.url
                if (request.isForMainFrame) {
                    val reqHost = uri.host?.lowercase().orEmpty()
                    if (reqHost.isNotEmpty()) {
                        pendingHostRef.set(reqHost)
                    }
                }
                val host = uri.host?.lowercase().orEmpty()
                val path = uri.path?.lowercase().orEmpty()
                val isMedia = BLOCKED_MEDIA_EXTS.any { path.endsWith(it) }
                val isBlockedHost = BLOCKED_AD_HOSTS.any { host == it || host.endsWith(".$it") }
                if (isMedia || isBlockedHost) {
                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                val h = extractHost(url)
                if (h.isNotEmpty()) {
                    hostRef.set(h)
                    pendingHostRef.set(h)
                }
                if (!hasDocStartScript) {
                    view.evaluateJavascript(WEBRTC_STUB_JS, null)
                }
                if (!CompanionState.watchValidated.value || isChild) {
                    updateOriginBanner(originLabel, url)
                }
            }

            override fun onPageFinished(view: WebView, url: String?) {
                super.onPageFinished(view, url)
                val h = extractHost(url)
                if (h.isNotEmpty()) {
                    hostRef.set(h)
                }
                val lower = url?.lowercase().orEmpty()
                if (!isChild && (h == "accounts.google.com" || lower.contains("disallowed_useragent"))) {
                    topBar.setBackgroundColor(Color.parseColor("#92400E"))
                    bannerView.text =
                        "Google SSO blocks embedded WebViews. Choose Email/Terms login or Phone Wi-Fi Sharing."
                } else if (!CompanionState.watchValidated.value || isChild) {
                    updateOriginBanner(originLabel, url)
                }
            }

            @SuppressLint("WebViewClientOnReceivedSslError")
            override fun onReceivedSslError(
                view: WebView,
                handler: SslErrorHandler,
                error: SslError,
            ) {
                if (isFinishing || isDestroyed) {
                    handler.cancel()
                    return
                }
                val errorHost = extractHost(error.url)
                val sha256 = certFingerprintSha256(error)
                // Fail closed if host or fingerprint cannot be verified
                if (errorHost.isEmpty() || sha256 == "unavailable") {
                    handler.cancel()
                    return
                }
                // Only allow certificate prompts for the active main-frame host, never third-party subresources
                val currentHost = hostRef.get()
                val pendingHost = pendingHostRef.get()
                val isMainHost = (pendingHost.isNotEmpty() && errorHost == pendingHost) ||
                    (currentHost.isNotEmpty() && errorHost == currentHost) ||
                    (pendingHost.isEmpty() && currentHost.isEmpty())
                if (!isMainHost) {
                    handler.cancel()
                    return
                }
                if (trustedSessionCerts[errorHost] == sha256) {
                    handler.proceed()
                    return
                }
                // Prevent stacked/flooded certificate dialogs
                if (activeSslDialog?.isShowing == true) {
                    handler.cancel()
                    return
                }

                val cert = error.certificate
                val errReason = sslPrimaryErrorName(error.primaryError)
                activeSslDialog = AlertDialog.Builder(this@PortalWebViewActivity)
                    .setTitle("Untrusted Portal Certificate")
                    .setMessage(
                        "Host: $errorHost\n" +
                            "Error: $errReason\n" +
                            "Issuer: ${cert.issuedBy?.dName ?: "unknown"}\n" +
                            "SHA-256: $sha256\n\n" +
                            "Guest Wi-Fi splash pages sometimes use self-signed certificates. " +
                            "Only continue if you recognize this guest network."
                    )
                    .setNegativeButton("Cancel (Safe)") { _, _ -> handler.cancel() }
                    .setPositiveButton("Trust for this session") { _, _ ->
                        trustedSessionCerts[errorHost] = sha256
                        handler.proceed()
                    }
                    .setOnCancelListener { handler.cancel() }
                    .setOnDismissListener { activeSslDialog = null }
                    .show()
            }
        }

        if (!isChild) {
            wv.webChromeClient = object : WebChromeClient() {
                override fun onProgressChanged(view: WebView?, newProgress: Int) {
                    progressBar.progress = newProgress
                    progressBar.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
                }

                override fun onCreateWindow(
                    view: WebView,
                    isDialog: Boolean,
                    isUserGesture: Boolean,
                    resultMsg: Message,
                ): Boolean {
                    // Only allow user-initiated popups and at most 1 active popup window
                    if (!isUserGesture || isFinishing || isDestroyed || activeChildDialog?.isShowing == true) {
                        return false
                    }

                    val childHostRef = AtomicReference("")
                    val childPendingHostRef = AtomicReference("")

                    val popupRoot = LinearLayout(this@PortalWebViewActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                    }

                    val popupHeader = LinearLayout(this@PortalWebViewActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(16, 10, 16, 10)
                        setBackgroundColor(Color.parseColor("#1E293B"))
                    }

                    val popupOrigin = TextView(this@PortalWebViewActivity).apply {
                        text = "Portal Popup"
                        setTextColor(Color.WHITE)
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    }
                    popupHeader.addView(popupOrigin)

                    val childWebView = WebView(this@PortalWebViewActivity).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            0,
                            1f,
                        )
                    }

                    var dialogRef: Dialog? = null
                    val closePopupBtn = Button(this@PortalWebViewActivity).apply {
                        text = "Close"
                        isAllCaps = false
                        setOnClickListener { dialogRef?.dismiss() }
                    }
                    popupHeader.addView(closePopupBtn)

                    popupRoot.addView(popupHeader)
                    popupRoot.addView(childWebView)

                    configureWebView(
                        wv = childWebView,
                        isChild = true,
                        hostRef = childHostRef,
                        pendingHostRef = childPendingHostRef,
                        originLabel = popupOrigin,
                    )

                    val dialog = Dialog(this@PortalWebViewActivity).apply {
                        setContentView(popupRoot)
                        window?.setLayout(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                        setOnDismissListener {
                            destroyWebViewSafely(childWebView)
                            if (activeChildWebView === childWebView) activeChildWebView = null
                            if (activeChildDialog === this) activeChildDialog = null
                        }
                    }
                    dialogRef = dialog
                    activeChildDialog = dialog
                    activeChildWebView = childWebView

                    childWebView.webChromeClient = object : WebChromeClient() {
                        override fun onCloseWindow(window: WebView?) {
                            dialog.dismiss()
                        }
                    }

                    dialog.show()
                    val transportObj = resultMsg.obj as? WebView.WebViewTransport ?: run {
                        dialog.dismiss()
                        return false
                    }
                    transportObj.webView = childWebView
                    resultMsg.sendToTarget()
                    return true
                }
            }
        }
    }

    private fun updateOriginBanner(label: TextView, url: String?) {
        val parsed = url?.let { runCatching { Uri.parse(it) }.getOrNull() }
        val scheme = parsed?.scheme?.lowercase()
        val host = parsed?.host
        if (!host.isNullOrBlank() && (scheme == "http" || scheme == "https")) {
            val prefix = if (scheme == "https") "[HTTPS]" else "[HTTP - Not Secure]"
            label.text = "$prefix $host"
        }
    }

    private fun extractHost(url: String?): String {
        if (url.isNullOrBlank()) return ""
        return runCatching { Uri.parse(url).host?.lowercase().orEmpty() }.getOrDefault("")
    }

    private fun sslPrimaryErrorName(code: Int): String = when (code) {
        SslError.SSL_NOTYETVALID -> "Certificate not yet valid"
        SslError.SSL_EXPIRED -> "Certificate expired"
        SslError.SSL_IDMISMATCH -> "Hostname mismatch"
        SslError.SSL_UNTRUSTED -> "Untrusted certificate authority"
        SslError.SSL_DATE_INVALID -> "Certificate date invalid"
        else -> "Invalid certificate ($code)"
    }

    private fun certFingerprintSha256(error: SslError): String {
        val encoded = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            error.certificate.x509Certificate?.encoded
        } else {
            SslCertificate.saveState(error.certificate).getByteArray("x509-certificate")
        } ?: return "unavailable"
        return runCatching {
            val digest = MessageDigest.getInstance("SHA-256").digest(encoded)
            digest.joinToString(":") { "%02X".format(it) }
        }.getOrDefault("unavailable")
    }

    private fun clearEphemeralPortalData(onComplete: (() -> Unit)? = null) {
        runCatching { webView.clearCache(true) }
        runCatching { WebStorage.getInstance().deleteAllData() }
        val cm = runCatching { CookieManager.getInstance() }.getOrNull()
        if (cm != null) {
            cm.removeAllCookies {
                runCatching { cm.flush() }
                onComplete?.invoke()
            }
        } else {
            onComplete?.invoke()
        }
    }

    private fun destroyWebViewSafely(wv: WebView?) {
        if (wv == null) return
        runCatching {
            wv.stopLoading()
            wv.loadUrl("about:blank")
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.clearSslPreferences()
            wv.clearHistory()
            wv.clearCache(true)
            wv.destroy()
        }
    }

    private fun closeTunnelOnly() {
        if (tunnelClosed) return
        tunnelClosed = true
        reloadBtn.isEnabled = false
        liteBtn.isEnabled = false
        runCatching { socksServer?.close() }
        socksServer = null
        runCatching { transport?.close() }
        transport = null
    }

    override fun onDestroy() {
        // 1. Dismiss dialogs and destroy all WebViews BEFORE clearing ProxyController override
        runCatching { activeSslDialog?.dismiss() }
        activeSslDialog = null
        runCatching { activeChildDialog?.dismiss() }
        activeChildDialog = null
        destroyWebViewSafely(activeChildWebView)
        activeChildWebView = null

        trustedSessionCerts.clear()
        clearEphemeralPortalData()
        if (::webView.isInitialized) {
            destroyWebViewSafely(webView)
        }

        // 2. Tear down local SOCKS5 server and Bluetooth transport
        closeTunnelOnly()

        // 3. Clear ProxyController override ONLY if this Activity still owns the latest generation
        if (myProxyGen != 0L &&
            myProxyGen == proxyGeneration.get() &&
            WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)
        ) {
            ProxyController.getInstance().clearProxyOverride(
                ContextCompat.getMainExecutor(this),
            ) {}
        }

        super.onDestroy()
    }

    companion object {
        const val EXTRA_NODE_ID = "watch_node_id"
        const val EXTRA_PORTAL_URL = "portal_url"

        private val proxyGeneration = AtomicLong(0)

        private val WEBRTC_STUB_JS = """
            (function() {
              const blocked = function() { throw new Error('WebRTC disabled by PortalRelay'); };
              const props = ['RTCPeerConnection', 'webkitRTCPeerConnection', 'mozRTCPeerConnection', 'RTCDataChannel'];
              for (const p of props) {
                try { Object.defineProperty(window, p, { value: blocked, configurable: false }); } catch (e) {}
              }
              try {
                if (navigator.mediaDevices) {
                  Object.defineProperty(navigator, 'mediaDevices', { value: undefined, configurable: false });
                }
              } catch (e) {}
            })();
        """.trimIndent()

        private val BLOCKED_MEDIA_EXTS = setOf(".mp4", ".webm", ".m4v", ".mov", ".mp3", ".wav", ".ogg")
        private val BLOCKED_AD_HOSTS = setOf(
            "doubleclick.net",
            "googlesyndication.com",
            "google-analytics.com",
            "googletagmanager.com",
            "facebook.net",
            "adservice.google.com",
        )
    }
}
