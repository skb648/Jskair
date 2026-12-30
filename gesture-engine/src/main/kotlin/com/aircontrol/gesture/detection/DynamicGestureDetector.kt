package com.aircontrol.gesture.detection

import com.aircontrol.gesture.config.GestureEngineConfig
import com.aircontrol.gesture.model.HandInput
import com.aircontrol.gesture.model.LandmarkIndex
import com.aircontrol.gesture.model.SwipeDirection
import kotlin.concurrent.Volatile
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

/**
 * Detects dynamic swipe gestures from a sliding window of hand positions.
 *
 * Tracks BOTH wrist and index fingertip positions over a configurable time window
 * (default 350ms). The index fingertip provides more dramatic displacement during
 * swipes, making detection more reliable.
 *
 * Recognition is a [SwipeIntentArbiter] state machine fed one composite score, NOT a
 * chain of independent gates. The previous version of this class layered nine serial
 * conditions (sample count, displacement, peak velocity, axis dominance, per-axis
 * dominance for the vertical directions, moving steps, direction consistency,
 * reversals, plus a handedness-confidence veto upstream) and required ALL of them;
 * a deliberate half-second sweep failed the velocity gate, a natural arcing swipe
 * failed the dominance cone, and no threshold change could fix either, because each
 * gate was individually defensible. Now each of those quantities is a weighted
 * contribution to one intent score, two of them (hard minimum travel and a real
 * temporal-evidence floor) stay as validity floors, and the hysteresis between
 * "candidate" and "commit" is what keeps single-frame noise from toggling the output.
 *
 * MEASUREMENT UNITS: displacement and velocity are normalised by the user's own hand
 * size (wrist to middle-finger base) instead of a fraction of the frame, and the x
 * axis is multiplied by the analysis image's aspect ratio before any comparison, so a
 * horizontal and a vertical gesture of the same real length are judged identically.
 * The previous code compared `absDispX` (per-width normalisation) against `absDispY`
 * (per-height normalisation) directly, which on a 4:3 sensor mis-measured every
 * diagonal by ~25 %.
 *
 * Sensitivity (0-100) still moves the acceptance anchors, via
 * [com.aircontrol.gesture.config.GestureEngineConfig.scaledSwipeCandidateScore], and
 * stays inside the band a real gesture can reach.
 */
class DynamicGestureDetector(config: GestureEngineConfig) {
    // H-06 Fix: Make config mutable so sensitivity can be updated without recreating the engine
    @Volatile
    private var config: GestureEngineConfig = config

    /**
     * A single tracked position sample.
     */
    data class PositionSample(
        val x: Float,
        val y: Float,
        val timestampMs: Long,
    )

    /**
     * Result of swipe analysis.
     *
     * Hardening round 9: carries a normalized [confidence] (gesture-specific
     * weighting: displacement, velocity, direction consistency, step count —
     * a swipe exactly at every gate minimum scores 0.35, a clean fast swipe
     * approaches 1.0), a machine-readable [reason] for every rejection, and
     * [hadEvidence] (true once displacement passed the minimum, i.e. the
     * candidate was worth judging) so debug consumers can distinguish "nothing
     * happened" from "rejected, and why" (spec §14/§18).
     */
    data class SwipeResult(
        val detected: Boolean,
        val direction: SwipeDirection? = null,
        val displacementX: Float = 0f,
        val displacementY: Float = 0f,
        val peakVelocity: Float = 0f,
        val confidence: Float = 0f,
        val reason: SwipeRejectReason? = null,
        val hadEvidence: Boolean = false,
    )

    /**
     * Why a swipe candidate with real motion was rejected (spec §18 telemetry).
     *
     * Exactly the names `mapHoldReason` can return. The three that used to live here
     * - `VERTICAL_TOO_DIAGONAL`, `VERTICAL_NON_MONOTONIC`, `COOLDOWN` - were the labels
     * of the per-axis and vertical-monotonicity gates the recovery cycle deleted, and a
     * grep over main + test showed nothing produced or read them, so keeping them would
     * have left a reader hunting for a veto that no longer exists. A cooldown is still
     * reportable; it is carried by the phase and by
     * [SwipeDebugInfo.cooldownRemainingMs] instead of being flattened into a rejection.
     */
    enum class SwipeRejectReason {
        BELOW_DISPLACEMENT,
        DIAGONAL_AMBIGUOUS,
        TOO_SLOW,
        TOO_FEW_MOVING_STEPS,
        INCONSISTENT_DIRECTION,
        BELOW_INTENT_SCORE,
    }

