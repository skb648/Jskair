package com.aircontrol.accessibility

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/** Distinct tactile cues for air-gesture interactions. */
enum class HapticCue {
    HOVER_TICK,
    ARMED,
    DISARMED,
    PINCH_CLICK,
    SWIPE_THUD,
}

/**
 * Tactile feedback choreographer using [VibrationEffect.Composition] primitives on API 30+
 * (when supported by hardware) with clean fallbacks to predefined effects (API 29+) and
 * short one-shots on older devices.
 */
class HapticChoreographer(private val context: Context) {

    private val vibrator: Vibrator? by lazy(LazyThreadSafetyMode.NONE) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
        }.getOrNull()
    }

    fun play(cue: HapticCue, enabled: Boolean) {
        if (!enabled) return
        val vib = vibrator ?: return
        if (!runCatching { vib.hasVibrator() }.getOrDefault(false)) return
        runCatching {
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && tryPlayComposition(vib, cue) -> Unit
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> playPredefined(vib, cue)
                else -> playLegacy(vib, cue)
            }
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private fun tryPlayComposition(vib: Vibrator, cue: HapticCue): Boolean {
        val primitives = when (cue) {
            HapticCue.HOVER_TICK -> intArrayOf(VibrationEffect.Composition.PRIMITIVE_TICK)
            HapticCue.ARMED -> intArrayOf(
                VibrationEffect.Composition.PRIMITIVE_TICK,
                VibrationEffect.Composition.PRIMITIVE_CLICK,
            )
            HapticCue.DISARMED -> intArrayOf(VibrationEffect.Composition.PRIMITIVE_TICK)
            HapticCue.PINCH_CLICK -> intArrayOf(VibrationEffect.Composition.PRIMITIVE_CLICK)
            HapticCue.SWIPE_THUD -> intArrayOf(
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    VibrationEffect.Composition.PRIMITIVE_THUD
                } else {
                    VibrationEffect.Composition.PRIMITIVE_CLICK
                },
            )
        }
        val supported = runCatching { vib.areAllPrimitivesSupported(*primitives) }.getOrDefault(false)
        if (!supported) return false

        val comp = VibrationEffect.startComposition()
        when (cue) {
            HapticCue.HOVER_TICK -> comp.addPrimitive(primitives[0], 0.35f)
            HapticCue.ARMED -> {
                comp.addPrimitive(primitives[0], 0.45f)
                comp.addPrimitive(primitives[1], 0.70f, 38)
            }
            HapticCue.DISARMED -> comp.addPrimitive(primitives[0], 0.25f)
            HapticCue.PINCH_CLICK -> comp.addPrimitive(primitives[0], 0.85f)
            HapticCue.SWIPE_THUD -> comp.addPrimitive(primitives[0], 0.60f)
        }
        vib.vibrate(comp.compose())
        return true
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private fun playPredefined(vib: Vibrator, cue: HapticCue) {
        val effectId = when (cue) {
            HapticCue.HOVER_TICK, HapticCue.DISARMED -> VibrationEffect.EFFECT_TICK
            HapticCue.ARMED -> VibrationEffect.EFFECT_DOUBLE_CLICK
            HapticCue.PINCH_CLICK -> VibrationEffect.EFFECT_CLICK
            HapticCue.SWIPE_THUD -> VibrationEffect.EFFECT_HEAVY_CLICK
        }
        vib.vibrate(VibrationEffect.createPredefined(effectId))
    }

    @Suppress("DEPRECATION")
    private fun playLegacy(vib: Vibrator, cue: HapticCue) {
        val durationMs = when (cue) {
            HapticCue.HOVER_TICK, HapticCue.DISARMED -> 8L
            HapticCue.ARMED -> 18L
            HapticCue.PINCH_CLICK -> 22L
            HapticCue.SWIPE_THUD -> 28L
        }
        vib.vibrate(durationMs)
    }
}
