package com.tailremote.android.ui.theme

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView

enum class HapticLevel {
    /** Tabs, segmented buttons, chips, switches, slider detents */
    TICK,
    /** Host rows, toolbar icons, copy, refresh, opening sheets */
    CLICK,
    /** Right-click long-press, Power/Lock remote actions */
    HEAVY,
    /** Host started, auth unlocked, text sent, clipboard synced */
    CONFIRM,
    /** Stop sharing, rotate token, delete host, validation/connection error */
    REJECT,
}

enum class HapticStrength(val label: String) {
    STRONG("Strong"),
}

/**
 * Tiered Android haptic engine modeled on retop-app's calibrated feedback curve:
 * uses hardware primitives (LOW_TICK / CLICK / THUD) on modern linear motors (API 30+),
 * predefined effects in Strong mode, and HapticFeedbackConstants fallbacks everywhere else.
 * Automatically respects OS haptics toggle, battery saver, and in-app preference.
 */
class TailRemoteHaptics(
    private val view: View,
    private val context: Context,
) {
    @Volatile var enabled: Boolean = true
    @Volatile var strength: HapticStrength = HapticStrength.STRONG

    private val vibrator: Vibrator? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
    }.getOrNull()

    private val powerManager: PowerManager? =
        context.getSystemService(Context.POWER_SERVICE) as? PowerManager

    private val touchAttrs: VibrationAttributes? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            VibrationAttributes.Builder().setUsage(VibrationAttributes.USAGE_TOUCH).build()
        } else null
    }.getOrNull()

    private var gateCachedAt = 0L
    private var gateAllowed = true

    private fun systemAllows(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - gateCachedAt < 1000L) return gateAllowed
        val osOn = runCatching {
            @Suppress("DEPRECATION")
            Settings.System.getInt(context.contentResolver, Settings.System.HAPTIC_FEEDBACK_ENABLED, 1) != 0
        }.getOrDefault(true)
        val powerSave = powerManager?.isPowerSaveMode == true
        gateCachedAt = now
        gateAllowed = osOn && !powerSave
        return gateAllowed
    }

    fun trigger(level: HapticLevel) {
        if (!enabled || !systemAllows()) return
        runCatching {
            val v = vibrator
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && v != null) {
                val effectId = when (level) {
                    HapticLevel.TICK -> VibrationEffect.EFFECT_TICK
                    HapticLevel.CLICK -> VibrationEffect.EFFECT_CLICK
                    HapticLevel.HEAVY -> VibrationEffect.EFFECT_HEAVY_CLICK
                    HapticLevel.CONFIRM, HapticLevel.REJECT -> VibrationEffect.EFFECT_DOUBLE_CLICK
                }
                vibrate(v, VibrationEffect.createPredefined(effectId))
                return
            }
            val constant = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                when (level) {
                    HapticLevel.TICK -> HapticFeedbackConstants.CLOCK_TICK
                    HapticLevel.CLICK -> HapticFeedbackConstants.KEYBOARD_TAP
                    HapticLevel.HEAVY -> HapticFeedbackConstants.LONG_PRESS
                    HapticLevel.CONFIRM -> HapticFeedbackConstants.CONFIRM
                    HapticLevel.REJECT -> HapticFeedbackConstants.REJECT
                }
            } else {
                when (level) {
                    HapticLevel.TICK, HapticLevel.CLICK -> HapticFeedbackConstants.KEYBOARD_TAP
                    else -> HapticFeedbackConstants.LONG_PRESS
                }
            }
            view.performHapticFeedback(constant)
        }.onFailure { err ->
            Log.w("TailRemoteHaptics", "Haptic trigger failed: ${err.message}")
        }
    }

    private fun vibrate(v: Vibrator, effect: VibrationEffect) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && touchAttrs != null) {
            v.vibrate(effect, touchAttrs)
        } else {
            @Suppress("DEPRECATION")
            v.vibrate(effect)
        }
    }

    fun tick() = trigger(HapticLevel.TICK)
    fun click() = trigger(HapticLevel.CLICK)
    fun heavy() = trigger(HapticLevel.HEAVY)
    fun confirm() = trigger(HapticLevel.CONFIRM)
    fun reject() = trigger(HapticLevel.REJECT)
}

val LocalTailRemoteHaptics = compositionLocalOf<TailRemoteHaptics?> { null }

@Composable
fun rememberTailRemoteHaptics(): TailRemoteHaptics {
    val provided = LocalTailRemoteHaptics.current
    if (provided != null) return provided
    val view = LocalView.current
    val context = LocalContext.current
    return remember(view, context) { TailRemoteHaptics(view, context) }
}