    /**
     * Debug-only view of the swipe state machine, sampled after each frame (spec §18:
     * phase, intent score, both thresholds, candidate age, explicit rejection reason).
     *
     * Every value is the one the arbiter actually used for its last decision — the
     * point of the snapshot is that a user can see why the motion they just made was
     * held, so it deliberately does NOT recompute anything. Nothing in the dispatch
     * path reads it; the app layer only renders it in debug builds.
     */
    data class SwipeDebugInfo(
        val phase: SwipeIntentArbiter.Phase,
        val direction: SwipeDirection?,
        val holdReason: SwipeHoldReason?,
        val intentScore: Float,
        val candidateScore: Float,
        val commitScore: Float,
        val heldMs: Long,
        val cooldownRemainingMs: Long,
        val awaitingStillHand: Boolean,
        val displacementInHandSpans: Float,
        val peakVelocitySpansPerSecond: Float,
        val sampleCount: Int,
        val movingSteps: Int,
        val reversingSteps: Int,
        val timestampMs: Long,
    ) {
        /** One-line rendering for the debug overlay and the rate-limited logcat line. */
        fun format(): String = buildString {
            fun fmt2(v: Float): Float = if (v.isFinite()) (v * 100f).toInt() / 100f else 0f
            append("phase=").append(phase.name)
            append(" score=").append(fmt2(intentScore))
            append('/').append(fmt2(commitScore))
            append(" cand=").append(fmt2(candidateScore))
            append(" held=").append(heldMs).append("ms")
            if (direction != null) append(" dir=").append(direction.name)
            if (holdReason != null) append(" reason=").append(holdReason.name)
            if (cooldownRemainingMs > 0L) append(" cooldown=").append(cooldownRemainingMs).append("ms")
            if (awaitingStillHand) append(" awaitingStillHand")
            append(" spans=").append(fmt2(displacementInHandSpans))
            append(" steps=").append(movingSteps).append('+').append(reversingSteps).append('-')
            append(" n=").append(sampleCount)
        }
    }

    // Track both wrist and index fingertip for more reliable swipe detection
    private val wristWindow = ArrayDeque<PositionSample>()
    private val indexTipWindow = ArrayDeque<PositionSample>()
    private var lastCommittedDirection: SwipeDirection? = null
    private var lastCommittedTimestampMs: Long = Long.MIN_VALUE

    /**
     * The same points over a LONGER horizon, used only to judge the SHAPE of what is
     * happening around the throw (curvature and net-versus-path). A swipe and a wave can
     * be indistinguishable inside a 350 ms window - a quarter of a circle is a straight,
     * directed little throw - and differ completely over twice that.
     *
     * It is bounded by [MAX_SHAPE_SAMPLES] as well as by time, so no frame-rate pattern
     * can grow it without limit.
     */
    private val wristShape = ArrayDeque<PositionSample>()
    private val indexTipShape = ArrayDeque<PositionSample>()

    /**
     * The whole decision: phase, score, hysteresis, cooldown and the natural re-arm.
     * Nothing else in this class decides anything; the windows below only measure.
     */
    private val arbiter = SwipeIntentArbiter(
        candidateScore = config.swipeCandidateScore,
        commitScore = config.swipeCommitScore,
        cooldownMs = config.swipeCooldownMs,
    )

    @Volatile
    private var lastDebugDecision: SwipeIntentArbiter.Decision? = null

    @Volatile
    private var lastDebugEvidence: SwipeEvidence? = null

    @Volatile
    private var lastDebugTimestampMs: Long = 0L

    private var disallowedFrames: Int = 0

    /** Set while the machine re-arms: the next incoming sample is a boundary, not motion. */
    private var dropNextSample: Boolean = false

