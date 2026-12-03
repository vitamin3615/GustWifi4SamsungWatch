package io.github.portalrelay.wear

import android.content.Context

object PlanBShieldProvider : PlanBShield {
    override val isSupportedInBuild: Boolean = false
    override fun hasPermission(context: Context): Boolean = false
    override fun isActive(context: Context): Boolean = false
    override fun acquireWindow(context: Context, durationMs: Long): Boolean = false
    override fun extendWindowIfActive(context: Context, durationMs: Long) = Unit
    override fun restoreIfNeeded(context: Context, reason: String) = Unit
}
