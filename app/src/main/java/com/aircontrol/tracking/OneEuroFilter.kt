package com.aircontrol.tracking

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * One Euro filter for interactive normalized coordinates.
 */
class OneEuroFilter(
    minCutoff: Float = 1.0f,
    beta: Float = 0.007f,
    dCutoff: Float = 1.0f,
) {
    private var minCutoff: Float = sanitizeCutoff(minCutoff, 1.0f)
    private var beta: Float = sanitizeBeta(beta, 0.007f)
    private var dCutoff: Float = sanitizeCutoff(dCutoff, 1.0f)
    private var prevValue: Float? = null
    private var prevTimestampMs: Long? = null
    private val valueFilter = LowPassFilter()
    private val dValueFilter = LowPassFilter()

    fun filter(value: Float, timestampMs: Long): Float {
        if (!value.isFinite()) {
            return prevValue ?: 0f
        }
        val previousTimestamp = prevTimestampMs
        if (previousTimestamp == null) {
            prevTimestampMs = timestampMs
            prevValue = value
            valueFilter.initialize(value)
            dValueFilter.initialize(0f)
            return value
        }
        val deltaMs = timestampMs - previousTimestamp
        if (deltaMs <= 0L) {
            return valueFilter.current ?: prevValue ?: value
        }

        val dt = (deltaMs / 1000.0).toFloat().coerceIn(MIN_DT, MAX_DT)
        prevTimestampMs = timestampMs

        val previousValue = prevValue ?: value
        val derivative = (value - previousValue) / dt
        prevValue = value

        val filteredDerivative = dValueFilter.filter(derivative, alpha(dt, dCutoff))
        val speed = abs(filteredDerivative)
        val cutoff = (minCutoff + beta * speed).coerceAtLeast(0.01f)
        return valueFilter.filter(value, alpha(dt, cutoff))
    }

    fun reset() {
        prevValue = null
        prevTimestampMs = null
        valueFilter.reset()
        dValueFilter.reset()
    }

    fun updateParams(minCutoff: Float, beta: Float, dCutoff: Float = this.dCutoff) {
        this.minCutoff = sanitizeCutoff(minCutoff, this.minCutoff)
        this.beta = sanitizeBeta(beta, this.beta)
        this.dCutoff = sanitizeCutoff(dCutoff, this.dCutoff)
    }

    private fun alpha(dt: Float, cutoff: Float): Float {
        val tau = 1.0f / (2.0f * Math.PI.toFloat() * cutoff.coerceAtLeast(MIN_CUTOFF))
        return (1.0f / (1.0f + tau / dt)).coerceIn(0.01f, 1.0f)
    }

    private class LowPassFilter {
        var current: Float? = null
            private set

        fun initialize(value: Float) {
            current = value
        }

        fun filter(value: Float, alpha: Float): Float {
            val prev = current
            val result = if (prev == null) value else alpha * value + (1.0f - alpha) * prev
            current = result
            return result
        }

        fun reset() {
            current = null
        }
    }

    companion object {
        private const val MIN_DT = 0.008f
        private const val MAX_DT = 0.250f
        private const val MIN_CUTOFF = 0.05f

        private fun sanitizeCutoff(value: Float, fallback: Float): Float =
            if (value.isFinite()) value.coerceAtLeast(MIN_CUTOFF) else fallback.coerceAtLeast(MIN_CUTOFF)

        private fun sanitizeBeta(value: Float, fallback: Float): Float =
            if (value.isFinite()) value.coerceAtLeast(0f) else fallback.coerceAtLeast(0f)
    }
}

/**
 * Cursor-specific filter built on [OneEuroFilter].
 *
 * - One Euro smoothing per axis (low cutoff at rest, opens up with speed).
 * - Per-axis ballistic boost: only real, fast, directionally consistent sweeps (above
 *   [FAST_SPEED_THRESHOLD] with same-sign consecutive motion) open that axis's cutoff further,
 *   so 1-frame sensor jitter or cross-axis tremor never disables smoothing.
 * - Optional velocity lead, estimated from the *filtered* signal (not raw noise), suppressed at
 *   low confidence and reset after frame gaps.
 * - Stillness lock with hysteresis: after a few near-still frames the cursor locks in place and
 *   only unlocks once the filtered point leaves a radius larger than the dead zone. This removes
 *   rest tremor without adding lag to normal motion.
 */