    /** Last sample timestamp, used to measure the incoming frame interval. */
    private var lastSampleTimestampMs: Long = Long.MIN_VALUE

    /** Exponentially smoothed frame interval (ms) of the hand frames fed in. */
    @Volatile
    private var measuredFrameIntervalMs: Long = 0L

    /**
     * Analyses one hand frame and returns whether it completes a swipe.
     *
     * [gestureAllowed] is the pose gate from [com.aircontrol.gesture.GestureEngine]:
     * false when the user is not showing an open palm. It is a policy about which
     * gestures the app is currently willing to act on, so it stays in the caller's
     * hands; a short grace window keeps a one-frame flicker in the openness estimate
     * from wiping a swipe that is mid-flight.
     *
     * The tracked point with the stronger evidence wins (index fingertip normally,
     * wrist when the fingertip is worse), so a fingertip that escapes the frame for a
     * frame degrades the gesture instead of cancelling it.
     */
    fun process(input: HandInput, gestureAllowed: Boolean = true): SwipeResult {
        val timestampMs = input.timestampMs
        arbiter.updateThresholds(
            candidateScore = config.scaledSwipeCandidateScore(),
            commitScore = config.scaledSwipeCommitScore(),
            cooldownMs = config.swipeCooldownMs,
        )
        trackFrameInterval(timestampMs)

        if (!input.isDetected) {
            clearWindows(clearShapes = true)
            arbiter.clearLastPosition()
            swipeDebugRecord(timestampMs, arbiter.decide(timestampMs, evidence = null), null)
            return SwipeResult(detected = false, confidence = 0f, hadEvidence = false)
        }

        if (!gestureAllowed) {
            if (++disallowedFrames > POSE_GATE_GRACE_FRAMES) {
                clearWindows(clearShapes = true)
                disallowedFrames = 0
                swipeDebugRecord(timestampMs, arbiter.decide(timestampMs, evidence = null), null)
            }
            return SwipeResult(detected = false, confidence = 0f, hadEvidence = false)
        }
        disallowedFrames = 0

        val aspect = aspectCorrectionFor(input)
        val rawHandScale = handScaleOf(input, aspect)
        val ruler = rawHandScale.coerceIn(MIN_PLAUSIBLE_HAND_SCALE, MAX_PLAUSIBLE_HAND_SCALE)

        val wristForStillness = input.landmarks.getOrNull(LandmarkIndex.WRIST)
        if (wristForStillness != null &&
            wristForStillness.x.isFinite() && wristForStillness.y.isFinite()
        ) {
            // Use fixed reference ruler (not frame-jittering raw handScale) so scale noise
            // never multiplies into large fake motion near bottom-right (0.8, 0.8).
            if (arbiter.noteHandPosition(
                    nowMs = timestampMs,
                    xSpans = wristForStillness.x * aspect / STILLNESS_REFERENCE_SCALE,
                    ySpans = wristForStillness.y / STILLNESS_REFERENCE_SCALE,
                )
            ) {
                clearWindows(clearShapes = true)
                dropNextSample = true
                return SwipeResult(detected = false, confidence = 0f, hadEvidence = false)
            }
        }
        val wrist = input.landmarks[LandmarkIndex.WRIST]
        val indexTip = input.landmarks[LandmarkIndex.INDEX_TIP]
        if (!wrist.x.isFinite() || !wrist.y.isFinite() ||
            !indexTip.x.isFinite() || !indexTip.y.isFinite()
        ) {
            clearWindows(clearShapes = true)
            swipeDebugRecord(timestampMs, arbiter.decide(timestampMs, evidence = null), null)
            return SwipeResult(detected = false, confidence = 0f, hadEvidence = false)
        }
        val windowMs = effectiveWindowMs()
        if (dropNextSample) {
            dropNextSample = false
            clearWindows(clearShapes = true)
            return SwipeResult(detected = false, confidence = 0f, hadEvidence = false)
        }
        val wristSample = PositionSample(wrist.x, wrist.y, timestampMs)
        val tipSample = PositionSample(indexTip.x, indexTip.y, timestampMs)
        if (isDiscontinuity(wristShape, wristSample, ruler, aspect) ||
            isDiscontinuity(wristWindow, wristSample, ruler, aspect)
        ) {
            clearWindows(clearShapes = true)
        }
        wristWindow.addLast(wristSample)
        indexTipWindow.addLast(tipSample)
        pruneWindow(wristWindow, timestampMs, windowMs)
        pruneWindow(indexTipWindow, timestampMs, windowMs)
        wristShape.addLast(wristSample)
        indexTipShape.addLast(tipSample)
        pruneWindow(wristShape, timestampMs, windowMs * SHAPE_HORIZON_MULTIPLIER)
        pruneWindow(indexTipShape, timestampMs, windowMs * SHAPE_HORIZON_MULTIPLIER)
        while (wristShape.size > MAX_SHAPE_SAMPLES) wristShape.removeFirst()
        while (indexTipShape.size > MAX_SHAPE_SAMPLES) indexTipShape.removeFirst()

        val wristEvidence = evidenceOf(wristWindow, wristShape, rawHandScale, aspect, input)
        val tipEvidence = evidenceOf(indexTipWindow, indexTipShape, rawHandScale, aspect, input)
        val evidence = when {
            wristEvidence == null -> tipEvidence
            tipEvidence == null -> wristEvidence
            else -> {
                val wristValid = isEvidenceValid(wristEvidence)
                val tipValid = isEvidenceValid(tipEvidence)
                when {
                    wristValid && !tipValid -> wristEvidence
                    tipValid && !wristValid -> tipEvidence
                    else -> {
                        val wristScore = arbiter.scoreOf(wristEvidence)
                        val tipScore = arbiter.scoreOf(tipEvidence)
                        if (tipScore > wristScore + TIP_PREFERRED_MARGIN) tipEvidence else wristEvidence
                    }
                }
            }
        }

        val decision = arbiter.decide(timestampMs, evidence).also { swipeDebugRecord(timestampMs, it, evidence) }

        if (decision.isCommit && decision.direction != null) {
            val isOpposite = lastCommittedDirection?.let { prev ->
                (prev == SwipeDirection.LEFT && decision.direction == SwipeDirection.RIGHT) ||
                (prev == SwipeDirection.RIGHT && decision.direction == SwipeDirection.LEFT) ||
                (prev == SwipeDirection.UP && decision.direction == SwipeDirection.DOWN) ||
                (prev == SwipeDirection.DOWN && decision.direction == SwipeDirection.UP)
            } ?: false

            if (isOpposite && lastCommittedTimestampMs != Long.MIN_VALUE &&
                (timestampMs - lastCommittedTimestampMs in 0L until 180L) &&
                decision.score < 0.80f
            ) {
                clearWindows(clearShapes = true)
                return SwipeResult(detected = false, confidence = 0f, hadEvidence = false)
            }

            lastCommittedDirection = decision.direction
            lastCommittedTimestampMs = timestampMs
            clearWindows(clearShapes = true)
            return SwipeResult(
                detected = true,
                direction = decision.direction,
                displacementX = evidence?.netX ?: 0f,
                displacementY = evidence?.netY ?: 0f,
                peakVelocity = evidence?.peakVelocitySpansPerSecond ?: 0f,
                confidence = decision.score,
                hadEvidence = true,
            )
        }

        return SwipeResult(
            detected = false,
            displacementX = evidence?.netX ?: 0f,
            displacementY = evidence?.netY ?: 0f,
            peakVelocity = evidence?.peakVelocitySpansPerSecond ?: 0f,
            confidence = decision.score,
            reason = decision.note?.let { mapHoldReason(it) },
            hadEvidence = evidence?.hasMeaningfulTravel(SwipeIntentArbiter.MIN_COMMIT_SPANS) == true,
        )
    }

