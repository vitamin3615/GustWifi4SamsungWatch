package io.github.portalrelay.phone

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.Dialog
import android.graphics.Color
import android.net.Uri
import android.net.http.SslCertificate
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.view.View
import android.view.ViewGroup
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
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
import io.github.portalrelay.protocol.Socks5Server
import kotlinx.coroutines.launch
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Fail-closed Chromium WebView tunneled strictly through the Watch's captive Wi-Fi via SOCKS5.
 */
class PortalWebViewActivity : AppCompatActivity() {

    private var socksServer: Socks5Server? = null
    private var transport: ChannelClientTunnelTransport? = null
    private lateinit var webView: WebView
    private lateinit var bannerView: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var doneBtn: Button
    private var liteNoImages = false
    private val trustedSessionCerts = ConcurrentHashMap<String, String>()

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val nodeId = intent.getStringExtra(EXTRA_NODE_ID)
        val startUrl = intent.getStringExtra(EXTRA_PORTAL_URL) ?: PortalPaths.DEFAULT_PROBE_URL

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(16, 12, 16, 12)
            setBackgroundColor(Color.parseColor("#0F172A"))
        }

        bannerView = TextView(this).apply {
            text = "Starting fail-closed Watch SOCKS5 tunnel..."
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        topBar.addView(bannerView)

        val reloadBtn = Button(this).apply {
            text = "Reload"
            isAllCaps = false
            setOnClickListener { webView.reload() }
        }
        topBar.addView(reloadBtn)

        val liteBtn = Button(this).apply {
            text = "Lite: OFF"
            isAllCaps = false
            setOnClickListener {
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

        configureWebView(webView, isChild = false)

        val tx = ChannelClientTunnelTransport(this, nodeId)
        val server = Socks5Server(tx) { ev ->
            runOnUiThread {
                if (!CompanionState.watchValidated.value) {
                    bannerView.text = ev
                }
            }
        }
        transport = tx
        socksServer = server
        val socksPort = server.start(0)

        // Fail-closed proxy override: NO addDirect(), NO RFC 1918 / simple-hostname bypasses
        val proxyConfig = ProxyConfig.Builder()
            .addProxyRule("socks5://127.0.0.1:$socksPort")
            .build()

        ProxyController.getInstance().setProxyOverride(
            proxyConfig,
            ContextCompat.getMainExecutor(this),
        ) {
            bannerView.text = "Tunneled via Watch Wi-Fi (127.0.0.1:$socksPort)"
            webView.loadUrl(startUrl)
        }

        lifecycleScope.launch {
            CompanionState.watchValidated.collect { valid ->
                if (valid) {
                    topBar.setBackgroundColor(Color.parseColor("#166534"))
                    bannerView.text = "Connected! Watch Wi-Fi is validated."
                    doneBtn.text = "Done"
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView(wv: WebView, isChild: Boolean) {
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            loadsImagesAutomatically = !liteNoImages
            cacheMode = WebSettings.LOAD_DEFAULT
        }

        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(wv, WEBRTC_STUB_JS, setOf("*"))
        }

        wv.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest,
            ): WebResourceResponse? {
                val uri = request.url
                val host = uri.host?.lowercase().orEmpty()
                val path = uri.path?.lowercase().orEmpty()
                val isMedia = BLOCKED_MEDIA_EXTS.any { path.endsWith(it) }
                val isBlockedHost = BLOCKED_AD_HOSTS.any { host == it || host.endsWith(".$it") }
                if (isMedia || isBlockedHost) {
                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun onPageFinished(view: WebView, url: String?) {
                super.onPageFinished(view, url)
                val lower = url?.lowercase().orEmpty()
                if (lower.contains("accounts.google.com") || lower.contains("disallowed_useragent")) {
                    bannerView.setBackgroundColor(Color.parseColor("#92400E"))
                    bannerView.text =
                        "Google SSO blocks embedded WebViews. Choose Email/Terms login or Phone Wi-Fi Sharing."
                }
            }

            @SuppressLint("WebViewClientOnReceivedSslError")
            override fun onReceivedSslError(
                view: WebView,
                handler: SslErrorHandler,
                error: SslError,
            ) {
                val host = runCatching { Uri.parse(error.url).host }.getOrNull().orEmpty()
                val cert = error.certificate
                val sha256 = certFingerprintSha256(error)
                if (host.isNotEmpty() && trustedSessionCerts[host] == sha256) {
                    handler.proceed()
                    return
                }

                AlertDialog.Builder(this@PortalWebViewActivity)
                    .setTitle("Untrusted Portal Certificate")
                    .setMessage(
                        "Host: $host\n" +
                            "Issuer: ${cert.issuedBy?.dName ?: "unknown"}\n" +
                            "SHA-256: $sha256\n\n" +
                            "Guest Wi-Fi splash pages sometimes use self-signed certificates. " +
                            "Only continue if you recognize this guest network."
                    )
                    .setNegativeButton("Cancel (Safe)") { _, _ -> handler.cancel() }
                    .setPositiveButton("Trust for this session") { _, _ ->
                        if (host.isNotEmpty()) trustedSessionCerts[host] = sha256
                        handler.proceed()
                    }
                    .setOnCancelListener { handler.cancel() }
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
                    val childWebView = WebView(this@PortalWebViewActivity)
                    configureWebView(childWebView, isChild = true)
                    val dialog = Dialog(this@PortalWebViewActivity).apply {
                        setContentView(childWebView)
                        window?.setLayout(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                        setOnDismissListener { childWebView.destroy() }
                        show()
                    }
                    childWebView.webChromeClient = object : WebChromeClient() {
                        override fun onCloseWindow(window: WebView?) {
                            dialog.dismiss()
                        }
                    }
                    val transport = resultMsg.obj as WebView.WebViewTransport
                    transport.webView = childWebView
                    resultMsg.sendToTarget()
                    return true
                }
            }
        }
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

    override fun onDestroy() {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            ProxyController.getInstance().clearProxyOverride(
                ContextCompat.getMainExecutor(this),
            ) {}
        }
        runCatching { socksServer?.close() }
        runCatching { transport?.close() }
        runCatching { webView.destroy() }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_NODE_ID = "watch_node_id"
        const val EXTRA_PORTAL_URL = "portal_url"

        private val WEBRTC_STUB_JS = """
            (function() {
              const blocked = function() { throw new Error('WebRTC disabled by PortalRelay'); };
              try { Object.defineProperty(window, 'RTCPeerConnection', { value: blocked, configurable: false }); } catch (e) {}
              try { Object.defineProperty(window, 'webkitRTCPeerConnection', { value: blocked, configurable: false }); } catch (e) {}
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
