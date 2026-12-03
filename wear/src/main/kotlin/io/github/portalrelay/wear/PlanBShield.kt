package io.github.portalrelay.wear

import android.content.Context

/**
 * Transactional, crash-safe captive_portal_mode shield (Plan B).
 * - In the `standard` flavor: compile-time no-op.
 * - In the `advanced` flavor (recommended for Samsung Galaxy Watch / One UI Watch):
 *   temporarily sets captive_portal_mode=0 only during the active login window so
 *   StWifiCaptivePortalAlertActivity does not disconnect the guest Wi-Fi, then
 *   unconditionally restores the original value (including unset/null) upon real HTTP 204,
 *   service stop, timeout alarm, boot, or app launch.
 */
interface PlanBShield {
    val isSupportedInBuild: Boolean
    fun hasPermission(context: Context): Boolean
    fun isActive(context: Context): Boolean
    fun acquireWindow(context: Context, durationMs: Long = 180_000L): Boolean
    fun extendWindowIfActive(context: Context, durationMs: Long = 180_000L)
    fun restoreIfNeeded(context: Context, reason: String)
}