    private fun isEvidenceValid(evidence: SwipeEvidence): Boolean =
        evidence.sampleCount >= SwipeEvidence.MIN_SAMPLES &&
            evidence.movingSteps >= SwipeIntentArbiter.MIN_MOVING_STEPS &&
            evidence.trackingQuality >= SwipeIntentArbiter.TRACKING_UNCERTAIN &&
            evidence.landmarkResolution >= SwipeIntentArbiter.MIN_TRUSTED_HAND_RESOLUTION &&
            evidence.pathEfficiency >= SwipeIntentArbiter.PATH_EFFICIENCY_MIN &&
            evidence.headingDriftDeg <= SwipeIntentArbiter.MAX_HEADING_DRIFT_DEG &&
            evidence.direction != null

    /** Store the pair the debug snapshot renders. Kept in one place so no decide()
     *  site can be added later without its snapshot being updated. */
    private fun swipeDebugRecord(
        nowMs: Long,
        decision: SwipeIntentArbiter.Decision,
        evidence: SwipeEvidence?,
    ) {
        lastDebugDecision = decision
        lastDebugEvidence = evidence
        lastDebugTimestampMs = nowMs
    }

    /**
     * The swipe machine's own view of the current motion, for debug instrumentation.
     * Safe to call from any thread (see the fields' `@Volatile`).
     */
    fun swipeDebugInfo(): SwipeDebugInfo {
        val decision = lastDebugDecision
        val evidence = lastDebugEvidence
        val frameMs = lastDebugTimestampMs
        return SwipeDebugInfo(
            phase = arbiter.currentPhase,
            direction = decision?.direction,
            holdReason = decision?.note,
            intentScore = decision?.score ?: 0f,
            candidateScore = arbiter.candidateScore,
            commitScore = arbiter.commitScore,
            heldMs = decision?.heldMs ?: 0L,
            cooldownRemainingMs = arbiter.cooldownRemainingMs(frameMs),
            awaitingStillHand = arbiter.isAwaitingStillHand,
            displacementInHandSpans = evidence?.displacementInHandSpans ?: 0f,
            peakVelocitySpansPerSecond = evidence?.peakVelocitySpansPerSecond ?: 0f,
            sampleCount = evidence?.sampleCount ?: 0,
            movingSteps = evidence?.movingSteps ?: 0,
            reversingSteps = evidence?.reversingSteps ?: 0,
            timestampMs = frameMs,
        )
    }

