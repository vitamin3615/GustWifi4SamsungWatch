package io.github.portalrelay.wear

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.google.android.gms.wearable.Wearable
import io.github.portalrelay.protocol.PortalPaths
import io.github.portalrelay.protocol.PortalProbeClassifier
import io.github.portalrelay.protocol.ProbeResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger

enum class RelayPhase {
    IDLE,
    WAITING_FOR_WIFI,
    PORTAL_DETECTED,
    VALIDATED,
}

data class RelayUiState(
    val running: Boolean = false,
    val phase: RelayPhase = RelayPhase.IDLE,
    val wifiAvailable: Boolean = false,
    val ipv4: String? = null,
    val lastPortalUrl: String? = null,
    val activeTunnels: Int = 0,
    val planBActive: Boolean = false,
)

class PortalHoldService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var cm: ConnectivityManager
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var probeJob: Job? = null
    private var autoStopJob: Job? = null
    private var sessionWatchdogJob: Job? = null

    @Volatile
    private var sawCaptivePortal = false

    override fun onCreate() {
        super.onCreate()
        cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        ensureNotificationChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startSession()
            ACTION_RESEND_URL -> {
                val url = _state.value.lastPortalUrl ?: PortalPaths.DEFAULT_PROBE_URL
                scope.launch { sendMessageToPhone(PortalPaths.MSG_PORTAL_URL, url) }
            }
            ACTION_STOP -> {
                stopSession("USER_STOP")
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun startSession() {
        releaseNetworkInternal()
        autoStopJob?.cancel()
        sessionWatchdogJob?.cancel()
        sawCaptivePortal = false

        // Arm transactional Plan B automatically on Samsung Galaxy Watch (advanced flavor)
        val planBArmed = if (PlanBShieldProvider.isSupportedInBuild && PlanBShieldProvider.hasPermission(this)) {
            PlanBShieldProvider.acquireWindow(this, 180_000L)
        } else {
            false
        }

        ServiceCompat.startForeground(
            this,
            NOTIF_ID_HOLD,
            buildHoldNotification("Join guest Wi-Fi on Watch"),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
        )

        _state.value = RelayUiState(
            running = true,
            phase = RelayPhase.WAITING_FOR_WIFI,
            planBActive = planBArmed,
        )
        PortalLogger.log("Session started (planB=$planBArmed)")

        // Hard 10-minute session cap so Wi-Fi hold and tunnel egress never stay open indefinitely
        sessionWatchdogJob = scope.launch {
            delay(MAX_SESSION_DURATION_MS)
            PortalLogger.warn("Session hard timeout reached (10m) — stopping")
            stopSession("SESSION_TIMEOUT")
            stopSelf()
        }

        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()

        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                activeWifiNetwork = network
                PortalLogger.log("Wi-Fi available (handle=${network.networkHandle})")
                _state.update { it.copy(wifiAvailable = true) }
                startProbeLoopIfNeeded()
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                activeWifiNetwork = network
                val captive = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
                val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                if (captive) sawCaptivePortal = true

                // Only trust OS VALIDATED if Plan B is NOT active (when captive_portal_mode=0,
                // Android synthetically marks unauthenticated Wi-Fi as VALIDATED).
                if (validated && sawCaptivePortal && !PlanBShieldProvider.isActive(this@PortalHoldService)) {
                    onPortalCleared(network, "OS_VALIDATED")
                }
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                val ipv4 = linkProperties.linkAddresses
                    .firstOrNull { it.address.address.size == 4 }
                    ?.address?.hostAddress
                _state.update { it.copy(ipv4 = ipv4) }
            }

            override fun onLost(network: Network) {
                PortalLogger.warn("Wi-Fi lost")
                if (activeWifiNetwork == network) activeWifiNetwork = null
                _state.update { it.copy(wifiAvailable = false, ipv4 = null) }
            }
        }
        networkCallback = cb
        cm.requestNetwork(req, cb)
    }

    private fun startProbeLoopIfNeeded() {
        if (probeJob?.isActive == true) return
        probeJob = scope.launch {
            while (isActive) {
                runProbe()
                delay(4_000L)
            }
        }
    }

    private suspend fun runProbe() {
        val net = activeWifiNetwork ?: return
        val probeUrl = PortalPaths.DEFAULT_PROBE_URL
        val result = try {
            val conn = (net.openConnection(URL(probeUrl)) as HttpURLConnection).apply {
                instanceFollowRedirects = false
                useCaches = false
                connectTimeout = 5_000
                readTimeout = 5_000
                requestMethod = "GET"
            }
            try {
                val code = conn.responseCode
                val loc = conn.getHeaderField("Location")
                val snippet = if (code == 200) {
                    runCatching {
                        conn.inputStream.bufferedReader().use { r ->
                            val buf = CharArray(512)
                            val n = r.read(buf)
                            if (n > 0) String(buf, 0, n) else ""
                        }
                    }.getOrNull()
                } else {
                    null
                }
                PortalProbeClassifier.classify(probeUrl, code, loc, snippet)
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            ProbeResult.Unreachable(e.message ?: "probe error")
        }

        when (result) {
            is ProbeResult.CaptivePortal -> {
                sawCaptivePortal = true
                val prev = _state.value.lastPortalUrl
                _state.update {
                    it.copy(
                        phase = RelayPhase.PORTAL_DETECTED,
                        lastPortalUrl = result.portalUrl,
                    )
                }
                if (prev != result.portalUrl) {
                    val safeHost = PortalProbeClassifier.formatHostForDisplay(result.portalUrl)
                    PortalLogger.log("Portal detected (${result.statusCode}): $safeHost")
                    updateHoldNotification("Open notification on Phone to sign in")
                    sendMessageToPhone(PortalPaths.MSG_PORTAL_URL, result.portalUrl)
                }
            }
            is ProbeResult.Validated -> {
                if (sawCaptivePortal) {
                    onPortalCleared(net, "HTTP_204")
                } else if (_state.value.phase == RelayPhase.WAITING_FOR_WIFI) {
                    PortalLogger.log("Wi-Fi already has internet (HTTP 204)")
                    onPortalCleared(net, "ALREADY_ONLINE")
                }
            }
            is ProbeResult.Unreachable -> {
                // Transient while DHCP/routing settles
            }
        }
    }

    private fun onPortalCleared(network: Network, reason: String) {
        if (_state.value.phase == RelayPhase.VALIDATED) return
        sawCaptivePortal = false

        // Restore captive_portal_mode FIRST so NetworkMonitor revalidates cleanly for real
        PlanBShieldProvider.restoreIfNeeded(this, reason)
        runCatching { cm.reportNetworkConnectivity(network, true) }

        PortalLogger.log("Wi-Fi validated ($reason)! Releasing hold in 5s.")
        _state.update {
            it.copy(
                phase = RelayPhase.VALIDATED,
                planBActive = false,
            )
        }
        updateHoldNotification("Guest Wi-Fi connected!")

        scope.launch {
            sendMessageToPhone(PortalPaths.MSG_VALIDATED, reason)
        }

        autoStopJob?.cancel()
        autoStopJob = scope.launch {
            delay(5_000L)
            stopSession("VALIDATED_AUTO_STOP")
            stopSelf()
        }
    }

    private suspend fun sendMessageToPhone(path: String, payload: String) {
        try {
            val nodes = Wearable.getNodeClient(this).connectedNodes.await()
            val client = Wearable.getMessageClient(this)
            for (node in nodes) {
                client.sendMessage(node.id, path, payload.toByteArray(Charsets.UTF_8)).await()
            }
            if (nodes.isNotEmpty()) {
                PortalLogger.log("Sent ${path.substringAfterLast('/')} to phone")
            }
        } catch (e: Exception) {
            PortalLogger.warn("Message send failed", e)
        }
    }

    private fun stopSession(reason: String) {
        sessionWatchdogJob?.cancel()
        sessionWatchdogJob = null
        releaseNetworkInternal()
        PlanBShieldProvider.restoreIfNeeded(this, reason)
        val finalPhase = if (_state.value.phase == RelayPhase.VALIDATED) RelayPhase.VALIDATED else RelayPhase.IDLE
        _state.value = RelayUiState(running = false, phase = finalPhase, planBActive = false)
        PortalLogger.log("Session ended ($reason)")
    }

    private fun releaseNetworkInternal() {
        probeJob?.cancel()
        probeJob = null
        networkCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        networkCallback = null
        activeWifiNetwork = null
        WatchTunnelRouter.closeAllActiveTunnels()
    }

    override fun onDestroy() {
        stopSession("SERVICE_DESTROY")
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureNotificationChannels() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_HOLD, "PortalRelay Session", NotificationManager.IMPORTANCE_LOW)
        )
    }

    private fun buildHoldNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            1001,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_HOLD)
            .setContentTitle("PortalRelay")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat_portalrelay)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .build()
    }

    private fun updateHoldNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID_HOLD, buildHoldNotification(text))
    }

    companion object {
        private const val CHANNEL_HOLD = "portalrelay_hold"
        private const val NOTIF_ID_HOLD = 1001
        private const val MAX_SESSION_DURATION_MS = 600_000L

        const val ACTION_START = "io.github.portalrelay.wear.START"
        const val ACTION_STOP = "io.github.portalrelay.wear.STOP"
        const val ACTION_RESEND_URL = "io.github.portalrelay.wear.RESEND_URL"

        @Volatile
        var activeWifiNetwork: Network? = null
            private set

        private val tunnelCounter = AtomicInteger(0)

        private val _state = MutableStateFlow(RelayUiState())
        val state: StateFlow<RelayUiState> = _state.asStateFlow()

        fun onTunnelOpened(context: Context) {
            val n = tunnelCounter.incrementAndGet()
            _state.update { it.copy(activeTunnels = n) }
            // Extend Plan B window automatically while user is actively signing in (capped at 10m ceiling)
            PlanBShieldProvider.extendWindowIfActive(context, 180_000L)
        }

        fun onTunnelClosed() {
            val n = tunnelCounter.decrementAndGet().coerceAtLeast(0)
            _state.update { it.copy(activeTunnels = n) }
        }
    }
}
