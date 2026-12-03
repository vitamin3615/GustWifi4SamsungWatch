package io.github.portalrelay.phone

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.WearableListenerService
import io.github.portalrelay.protocol.PortalPaths
import io.github.portalrelay.protocol.PortalProbeClassifier
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object CompanionState {
    private val _lastPortalUrl = MutableStateFlow<String?>(null)
    val lastPortalUrl: StateFlow<String?> = _lastPortalUrl.asStateFlow()

    private val _watchValidated = MutableStateFlow(false)
    val watchValidated: StateFlow<Boolean> = _watchValidated.asStateFlow()

    fun onPortalUrl(url: String) {
        _watchValidated.value = false
        _lastPortalUrl.value = url
    }

    fun onValidated() {
        _watchValidated.value = true
    }
}

/**
 * Receives portal URL and validation messages from the Watch.
 * Validates incoming URLs strictly against http/https schemes and length limits, and masks
 * query parameters / tokens from lockscreen notifications.
 */
class PhoneDataLayerService : WearableListenerService() {

    override fun onMessageReceived(event: MessageEvent) {
        when (event.path) {
            PortalPaths.MSG_PORTAL_URL -> {
                val safeUrl = if (event.data.size <= PortalPaths.MAX_PORTAL_URL_LENGTH) {
                    val raw = String(event.data, Charsets.UTF_8)
                    PortalProbeClassifier.sanitizeAbsoluteHttpUrl(raw) ?: PortalPaths.DEFAULT_PROBE_URL
                } else {
                    PortalPaths.DEFAULT_PROBE_URL
                }
                CompanionState.onPortalUrl(safeUrl)
                postSignInNotification(event.sourceNodeId, safeUrl)
            }
            PortalPaths.MSG_VALIDATED -> {
                CompanionState.onValidated()
                clearSignInNotification()
            }
        }
    }

    private fun postSignInNotification(nodeId: String, portalUrl: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            CHANNEL_ID,
            "Watch Captive Portal Sign-In",
            NotificationManager.IMPORTANCE_HIGH,
        )
        nm.createNotificationChannel(ch)

        val openIntent = Intent(this, PortalWebViewActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(PortalWebViewActivity.EXTRA_NODE_ID, nodeId)
            putExtra(PortalWebViewActivity.EXTRA_PORTAL_URL, portalUrl)
        }
        val pi = PendingIntent.getActivity(
            this,
            2001,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val displayHost = PortalProbeClassifier.formatHostForDisplay(portalUrl)
        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_portalrelay)
            .setContentTitle("Sign in to Guest Wi-Fi for Watch")
            .setContentText("Tap to open $displayHost via Watch tunnel")
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(pi)
            .build()

        nm.notify(NOTIF_ID, notif)
    }

    private fun clearSignInNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(NOTIF_ID)
    }

    companion object {
        private const val CHANNEL_ID = "portalrelay_signin"
        private const val NOTIF_ID = 2001
    }
}