    private fun aspectCorrectionFor(input: HandInput): Float {
        val ratio = input.frameAspectRatio
        return if (ratio.isFinite() && ratio in 0.4f..2.5f) ratio else 1f
    }

    private fun handScaleOf(input: HandInput, aspect: Float): Float {
        val landmarks = input.landmarks
        if (landmarks.size <= LandmarkIndex.MIDDLE_MCP) return MIN_RESOLVED_HAND_SCALE
        val wrist = landmarks[LandmarkIndex.WRIST]
        val middleBase = landmarks[LandmarkIndex.MIDDLE_MCP]
        val length = hypot((middleBase.x - wrist.x) * aspect, middleBase.y - wrist.y)
        return if (length.isFinite()) length else MIN_RESOLVED_HAND_SCALE
    }

    private fun evidenceOf(
        window: ArrayDeque<PositionSample>,
        shapeWindow: ArrayDeque<PositionSample>,
        rawHandScale: Float,
        aspect: Float,
        input: HandInput,
    ): SwipeEvidence? {
        if (window.size < SwipeEvidence.MIN_SAMPLES) return null

        val handScale = rawHandScale.coerceIn(MIN_PLAUSIBLE_HAND_SCALE, MAX_PLAUSIBLE_HAND_SCALE)
        val jitter = handScale * JITTER_FRACTION_OF_HAND
        var sumX = 0f
        var sumY = 0f
        var pathLength = 0f
        var peakVelocity = 0f
        var movingSteps = 0
        var previous = window.first()
        for (i in 1 until window.size) {
            val current = window[i]
            val dx = (current.x - previous.x) * aspect
            val dy = current.y - previous.y
            sumX += dx
            sumY += dy
            val stepLength = hypot(dx, dy)
            pathLength += stepLength
            val dtMs = current.timestampMs - previous.timestampMs
            if (dtMs > 0L) {
                val spanPerSecond = stepLength / handScale / (dtMs / 1000f)
                if (spanPerSecond.isFinite() && spanPerSecond > peakVelocity) peakVelocity = spanPerSecond
            }
            if (stepLength > jitter) movingSteps++
            previous = current
        }

        val netX = sumX
        val netY = sumY
        val magnitude = hypot(netX, netY)
        if (!magnitude.isFinite() || magnitude <= 0f) return null

        val shapeNetX = sumAxis(shapeWindow, horizontal = true, aspect)
        val shapeNetY = sumAxis(shapeWindow, horizontal = false, aspect)
        val shapePath = pathLengthOf(shapeWindow, aspect)
        val shapeNet = hypot(shapeNetX, shapeNetY)
        val shapeEfficiency = if (shapePath > jitter) {
            (shapeNet / shapePath).coerceIn(0f, 1f)
        } else {
            1f
        }
        val headingDrift = headingDriftOf(shapeWindow, aspect, jitter)
        if (!shapeNet.isFinite() || !shapeEfficiency.isFinite() || !headingDrift.isFinite()) {
            return null
        }

        val dominantIsHorizontal = abs(netX) >= abs(netY)
        val along = if (dominantIsHorizontal) abs(netX) else abs(netY)
        val across = if (dominantIsHorizontal) abs(netY) else abs(netX)
        val dominance = (along / maxOf(across, 1e-4f)).coerceAtMost(MAX_AXIS_DOMINANCE)

        val direction = if (dominance >= SwipeIntentArbiter.DOMINANCE_DIAGONAL) {
            directionFor(dominantIsHorizontal, (if (dominantIsHorizontal) netX else netY) > 0f)
        } else {
            null
        }

        val unitX = if (dominantIsHorizontal) signOf(netX) else 0f
        val unitY = if (dominantIsHorizontal) 0f else signOf(netY)
        var alongSum = 0f
        var reversingSteps = 0
        previous = window.first()
        for (i in 1 until window.size) {
            val current = window[i]
            val dx = (current.x - previous.x) * aspect
            val dy = current.y - previous.y
            val projection = dx * unitX + dy * unitY
            if (projection > 0f) {
                alongSum += projection
            }
            if (projection < -jitter) reversingSteps++
            previous = current
        }
        val consistency = if (pathLength > jitter) {
            (alongSum / pathLength).coerceIn(0f, 1f)
        } else {
            0f
        }

        val resolution = SwipeIntentArbiter.ramp(rawHandScale, MIN_RESOLVED_HAND_SCALE, TYPICAL_HAND_SCALE)

        return SwipeEvidence(
            netX = netX,
            netY = netY,
            displacementInHandSpans = magnitude / handScale,
            peakVelocitySpansPerSecond = peakVelocity,
            axisDominance = dominance,
            directionalConsistency = consistency,
            sampleCount = window.size,
            movingSteps = movingSteps,
            reversingSteps = reversingSteps,
            trackingQuality = input.confidence.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f,
            landmarkResolution = resolution,
            pathEfficiency = minOf(
                (magnitude / maxOf(pathLength, 1e-4f)).coerceIn(0f, 1f),
                shapeEfficiency,
            ),
            headingDriftDeg = headingDrift,
            direction = direction,
        )
    }

