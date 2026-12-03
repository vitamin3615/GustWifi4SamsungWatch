package io.github.portalrelay.wear

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.SystemClock
import android.os.UserManager
import android.provider.Settings
import androidx.core.content.ContextCompat

/**
 * Advanced flavor Plan B: crash-safe, Direct-Boot-safe transactional captive_portal_mode toggle
 * with an absolute 10-minute session ceiling so captive-portal checks can never be left disabled.
 */
object PlanBShieldProvider : PlanBShield {
    private const val PREFS = "portalrelay_planb"
    private const val KEY_PENDING = "restore_pending"
    private const val KEY_ORIGINAL = "original_mode"
    private const val KEY_MAX_DEADLINE_ELAPSED = "max_deadline_elapsed_ms"
    private const val KEY_MIGRATED_DE = "migrated_to_de"
    private const val UNSET_SENTINEL = "__UNSET__"
    private const val MAX_SESSION_MS = 600_000L // Hard 10-minute ceiling from initial acquire
    const val ACTION_RESTORE = "io.github.portalrelay.ACTION_RESTORE_CAPTIVE_MODE"

    override val isSupportedInBuild: Boolean = true

    private fun devicePrefs(context: Context): SharedPreferences {
        val appCtx = context.applicationContext
        val deCtx = appCtx.createDeviceProtectedStorageContext()
        val prefs = deCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_MIGRATED_DE, false)) {
            val um = appCtx.getSystemService(Context.USER_SERVICE) as? UserManager
            if (um == null || um.isUserUnlocked) {
                runCatching { deCtx.moveSharedPreferencesFrom(appCtx, PREFS) }
                deCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putBoolean(KEY_MIGRATED_DE, true)
                    .commit()
            }
        }
        return deCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }

    override fun hasPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.WRITE_SECURE_SETTINGS,
        ) == PackageManager.PERMISSION_GRANTED
    }

    @Synchronized
    override fun isActive(context: Context): Boolean {
        return devicePrefs(context).getBoolean(KEY_PENDING, false)
    }

    @Synchronized
    override fun acquireWindow(context: Context, durationMs: Long): Boolean {
        if (!hasPermission(context)) {
            PortalLogger.warn("PlanB: WRITE_SECURE_SETTINGS not granted")
            return false
        }
        val prefs = devicePrefs(context)
        val currentRaw = Settings.Global.getString(context.contentResolver, "captive_portal_mode")
        val now = SystemClock.elapsedRealtime()
        val boundedDuration = durationMs.coerceIn(10_000L, MAX_SESSION_MS)
        val maxDeadline = if (!prefs.getBoolean(KEY_PENDING, false)) {
            val ceiling = now + MAX_SESSION_MS
            prefs.edit()
                .putString(KEY_ORIGINAL, currentRaw ?: UNSET_SENTINEL)
                .putBoolean(KEY_PENDING, true)
                .putLong(KEY_MAX_DEADLINE_ELAPSED, ceiling)
                .commit()
            ceiling
        } else {
            val existing = prefs.getLong(KEY_MAX_DEADLINE_ELAPSED, 0L)
            if (existing > now) existing else now + MAX_SESSION_MS
        }
        val effectiveDelay = (maxDeadline - now).coerceAtMost(boundedDuration).coerceAtLeast(1_000L)
        return try {
            if (currentRaw != "0") {
                Settings.Global.putInt(context.contentResolver, "captive_portal_mode", 0)
            }
            scheduleRestoreAlarm(context, effectiveDelay)
            PortalLogger.log("PlanB armed (${effectiveDelay / 1000}s; orig=${currentRaw ?: "unset"})")
            true
        } catch (e: SecurityException) {
            PortalLogger.warn("PlanB write failed", e)
            prefs.edit()
                .putBoolean(KEY_PENDING, false)
                .remove(KEY_MAX_DEADLINE_ELAPSED)
                .commit()
            false
        }
    }

    @Synchronized
    override fun extendWindowIfActive(context: Context, durationMs: Long) {
        val prefs = devicePrefs(context)
        if (!prefs.getBoolean(KEY_PENDING, false) || !hasPermission(context)) return
        val now = SystemClock.elapsedRealtime()
        val maxDeadline = prefs.getLong(KEY_MAX_DEADLINE_ELAPSED, 0L)
        if (maxDeadline <= 0L) {
            scheduleRestoreAlarm(context, durationMs.coerceIn(10_000L, MAX_SESSION_MS))
            return
        }
        val remainingToCeiling = maxDeadline - now
        if (remainingToCeiling <= 0L) {
            restoreIfNeeded(context, "MAX_CEILING_REACHED")
            return
        }
        val nextDelay = durationMs.coerceIn(10_000L, MAX_SESSION_MS).coerceAtMost(remainingToCeiling)
        scheduleRestoreAlarm(context, nextDelay)
    }

    @Synchronized
    override fun restoreIfNeeded(context: Context, reason: String) {
        val prefs = devicePrefs(context)
        if (!prefs.getBoolean(KEY_PENDING, false)) return
        val saved = prefs.getString(KEY_ORIGINAL, UNSET_SENTINEL) ?: UNSET_SENTINEL
        cancelRestoreAlarm(context)
        if (!hasPermission(context)) {
            // Preserve KEY_PENDING so we do not lose track of the un-restored setting if permission returns
            PortalLogger.warn("PlanB restore deferred ($reason): WRITE_SECURE_SETTINGS missing")
            return
        }
        try {
            if (saved == UNSET_SENTINEL) {
                Settings.Global.putString(context.contentResolver, "captive_portal_mode", null)
            } else {
                Settings.Global.putString(context.contentResolver, "captive_portal_mode", saved)
            }
            prefs.edit()
                .putBoolean(KEY_PENDING, false)
                .remove(KEY_MAX_DEADLINE_ELAPSED)
                .commit()
            PortalLogger.log("PlanB restored (orig=$saved, reason=$reason)")
        } catch (e: SecurityException) {
            PortalLogger.warn("PlanB restore failed ($reason)", e)
        }
    }

    private fun scheduleRestoreAlarm(context: Context, delayMs: Long) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.setAndAllowWhileIdle(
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
        val intent = Intent(context.applicationContext, CaptiveModeRestoreReceiver::class.java).apply {
            action = ACTION_RESTORE
        }
        return PendingIntent.getBroadcast(
            context.applicationContext,
            4012,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}

class CaptiveModeRestoreReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
            action == Intent.ACTION_BOOT_COMPLETED ||
            action == PlanBShieldProvider.ACTION_RESTORE
        ) {
            PlanBShieldProvider.restoreIfNeeded(context, action)
        }
    }
}