class CursorSmoother(
    minCutoff: Float = 1.1f,
    beta: Float = 3.0f,
    leadMs: Float = 0f,
    deadZoneNormalized: Float = DEFAULT_DEAD_ZONE_NORMALIZED,
    dCutoff: Float = 1.0f,
    expectedFrameIntervalMs: Long = 33L,
) {
    private var baseMinCutoff: Float = if (minCutoff.isFinite()) minCutoff.coerceAtLeast(0.05f) else 1.1f
    private var baseBeta: Float = if (beta.isFinite()) beta.coerceAtLeast(0f) else 3.0f
    private var baseDCutoff: Float = if (dCutoff.isFinite()) dCutoff.coerceAtLeast(0.05f) else 1.0f
    private var gapResetThresholdMs: Long = computeGapResetThresholdMs(expectedFrameIntervalMs)
    private var leadTimeSec: Float = if (leadMs.isFinite()) (leadMs / 1000f).coerceIn(0f, MAX_LEAD_TIME_SEC) else 0f
    private var activeDeadZone: Float = if (deadZoneNormalized.isFinite()) {
        deadZoneNormalized.coerceIn(MIN_DEAD_ZONE, MAX_DEAD_ZONE)
    } else {
        DEFAULT_DEAD_ZONE_NORMALIZED
    }
    private val xFilter = OneEuroFilter(baseMinCutoff, baseBeta, baseDCutoff)
    private val yFilter = OneEuroFilter(baseMinCutoff, baseBeta, baseDCutoff)
    private var lastOutputX: Float? = null
    private var lastOutputY: Float? = null
    private var lastRawX: Float? = null
    private var lastRawY: Float? = null
    private var lastBaseX: Float? = null
    private var lastBaseY: Float? = null
    private var prevDx: Float = 0f
    private var prevDy: Float = 0f
    private var velX: Float = 0f
    private var velY: Float = 0f
    private var lastTimestampMs: Long? = null
    private var resting: Boolean = false
    private var stillFrames: Int = 0

    fun filter(
        x: Float,
        y: Float,
        timestampMs: Long,
        confidence: Float = 1f,
    ): Pair<Float, Float> {
        if (!x.isFinite() || !y.isFinite()) {
            val lx = lastOutputX
            val ly = lastOutputY
            return if (lx != null && ly != null) lx to ly else 0.5f to 0.5f
        }
        val inputX = x.coerceIn(0f, 1f)
        val inputY = y.coerceIn(0f, 1f)
        val clampedConfidence = if (confidence.isFinite()) confidence.coerceIn(0f, 1f) else 0f

        val prevTime = lastTimestampMs
        val prevRawX = lastRawX
        val prevRawY = lastRawY
        var dtSec = 0f
        if (prevTime != null && prevRawX != null && prevRawY != null) {
            val deltaMs = timestampMs - prevTime
            if (deltaMs <= 0L) {
                val lx = lastOutputX
                val ly = lastOutputY
                return if (lx != null && ly != null) lx to ly else inputX to inputY
            }
            if (deltaMs > gapResetThresholdMs) {
                // Genuine tracking dropout: clear stale filter state and velocity so
                // re-acquisition snaps cleanly without extrapolating across the gap.
                velX = 0f
                velY = 0f
                prevDx = 0f
                prevDy = 0f
                lastBaseX = null
                lastBaseY = null
                resting = false
                stillFrames = 0
                xFilter.reset()
                yFilter.reset()
                xFilter.updateParams(baseMinCutoff, baseBeta, baseDCutoff)
                yFilter.updateParams(baseMinCutoff, baseBeta, baseDCutoff)
            } else {
                dtSec = (deltaMs / 1000f).coerceIn(MIN_DT_SEC, MAX_DT_SEC)
                val dx = inputX - prevRawX
                val dy = inputY - prevRawY
                val allowBoost = clampedConfidence >= MIN_CONFIDENCE_FOR_PREDICTION
                val cutoffX = axisCutoff(dx, prevDx, dtSec, allowBoost)
                val cutoffY = axisCutoff(dy, prevDy, dtSec, allowBoost)
                prevDx = dx
                prevDy = dy
                xFilter.updateParams(cutoffX, baseBeta, baseDCutoff)
                yFilter.updateParams(cutoffY, baseBeta, baseDCutoff)
            }
        }
        lastTimestampMs = timestampMs
        lastRawX = inputX
        lastRawY = inputY

        val fxBase = xFilter.filter(inputX, timestampMs)
        val fyBase = yFilter.filter(inputY, timestampMs)

        // Velocity from the filtered signal: far less noisy than raw landmarks, so the lead
        // term no longer amplifies jitter.
        val pbx = lastBaseX
        val pby = lastBaseY
        if (dtSec > 0f && pbx != null && pby != null) {
            val instVx = (fxBase - pbx) / dtSec
            val instVy = (fyBase - pby) / dtSec
            velX = (velX * VELOCITY_EMA_KEEP + instVx * (1f - VELOCITY_EMA_KEEP))
                .coerceIn(-MAX_PREDICT_VELOCITY, MAX_PREDICT_VELOCITY)
            velY = (velY * VELOCITY_EMA_KEEP + instVy * (1f - VELOCITY_EMA_KEEP))
                .coerceIn(-MAX_PREDICT_VELOCITY, MAX_PREDICT_VELOCITY)
        }
        lastBaseX = fxBase
        lastBaseY = fyBase

        val confidenceFactor = ((clampedConfidence - MIN_CONFIDENCE_FOR_PREDICTION) / 0.40f).coerceIn(0f, 1f)
        val speedNorm = sqrt(velX * velX + velY * velY)
        val leadScale = if (leadTimeSec > 0f && speedNorm > LEAD_MIN_SPEED && confidenceFactor > 0f) {
            ((speedNorm - LEAD_MIN_SPEED) / LEAD_FULL_SPEED).coerceIn(0f, 1f) * confidenceFactor
        } else {
            0f
        }
        var leadDx = velX * leadTimeSec * leadScale
        var leadDy = velY * leadTimeSec * leadScale
        val leadMag = sqrt(leadDx * leadDx + leadDy * leadDy)
        if (leadMag > MAX_LEAD_OFFSET && leadMag > 0f) {
            val scale = MAX_LEAD_OFFSET / leadMag
            leadDx *= scale
            leadDy *= scale
        }
        val fx = (fxBase + leadDx).coerceIn(0f, 1f)
        val fy = (fyBase + leadDy).coerceIn(0f, 1f)

        val oldX = lastOutputX
        val oldY = lastOutputY
        if (oldX != null && oldY != null) {
            val dx = fx - oldX
            val dy = fy - oldY
            val distance = sqrt(dx * dx + dy * dy)
            if (resting) {
                // Locked: hold until the point clearly leaves the lock radius.
                if (distance < activeDeadZone * REST_EXIT_MULTIPLIER) return oldX to oldY
                resting = false
                stillFrames = 0
            } else if (distance < activeDeadZone) {
                stillFrames++
                if (stillFrames >= REST_ENTER_FRAMES) {
                    resting = true
                    return oldX to oldY
                }
            } else {
                stillFrames = 0
            }
        }

        lastOutputX = fx
        lastOutputY = fy
        return fx to fy
    }

    private fun axisCutoff(delta: Float, prevDelta: Float, dtSec: Float, allowBoost: Boolean): Float {
        if (!allowBoost) return baseMinCutoff
        // Require consecutive same-direction motion so alternating 1-frame noise spikes
        // never blow open the filter cutoff, and evaluate each axis independently.
        val consistent = delta * prevDelta > 0f
        if (!consistent) return baseMinCutoff
        val axisSpeed = abs(delta) / dtSec
        return if (axisSpeed > FAST_SPEED_THRESHOLD) {
            val boost = ((axisSpeed - FAST_SPEED_THRESHOLD) * BALLISTIC_BOOST_FACTOR)
                .coerceAtMost(MAX_BALLISTIC_BOOST)
            baseMinCutoff + boost
        } else {
            baseMinCutoff
        }
    }

    val lastPosition: Pair<Float, Float>?
        get() {
            val lx = lastOutputX
            val ly = lastOutputY
            return if (lx != null && ly != null) lx to ly else null
        }

    fun reset() {
        xFilter.reset()
        yFilter.reset()
        lastOutputX = null
        lastOutputY = null
        lastRawX = null
        lastRawY = null
        lastBaseX = null
        lastBaseY = null
        prevDx = 0f
        prevDy = 0f
        velX = 0f
        velY = 0f
        lastTimestampMs = null
        resting = false
        stillFrames = 0
    }

    fun updateExpectedFrameIntervalMs(intervalMs: Long) {
        gapResetThresholdMs = computeGapResetThresholdMs(intervalMs)
    }

    fun updateParams(
        minCutoff: Float,
        beta: Float,
        leadMs: Float = this.leadTimeSec * 1000f,
        deadZoneNormalized: Float = this.activeDeadZone,
        dCutoff: Float = this.baseDCutoff,
    ) {
        if (minCutoff.isFinite()) this.baseMinCutoff = minCutoff.coerceAtLeast(0.05f)
        if (beta.isFinite()) this.baseBeta = beta.coerceAtLeast(0f)
        if (dCutoff.isFinite()) this.baseDCutoff = dCutoff.coerceAtLeast(0.05f)
        if (leadMs.isFinite()) this.leadTimeSec = (leadMs / 1000f).coerceIn(0f, MAX_LEAD_TIME_SEC)
        if (deadZoneNormalized.isFinite()) {
            this.activeDeadZone = deadZoneNormalized.coerceIn(MIN_DEAD_ZONE, MAX_DEAD_ZONE)
        }
        xFilter.updateParams(this.baseMinCutoff, this.baseBeta, this.baseDCutoff)
        yFilter.updateParams(this.baseMinCutoff, this.baseBeta, this.baseDCutoff)
    }

    companion object {
        private const val DEFAULT_DEAD_ZONE_NORMALIZED = 0.0015f
        private const val MIN_DEAD_ZONE = 0.0001f
        // Gaze needs a much larger fixation lock than the hand cursor.
        private const val MAX_DEAD_ZONE = 0.03f
        private const val MIN_DT_SEC = 0.008f
        private const val MAX_DT_SEC = 0.250f
        // Normalized screens per second. Below this, motion is treated as precise/noise.
        private const val FAST_SPEED_THRESHOLD = 0.6f
        private const val BALLISTIC_BOOST_FACTOR = 4.0f
        private const val MAX_BALLISTIC_BOOST = 8.0f
        private const val VELOCITY_EMA_KEEP = 0.5f
        private const val MAX_LEAD_TIME_SEC = 0.024f
        private const val MAX_PREDICT_VELOCITY = 2.5f
        private const val MAX_LEAD_OFFSET = 0.025f
        private const val LEAD_MIN_SPEED = 0.08f
        private const val LEAD_FULL_SPEED = 0.45f
        // Minimum gap reset floor above 10-12 fps pacing; scales up via 2.5x frame interval for low-FPS thermal modes.
        private const val GAP_RESET_THRESHOLD_MS = 250L
        private const val MIN_CONFIDENCE_FOR_PREDICTION = 0.45f
        private const val REST_ENTER_FRAMES = 3
        private const val REST_EXIT_MULTIPLIER = 2.0f

        private fun computeGapResetThresholdMs(expectedFrameIntervalMs: Long): Long {
            val safeInterval = expectedFrameIntervalMs.coerceIn(8L, 1_000L)
            return maxOf(GAP_RESET_THRESHOLD_MS, (safeInterval * 2.5).toLong())
        }
    }
}