    private fun isDiscontinuity(
        window: ArrayDeque<PositionSample>,
        next: PositionSample,
        handScale: Float,
        aspect: Float,
    ): Boolean {
        val previous = window.lastOrNull() ?: return false
        val dtMs = next.timestampMs - previous.timestampMs
        if (dtMs <= 0L) return true
        val stepX = (next.x - previous.x) * aspect
        val stepY = next.y - previous.y
        val distance = hypot(stepX, stepY)
        if (!distance.isFinite() || distance / handScale / (dtMs / 1000f) > MAX_HUMAN_HAND_SPEED_SPANS_PER_S) {
            return true
        }
        if (window.size < 3) return false

        var pathSoFar = 0f
        for (i in 1 until window.size) {
            pathSoFar += hypot(
                (window[i].x - window[i - 1].x) * aspect,
                window[i].y - window[i - 1].y,
            )
        }
        val typicalStep = pathSoFar / (window.size - 1)
        if (!typicalStep.isFinite() || typicalStep <= 0f) return false
        if (typicalStep < handScale * JITTER_FRACTION_OF_HAND) return false
        if (distance <= OUTLIER_STEP_MULTIPLIER * typicalStep) return false
        val netX = (window.last().x - window.first().x) * aspect
        val netY = window.last().y - window.first().y
        val netLength = hypot(netX, netY)
        if (netLength < typicalStep) return false
        return (stepX * netX + stepY * netY) < 0f
    }

