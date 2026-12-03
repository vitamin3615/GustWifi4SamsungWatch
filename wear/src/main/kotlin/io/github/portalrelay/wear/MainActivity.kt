package io.github.portalrelay.wear

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

/**
 * Minimal, distraction-free 1-tap Wear OS UI for PortalRelay.
 * One tap ("Connect Wi-Fi") arms the transactional shield (when granted),
 * starts the Wi-Fi hold service, and opens Watch Wi-Fi Settings.
 */
class MainActivity : ComponentActivity() {

    private lateinit var statusView: TextView
    private lateinit var hintView: TextView
    private lateinit var primaryBtn: Button
    private lateinit var secondaryBtn: Button

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Crash-safe watchdog: restore any stale Plan B toggle from a prior crash
        PlanBShieldProvider.restoreIfNeeded(this, "APP_START")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        buildUi()
        observeState()

        if (savedInstanceState == null &&
            intent?.getBooleanExtra(EXTRA_AUTO_CONNECT, false) == true &&
            TileLaunchAuth.verify(this, intent)
        ) {
            startOneTapConnect()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_AUTO_CONNECT, false) &&
            TileLaunchAuth.verify(this, intent)
        ) {
            startOneTapConnect()
        }
    }

    private fun buildUi() {
        val dm = resources.displayMetrics
        val padH = (dm.widthPixels * 0.13f).toInt()
        val padV = (dm.heightPixels * 0.14f).toInt()
        val iconSize = (dm.widthPixels * 0.22f).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            setPadding(padH, padV, padH, padV)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        val icon = ImageView(this).apply {
            setImageResource(R.drawable.ic_portal_brand)
            contentDescription = getString(R.string.app_name)
            layoutParams = LinearLayout.LayoutParams(iconSize, iconSize).apply {
                bottomMargin = 10
            }
        }
        root.addView(icon)

        statusView = TextView(this).apply {
            text = "PortalRelay"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        }
        root.addView(statusView)

        hintView = TextView(this).apply {
            text = "Guest Wi-Fi sign-in"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            gravity = Gravity.CENTER
            setPadding(0, 4, 0, 14)
        }
        root.addView(hintView)

        primaryBtn = makePillButton("Connect Wi-Fi", "#0284C7") {
            startOneTapConnect()
        }
        root.addView(primaryBtn)

        secondaryBtn = makePillButton("Cancel", "#334155") {
            startService(Intent(this, PortalHoldService::class.java).apply {
                action = PortalHoldService.ACTION_STOP
            })
        }.apply { visibility = View.GONE }
        root.addView(secondaryBtn)

        setContentView(root)
    }

    private fun observeState() {
        lifecycleScope.launch {
            PortalHoldService.state.collect { st ->
                val needsSetup = PlanBShieldProvider.isSupportedInBuild &&
                    !PlanBShieldProvider.hasPermission(this@MainActivity)

                when (st.phase) {
                    RelayPhase.IDLE -> {
                        statusView.text = "PortalRelay"
                        statusView.setTextColor(Color.WHITE)
                        hintView.text = if (needsSetup) "Run ADB setup once" else "Guest Wi-Fi sign-in"
                        hintView.setTextColor(
                            Color.parseColor(if (needsSetup) "#FBBF24" else "#94A3B8")
                        )
                        primaryBtn.text = "Connect Wi-Fi"
                        setButtonColor(primaryBtn, "#0284C7")
                        primaryBtn.visibility = View.VISIBLE
                        secondaryBtn.visibility = View.GONE
                    }
                    RelayPhase.WAITING_FOR_WIFI -> {
                        statusView.text = if (st.wifiAvailable) "Checking Portal" else "Join Guest Wi-Fi"
                        statusView.setTextColor(Color.parseColor("#38BDF8"))
                        hintView.text = if (st.wifiAvailable) "Waiting for agreement page..." else "Pick network in Settings"
                        hintView.setTextColor(Color.parseColor("#CBD5E1"))
                        primaryBtn.text = "Open Wi-Fi"
                        setButtonColor(primaryBtn, "#0369A1")
                        primaryBtn.visibility = View.VISIBLE
                        secondaryBtn.text = "Cancel"
                        secondaryBtn.visibility = View.VISIBLE
                    }
                    RelayPhase.PORTAL_DETECTED -> {
                        statusView.text = "Check Your Phone"
                        statusView.setTextColor(Color.parseColor("#FBBF24"))
                        hintView.text = "Tap notification to agree"
                        hintView.setTextColor(Color.parseColor("#E2E8F0"))
                        primaryBtn.text = "Resend to Phone"
                        setButtonColor(primaryBtn, "#0284C7")
                        primaryBtn.setOnClickListener {
                            startService(Intent(this@MainActivity, PortalHoldService::class.java).apply {
                                action = PortalHoldService.ACTION_RESEND_URL
                            })
                        }
                        primaryBtn.visibility = View.VISIBLE
                        secondaryBtn.text = "Cancel"
                        secondaryBtn.visibility = View.VISIBLE
                    }
                    RelayPhase.VALIDATED -> {
                        statusView.text = "Connected!"
                        statusView.setTextColor(Color.parseColor("#4ADE80"))
                        hintView.text = "Standalone Wi-Fi ready"
                        hintView.setTextColor(Color.parseColor("#BBF7D0"))
                        primaryBtn.text = "Done"
                        setButtonColor(primaryBtn, "#15803D")
                        primaryBtn.setOnClickListener { finish() }
                        primaryBtn.visibility = View.VISIBLE
                        secondaryBtn.visibility = View.GONE
                    }
                }

                if (st.phase == RelayPhase.IDLE || st.phase == RelayPhase.WAITING_FOR_WIFI) {
                    primaryBtn.setOnClickListener { startOneTapConnect() }
                }
            }
        }
    }

    private fun startOneTapConnect() {
        if (!PortalHoldService.state.value.running) {
            ContextCompat.startForegroundService(
                this,
                Intent(this, PortalHoldService::class.java).apply {
                    action = PortalHoldService.ACTION_START
                },
            )
        }
        startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
    }

    private fun makePillButton(label: String, bgHex: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            setButtonColor(this, bgHex)
            setPadding(24, 16, 24, 16)
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = 8
            }
        }
    }

    private fun setButtonColor(btn: Button, bgHex: String) {
        btn.background = GradientDrawable().apply {
            setColor(Color.parseColor(bgHex))
            cornerRadius = 48f
        }
    }

    companion object {
        const val EXTRA_AUTO_CONNECT = "auto_connect"
    }
}
