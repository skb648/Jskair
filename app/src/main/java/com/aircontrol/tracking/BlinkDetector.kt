package com.aircontrol.tracking

import kotlin.math.exp

/** Blink detection via the Eye Aspect Ratio (EAR). */
class BlinkDetector(
    earThreshold: Float = 0.170f,
    minBlinkMs: Long = 180L,
    maxBlinkMs: Long = 650L,
    closureDebounceFrames: Int = 1,
) {
    private val earThreshold: Float = if (earThreshold.isFinite() && earThreshold > 0f) earThreshold else 0.170f
    private var minBlinkMs: Long = minBlinkMs.coerceIn(MIN_BLINK_FLOOR_MS, MAX_MIN_BLINK_MS)
    private var maxBlinkMs: Long = maxBlinkMs.coerceIn(this.minBlinkMs + MIN_BLINK_SPAN_MS, MAX_BLINK_CEILING_MS)
    private val closureDebounceFrames: Int = closureDebounceFrames.coerceIn(1, 5)
    private var baselineOpenEar: Float = Float.NaN
    private var lastTimestampMs: Long = Long.MIN_VALUE

    private fun closureThreshold(gazeY: Float = 0.5f): Float {
        val base = if (baselineOpenEar.isNaN()) earThreshold else (baselineOpenEar * 0.72f).coerceIn(0.10f, 0.22f)
        if (!gazeY.isFinite() || gazeY <= DOWNWARD_GAZE_START_Y) return base
        val downFraction = ((gazeY - DOWNWARD_GAZE_START_Y) / (1f - DOWNWARD_GAZE_START_Y)).coerceIn(0f, 1f)
        val scale = 1f - downFraction * DOWNWARD_GAZE_THRESHOLD_DROP
        return (base * scale).coerceAtLeast(0.10f)
    }

    private fun openThreshold(gazeY: Float = 0.5f): Float = closureThreshold(gazeY) * 1.15f

    fun updateConfig(minBlinkMs: Long, maxBlinkMs: Long) {
        this.minBlinkMs = minBlinkMs.coerceIn(MIN_BLINK_FLOOR_MS, MAX_MIN_BLINK_MS)
        this.maxBlinkMs = maxBlinkMs.coerceIn(this.minBlinkMs + MIN_BLINK_SPAN_MS, MAX_BLINK_CEILING_MS)
    }

    private var closedStartMs: Long = -1L
    private var wasClosed = false
    private var minEarDuringClosure = 1.0f
    private var consecutiveClosedFrames = 0
    private var pendingClosedStartMs: Long = -1L
    private var pendingMinEar = 1.0f
    var lastBlinkClosureStartMs: Long = -1L
        private set

    fun update(ear: Float, timestampMs: Long): BlinkResult = update(ear, timestampMs, 0.5f)

    fun update(ear: Float, timestampMs: Long, gazeY: Float): BlinkResult {
        // CV failures are never click evidence. Abort an in-progress closure so
        // a later valid sample cannot turn a tracking gap into a click.
        if (!ear.isFinite() || ear < 0f) {
            abortInProgressBlink()
            if (lastTimestampMs == Long.MIN_VALUE || timestampMs > lastTimestampMs) {
                lastTimestampMs = timestampMs
            }
            return BlinkResult.NONE
        }
        var dtSec = 0f
        if (lastTimestampMs != Long.MIN_VALUE) {
            val deltaMs = timestampMs - lastTimestampMs
            if (deltaMs < 0L || deltaMs > MAX_FRAME_GAP_MS) {
                abortInProgressBlink()
                lastTimestampMs = timestampMs
                return BlinkResult.NONE
            }
            dtSec = (deltaMs / 1000f).coerceIn(0.008f, 0.45f)
        }
        lastTimestampMs = timestampMs

        val closeAt = closureThreshold(gazeY)
        val openAt = openThreshold(gazeY)
        val closed = if (wasClosed) ear < openAt else ear < closeAt
        val lookingDown = gazeY.isFinite() && gazeY > DOWNWARD_GAZE_START_Y

        // Adapt only from plausible, confidently open eyes not affected by downward lid droop.
        if (!closed && !lookingDown && ear in MIN_BASELINE_EAR..MAX_BASELINE_EAR && ear >= closeAt * 1.15f) {
            val clampedEar = ear.coerceIn(MIN_BASELINE_EAR, MAX_BASELINE_EAR)
            val alpha = if (dtSec > 0f) {
                (1f - exp(-dtSec / BASELINE_TIME_CONSTANT_SEC)).coerceIn(0.005f, 0.15f)
            } else {
                0.01f
            }
            baselineOpenEar = if (baselineOpenEar.isNaN()) clampedEar
            else baselineOpenEar + (clampedEar - baselineOpenEar) * alpha
        }

        if (closed && !wasClosed) {
            if (consecutiveClosedFrames == 0) {
                pendingClosedStartMs = timestampMs
                pendingMinEar = ear
            } else if (ear < pendingMinEar) {
                pendingMinEar = ear
            }
            consecutiveClosedFrames++
            if (consecutiveClosedFrames >= closureDebounceFrames) {
                closedStartMs = pendingClosedStartMs
                lastBlinkClosureStartMs = pendingClosedStartMs
                minEarDuringClosure = pendingMinEar
                wasClosed = true
            }
            return BlinkResult.NONE
        } else if (closed) {
            if (ear < minEarDuringClosure) minEarDuringClosure = ear
            return BlinkResult.NONE
        }

        if (!closed && wasClosed) {
            val start = closedStartMs
            val minEar = minEarDuringClosure
            clearClosureState()
            if (start >= 0L) {
                val duration = timestampMs - start
                if (duration < 0L || minEar > closeAt) return BlinkResult.NONE
                return when {
                    duration < minBlinkMs -> BlinkResult.TOO_SHORT
                    duration > maxBlinkMs -> BlinkResult.TOO_LONG
                    else -> BlinkResult.CLICK
                }
            }
            return BlinkResult.NONE
        }

        clearPendingDebounce()
        return BlinkResult.NONE
    }

    private fun clearPendingDebounce() {
        consecutiveClosedFrames = 0
        pendingClosedStartMs = -1L
        pendingMinEar = 1.0f
    }

    private fun clearClosureState() {
        closedStartMs = -1L
        wasClosed = false
        minEarDuringClosure = 1.0f
        clearPendingDebounce()
    }

    /** Reset transient state and relearn the open-eye baseline. */
    fun reset() {
        clearClosureState()
        lastBlinkClosureStartMs = -1L
        lastTimestampMs = Long.MIN_VALUE
        baselineOpenEar = Float.NaN
        abortedBlinkCount = 0
    }

    val hasInProgressBlink: Boolean
        get() = wasClosed

    private var abortedBlinkCount = 0
    fun abortedBlinkCount(): Int = abortedBlinkCount

    fun abortInProgressBlink() {
        if (wasClosed || closedStartMs >= 0L) {
            clearClosureState()
            lastBlinkClosureStartMs = -1L
            abortedBlinkCount++
        } else {
            clearPendingDebounce()
        }
    }

    fun isClosed(): Boolean = wasClosed

    companion object {
        private const val MIN_BASELINE_EAR = 0.12f
        private const val MAX_BASELINE_EAR = 0.55f
        private const val MAX_FRAME_GAP_MS = 450L
        private const val BASELINE_TIME_CONSTANT_SEC = 3.3f
        private const val DOWNWARD_GAZE_START_Y = 0.70f
        private const val DOWNWARD_GAZE_THRESHOLD_DROP = 0.15f
        private const val MIN_BLINK_FLOOR_MS = 100L
        private const val MAX_MIN_BLINK_MS = 1_500L
        private const val MIN_BLINK_SPAN_MS = 50L
        private const val MAX_BLINK_CEILING_MS = 3_000L
    }
}

enum class BlinkResult { NONE, CLICK, TOO_SHORT, TOO_LONG }