    private fun sumAxis(
        window: ArrayDeque<PositionSample>,
        horizontal: Boolean,
        aspect: Float,
    ): Float {
        var total = 0f
        for (i in 1 until window.size) {
            val dx = window[i].x - window[i - 1].x
            val dy = window[i].y - window[i - 1].y
            total += (if (horizontal) dx * aspect else dy)
        }
        return total
    }

    private fun pathLengthOf(window: ArrayDeque<PositionSample>, aspect: Float): Float {
        var total = 0f
        for (i in 1 until window.size) {
            total += hypot(
                (window[i].x - window[i - 1].x) * aspect,
                window[i].y - window[i - 1].y,
            )
        }
        return total
    }

    /**
     * Unsigned turn accumulated across meaningful path segments in degrees.
     * Sub-jitter segments are skipped so resting micro-tremor reversals (+/- 0.1 px)
     * never add 180 degrees of phantom drift and veto a straight swipe that follows.
     */
    private fun headingDriftOf(
        window: ArrayDeque<PositionSample>,
        aspect: Float,
        minSegmentLength: Float,
    ): Float {
        if (window.size < 3) return 0f
        var drift = 0.0
        var hasPrev = false
        var prevX = 0f
        var prevY = 0f
        var anchor = window.first()
        for (i in 1 until window.size) {
            val sample = window[i]
            val sx = (sample.x - anchor.x) * aspect
            val sy = sample.y - anchor.y
            val segLen = hypot(sx, sy)
            if (segLen < minSegmentLength) continue
            if (hasPrev) {
                val cross = prevX * sy - prevY * sx
                val dot = prevX * sx + prevY * sy
                if (abs(cross) > 1e-6f || dot != 0f) {
                    drift += abs(kotlin.math.atan2(cross.toDouble(), dot.toDouble()))
                }
            }
            prevX = sx
            prevY = sy
            hasPrev = true
            anchor = sample
        }
        return Math.toDegrees(drift).toFloat()
    }

    private fun mapHoldReason(reason: SwipeHoldReason): SwipeRejectReason? = when (reason) {
        SwipeHoldReason.NO_TRAVEL -> SwipeRejectReason.BELOW_DISPLACEMENT
        SwipeHoldReason.LOW_VELOCITY -> SwipeRejectReason.TOO_SLOW
        SwipeHoldReason.AMBIGUOUS_AXIS -> SwipeRejectReason.DIAGONAL_AMBIGUOUS
        SwipeHoldReason.INCONSISTENT_PATH -> SwipeRejectReason.INCONSISTENT_DIRECTION
        SwipeHoldReason.INSUFFICIENT_SAMPLES -> SwipeRejectReason.TOO_FEW_MOVING_STEPS
        SwipeHoldReason.LOW_INTENT_SCORE -> SwipeRejectReason.BELOW_INTENT_SCORE
        SwipeHoldReason.LOW_TRACKING_QUALITY,
        SwipeHoldReason.COOLDOWN,
        SwipeHoldReason.LOST_MID_GESTURE,
        -> null
    }

    private fun directionFor(horizontal: Boolean, positive: Boolean): SwipeDirection = when {
        horizontal && positive -> SwipeDirection.RIGHT
        horizontal -> SwipeDirection.LEFT
        positive -> SwipeDirection.DOWN
        else -> SwipeDirection.UP
    }

    private fun signOf(value: Float): Float = if (value >= 0f) 1f else -1f

    internal fun pruneWindow(window: ArrayDeque<PositionSample>, currentTimeMs: Long) {
        pruneWindow(window, currentTimeMs, config.swipeWindowMs)
    }

