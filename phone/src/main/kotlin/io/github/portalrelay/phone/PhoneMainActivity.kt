package io.github.portalrelay.phone

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
import io.github.portalrelay.protocol.PortalPaths
import io.github.portalrelay.protocol.PortalProbeClassifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger

/**
 * PortalRelay Companion launcher: monitors watch connection, opens the fail-closed
 * SOCKS5 WebView for captive-portal sign-in, and offers optional link diagnostics.
 */
class PhoneMainActivity : AppCompatActivity() {

    private lateinit var watchStatusView: TextView
    private lateinit var sessionStatusView: TextView
    private lateinit var urlInput: EditText
    private lateinit var diagOutputView: TextView
    private var selectedNode: Node? = null

    private val notifPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        val scroll = ScrollView(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(44, 44, 44, 44)
        }

        container.addView(TextView(this).apply {
            text = "PortalRelay"
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
        })

        container.addView(TextView(this).apply {
            text = "Sign into guest Wi-Fi portals on your Wear OS watch using your phone's browser."
            textSize = 14f
            setPadding(0, 6, 0, 20)
        })

        watchStatusView = TextView(this).apply {
            text = "Searching for connected Wear OS watch..."
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 8, 0, 8)
        }
        container.addView(watchStatusView)

        sessionStatusView = TextView(this).apply {
            text = "Open PortalRelay on your watch and tap \"Connect Guest Wi-Fi\"."
            textSize = 13f
            setPadding(0, 4, 0, 16)
        }
        container.addView(sessionStatusView)

        urlInput = EditText(this).apply {
            hint = "Portal URL (auto-filled when watch detects portal)"
            setText(PortalPaths.DEFAULT_PROBE_URL)
        }
        container.addView(urlInput)

        container.addView(Button(this).apply {
            text = "Sign In to Guest Wi-Fi for Watch"
            isAllCaps = false
            setOnClickListener { openPortalSignIn() }
        })

        container.addView(Button(this).apply {
            text = "Refresh Watch Connection"
            isAllCaps = false
            setOnClickListener { refreshWatchNodes() }
        })

        container.addView(TextView(this).apply {
            text = "\nSamsung Galaxy Watch Setup (One-Time)"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 16, 0, 6)
        })

        container.addView(TextView(this).apply {
            text = "Install the Advanced Watch APK and run once over Wireless ADB:\n" +
                "adb shell pm grant io.github.portalrelay android.permission.WRITE_SECURE_SETTINGS\n\n" +
                "This lets PortalRelay temporarily suspend One UI Watch's captive-portal disconnect " +
                "during sign-in and automatically restore stock settings once connected."
            textSize = 12.5f
            setPadding(0, 0, 0, 18)
        })

        container.addView(Button(this).apply {
            text = "Run Bluetooth Link Diagnostics (25-Channel Test)"
            isAllCaps = false
            setOnClickListener { runBurstDiagnostic() }
        })

        diagOutputView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 12f
            setPadding(0, 14, 0, 20)
        }
        container.addView(diagOutputView)

        scroll.addView(
            container,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        setContentView(scroll)

        refreshWatchNodes()
        observeCompanionState()
    }

    private fun observeCompanionState() {
        lifecycleScope.launch {
            combine(CompanionState.lastPortalUrl, CompanionState.watchValidated) { url, valid ->
                url to valid
            }.collect { (url, valid) ->
                if (!url.isNullOrBlank()) {
                    urlInput.setText(url)
                }
                when {
                    valid -> {
                        sessionStatusView.setTextColor(Color.parseColor("#16A34A"))
                        sessionStatusView.text = "Watch Wi-Fi validated! Standalone guest Wi-Fi is active."
                    }
                    !url.isNullOrBlank() -> {
                        sessionStatusView.setTextColor(Color.parseColor("#D97706"))
                        sessionStatusView.text = "Captive portal detected by watch. Tap Sign In below."
                    }
                }
            }
        }
    }

    private fun openPortalSignIn() {
        val node = selectedNode
        if (node == null) {
            appendDiag("No watch connected via Wearable Data Layer. Tap Refresh first.")
            return
        }
        val raw = urlInput.text.toString().trim().ifEmpty { PortalPaths.DEFAULT_PROBE_URL }
        val safeUrl = PortalProbeClassifier.sanitizeAbsoluteHttpUrl(raw)
        if (safeUrl == null) {
            appendDiag("Invalid portal URL: only http:// and https:// addresses are allowed.")
            return
        }
        startActivity(Intent(this, PortalWebViewActivity::class.java).apply {
            putExtra(PortalWebViewActivity.EXTRA_NODE_ID, node.id)
            putExtra(PortalWebViewActivity.EXTRA_PORTAL_URL, safeUrl)
        })
    }

    private fun refreshWatchNodes() {
        lifecycleScope.launch {
            try {
                val nodes = withContext(Dispatchers.IO) {
                    Wearable.getNodeClient(this@PhoneMainActivity).connectedNodes.await()
                }
                selectedNode = nodes.firstOrNull()
                watchStatusView.text = if (selectedNode != null) {
                    "Connected Watch: ${selectedNode!!.displayName}"
                } else {
                    "No connected Wear OS watch detected."
                }
            } catch (e: Exception) {
                watchStatusView.text = "Watch query error: ${e.message}"
            }
        }
    }

    private fun runBurstDiagnostic() {
        val node = selectedNode ?: run {
            appendDiag("No watch connected.")
            return
        }
        appendDiag("Running 25-channel Wearable Data Layer diagnostic...")
        lifecycleScope.launch {
            val client = Wearable.getChannelClient(this@PhoneMainActivity)
            val failures = AtomicInteger(0)
            val tStart = System.nanoTime()
            val latenciesMs = withContext(Dispatchers.IO) {
                (1..25).map { i ->
                    async {
                        val t0 = System.nanoTime()
                        val elapsed = withTimeoutOrNull(10_000L) {
                            var ch: com.google.android.gms.wearable.ChannelClient.Channel? = null
                            try {
                                ch = client.openChannel(node.id, "${PortalPaths.CHANNEL_BENCH_BURST}/$i").await()
                                val out = client.getOutputStream(ch).await()
                                val input = client.getInputStream(ch).await()
                                out.write(0x42)
                                out.flush()
                                val reply = input.read()
                                if (reply != 0x42) throw IllegalStateException("Bad echo byte: $reply")
                                (System.nanoTime() - t0) / 1_000_000L
                            } catch (_: Exception) {
                                null
                            } finally {
                                ch?.let { openCh -> runCatching { client.close(openCh).await() } }
                            }
                        }
                        if (elapsed == null) {
                            failures.incrementAndGet()
                            -1L
                        } else {
                            elapsed
                        }
                    }
                }.awaitAll().filter { it >= 0L }.sorted()
            }
            val totalMs = (System.nanoTime() - tStart) / 1_000_000L
            val failCount = failures.get()
            if (latenciesMs.isEmpty()) {
                appendDiag("Diagnostic failed (0/25). Verify Watch APK shares the same signing key.")
            } else {
                val p50 = latenciesMs[latenciesMs.size / 2]
                val p95 = latenciesMs[((latenciesMs.size - 1) * 0.95).toInt()]
                appendDiag("OK ${latenciesMs.size}/25 (fail=$failCount) total=${totalMs}ms p50=${p50}ms p95=${p95}ms")
            }
        }
    }

    private fun appendDiag(msg: String) {
        diagOutputView.text = "$msg\n${diagOutputView.text}"
    }
}
