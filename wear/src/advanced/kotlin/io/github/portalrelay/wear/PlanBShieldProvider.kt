package io.github.portalrelay.wear

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.ContextCompat

/**
 * Advanced flavor Plan B: crash-safe, reboot-safe transactional captive_portal_mode toggle.
 */
object PlanBShieldProvider : PlanBShield {
    private const val PREFS = "portalrelay_planb"
    private const val KEY_PENDING = "restore_pending"
    private const val KEY_ORIGINAL = "original_mode"
    private const val UNSET_SENTINEL = "__UNSET__"
    const val ACTION_RESTORE = "io.github.portalrelay.ACTION_RESTORE_CAPTIVE_MODE"

    override val isSupportedInBuild: Boolean = true

    override fun hasPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.WRITE_SECURE_SETTINGS,
        ) == PackageManager.PERMISSION_GRANTED
    }

    override fun isActive(context: Context): Boolean {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_PENDING, false)
    }

    override fun acquireWindow(context: Context, durationMs: Long): Boolean {
        if (!hasPermission(context)) {
            PortalLogger.warn("PlanB: WRITE_SECURE_SETTINGS not granted")
            return false
        }
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val currentRaw = Settings.Global.getString(context.contentResolver, "captive_portal_mode")
        if (!prefs.getBoolean(KEY_PENDING, false)) {
            prefs.edit()
                .putString(KEY_ORIGINAL, currentRaw ?: UNSET_SENTINEL)
                .putBoolean(KEY_PENDING, true)
                .commit()
        }
        return try {
            if (currentRaw != "0") {
                Settings.Global.putInt(context.contentResolver, "captive_portal_mode", 0)
            }
            scheduleRestoreAlarm(context, durationMs)
            PortalLogger.log("PlanB armed (${durationMs / 1000}s; orig=${currentRaw ?: "unset"})")
            true
        } catch (e: SecurityException) {
            PortalLogger.warn("PlanB write failed", e)
            prefs.edit().putBoolean(KEY_PENDING, false).commit()
            false
        }
    }

    override fun extendWindowIfActive(context: Context, durationMs: Long) {
        if (isActive(context) && hasPermission(context)) {
            scheduleRestoreAlarm(context, durationMs)
        }
    }

    override fun restoreIfNeeded(context: Context, reason: String) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_PENDING, false)) return
        val saved = prefs.getString(KEY_ORIGINAL, UNSET_SENTINEL) ?: UNSET_SENTINEL
        cancelRestoreAlarm(context)
        if (!hasPermission(context)) {
            prefs.edit().putBoolean(KEY_PENDING, false).commit()
            return
        }
        try {
            if (saved == UNSET_SENTINEL) {
                Settings.Global.putString(context.contentResolver, "captive_portal_mode", null)
            } else {
                Settings.Global.putString(context.contentResolver, "captive_portal_mode", saved)
            }
            prefs.edit().putBoolean(KEY_PENDING, false).commit()
            PortalLogger.log("PlanB restored (orig=$saved, reason=$reason)")
        } catch (e: SecurityException) {
            PortalLogger.warn("PlanB restore failed ($reason)", e)
        }
    }

    private fun scheduleRestoreAlarm(context: Context, delayMs: Long) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.set(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            SystemClock.elapsedRealtime() + delayMs,
            restorePendingIntent(context),
        )
    }

    private fun cancelRestoreAlarm(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.cancel(restorePendingIntent(context))
    }

    private fun restorePendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, CaptiveModeRestoreReceiver::class.java).apply {
            action = ACTION_RESTORE
        }
        return PendingIntent.getBroadcast(
            context,
            4012,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}

class CaptiveModeRestoreReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        PlanBShieldProvider.restoreIfNeeded(context, intent?.action ?: "broadcast")
    }
}