    internal fun pruneWindow(
        window: ArrayDeque<PositionSample>,
        currentTimeMs: Long,
        windowMs: Long,
    ) {
        val cutoffTime = currentTimeMs - windowMs
        while (window.isNotEmpty() && window.first().timestampMs < cutoffTime) {
            window.removeFirst()
        }
    }

    internal fun effectiveWindowMs(): Long {
        val base = config.swipeWindowMs
        if (measuredFrameIntervalMs <= 0L) return base
        val needed = MIN_SAMPLES_FOR_SWIPE * measuredFrameIntervalMs
        return maxOf(base, needed).coerceAtMost(MAX_EFFECTIVE_WINDOW_MS)
    }

    internal fun computePeakVelocity(window: ArrayDeque<PositionSample>): Float {
        if (window.size < 2) return 0f

        var peakVelocity = 0f
        for (i in 1 until window.size) {
            val prev = window[i - 1]
            val curr = window[i]

            val dt = curr.timestampMs - prev.timestampMs
            if (dt <= 0L) continue
            val dx = curr.x - prev.x
            val dy = curr.y - prev.y
            val distance = kotlin.math.sqrt(dx * dx + dy * dy)
            val velocity = distance / (dt / 1000f)

            if (velocity.isFinite() && velocity > peakVelocity) {
                peakVelocity = velocity
            }
        }
        return peakVelocity
    }

    fun reset() {
        clearWindows(clearShapes = true)
        lastSampleTimestampMs = Long.MIN_VALUE
        measuredFrameIntervalMs = 0L
        disallowedFrames = 0
        dropNextSample = false
        lastCommittedDirection = null
        lastCommittedTimestampMs = Long.MIN_VALUE
        arbiter.reset()
    }

    private fun clearWindows(clearShapes: Boolean = false) {
        wristWindow.clear()
        indexTipWindow.clear()
        if (clearShapes) {
            wristShape.clear()
            indexTipShape.clear()
        }
    }

    private fun trackFrameInterval(nowMs: Long) {
        if (lastSampleTimestampMs != Long.MIN_VALUE && nowMs > lastSampleTimestampMs) {
            val interval = (nowMs - lastSampleTimestampMs).coerceIn(1L, 1000L)
            measuredFrameIntervalMs =
                if (measuredFrameIntervalMs == 0L) interval
                else ((measuredFrameIntervalMs * 3 + interval) / 4)
        }
        if (lastSampleTimestampMs == Long.MIN_VALUE || nowMs > lastSampleTimestampMs) {
            lastSampleTimestampMs = nowMs
        }
    }

    companion object {
        private const val MIN_SAMPLES_FOR_SWIPE = 3
        private const val POSE_GATE_GRACE_FRAMES = 5
        private const val TIP_PREFERRED_MARGIN = 0.05f
        private const val MIN_RESOLVED_HAND_SCALE = 0.045f
        private const val STILLNESS_REFERENCE_SCALE = 0.20f
        private const val MIN_PLAUSIBLE_HAND_SCALE = 0.06f
        private const val MAX_PLAUSIBLE_HAND_SCALE = 0.22f
        private const val TYPICAL_HAND_SCALE = 0.11f
        private const val JITTER_FRACTION_OF_HAND = 0.055f
        private const val MAX_AXIS_DOMINANCE = 4f
        private const val SHAPE_HORIZON_MULTIPLIER = 2L
        private const val MAX_SHAPE_SAMPLES = 48
        private const val MAX_EFFECTIVE_WINDOW_MS = 1000L
        private const val MAX_HUMAN_HAND_SPEED_SPANS_PER_S = 60f
        private const val OUTLIER_STEP_MULTIPLIER = 4f
    }

    /**
     * H-06 Fix: Update the config (e.g., sensitivity change) without recreating the detector.
     * This preserves the current sliding window state and avoids losing in-progress swipe detection.
     */
    fun updateConfig(newConfig: GestureEngineConfig) {
        this.config = newConfig
        // The cooldown and both score levels are re-read from the config on the next
        // frame (see process); caching them here is what let a sensitivity change sit
        // unapplied in the earlier implementation.
    }
}
