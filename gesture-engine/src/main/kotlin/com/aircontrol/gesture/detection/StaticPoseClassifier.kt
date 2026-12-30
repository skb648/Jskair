package com.aircontrol.gesture.detection

import com.aircontrol.gesture.config.GestureEngineConfig
import com.aircontrol.gesture.model.FingerExtensionState
import com.aircontrol.gesture.model.HandInput
import com.aircontrol.gesture.model.Landmark3D
import com.aircontrol.gesture.model.LandmarkIndex
import com.aircontrol.gesture.model.LandmarkTemplate
import com.aircontrol.gesture.model.Pose
import kotlin.concurrent.Volatile
import kotlin.math.sqrt
import java.util.concurrent.locks.ReentrantLock

/**
 * Classifies a static hand pose from landmarks + finger extension state, with a
 * time-based debounce so the confirmation delay is the same at 5fps and at 30fps.
 *
 * Priority order (Fix A-13, "a fist may be read as PINCH"):
 *   1. FIST   — all four fingers curled (a fist also puts the thumb next to the
 *               curled index tip, which used to be classified as a pinch, so the
 *               1s disarm never counted and "fist doesn't turn it off").
 *   2. PINCH  — thumb and index tips together *while the index is extended*.
 *   3. OPEN_PALM, POINTING, VICTORY, THREE/FOUR_FINGERS
 *   4. THUMB_UP / THUMB_DOWN — only when the hand is nearly still (Fix A-12).
 *
 * Pinch uses exactly one threshold for the whole app — [GestureEngineConfig
 * .scaledPinchDistanceRatio] — which is also what the click FSM in
 * [com.aircontrol.gesture.GestureEngine] reads (Fix A-6: the pose classifier
 * used ~0.40 while the click needed 0.05, so a half-closed hand blocked other
 * poses yet still did not click).
 */
class StaticPoseClassifier(config: GestureEngineConfig) {

    @Volatile
    private var config: GestureEngineConfig = config

    private val fingerDetector = FingerExtensionDetector(config)

    // Debounce history is temporal state, not a concurrent collection. The
    // lock is deliberately local to this classifier and held only for one
    // classification turn, so unrelated camera/face work is never blocked.
    private val stateLock = ReentrantLock()
    private val poseHistory = ArrayDeque<Pose>()

    /** The last confirmed pose (after debounce). */
    @Volatile
    var confirmedPose: Pose = Pose.NONE
        private set

    /**
     * Consecutive-frame counter for the current raw pose. Drives the thumb-pose
     * grace rule below (a thumb that flicks out while the hand is closing must
     * not fire a volume change).
     */
    private var runPose: Pose = Pose.NONE
    private var runLength: Int = 0

    /**
     * Debounce length in frames. The engine updates this from the measured
     * frame interval so the *wall-clock* debounce stays [GestureEngineConfig.poseDebounceMs].
     */
    @Volatile
    var effectiveDebounceFrames: Int = config.poseDebounceFrames
        set(value) {
            field = value.coerceAtLeast(1)
        }

    /**
     * True while the hand is "fist-like": all four fingers curled. Reported to
     * the state machine so the FIST disarm hold keeps counting even if the raw
     * pose briefly reads THUMB_UP while the hand closes (Fix A-12).
     */
    @Volatile
    var lastFrameFistLike: Boolean = false
        private set

    /** The raw (pre-debounce) pose classified on the most recent frame. */
    @Volatile
    var lastRawPose: Pose = Pose.NONE
        private set

    /** The finger extension state from the most recent frame. */
    @Volatile
    var lastFingerState: FingerExtensionState = FingerExtensionState(false, false, false, false, false)
        private set

    // Templates for custom gesture matching.
    @Volatile
    private var customTemplates: List<LandmarkTemplate> = emptyList()

    /**
     * Replaces the list of user-defined templates. Pass an empty list to clear.
     */
    fun updateCustomTemplates(templates: List<LandmarkTemplate>) {
        customTemplates = templates
    }

    /**
     * Processes a hand input frame and returns the current confirmed pose after
     * applying the debounce filter. Returns [Pose.NONE] if no pose is confirmed.
     *
     * @param handVelocity Index-tip speed in normalized units/second, used to
     *   reject thumb poses made while the hand is moving (Fix A-12).
     */
    fun classify(input: HandInput, handVelocity: Float = 0f): Pose {
        stateLock.lock()
        try {
            if (!input.isDetected) {
                poseHistory.clear()
                runPose = Pose.NONE
                runLength = 0
                lastFrameFistLike = false
                lastRawPose = Pose.NONE
                lastFingerState = FingerExtensionState(false, false, false, false, false)
                confirmedPose = Pose.NONE
                return Pose.NONE
            }

            val fingerState = fingerDetector.detect(input)
            lastFingerState = fingerState
            lastFrameFistLike = fingerState.extendedFingerCount == 0
            val rawPose = classifyRaw(input, fingerState, handVelocity)
            lastRawPose = rawPose
            return applyDebounce(rawPose)
        } finally {
            stateLock.unlock()
        }
    }

    /** Returns the finger extension state for [input] without classifying. */
    fun getFingerState(input: HandInput): FingerExtensionState = fingerDetector.detect(input)

    /**
     * Raw pose classification. Poses are checked in priority order — earlier
     * checks take precedence.
     */
    internal fun classifyRaw(
        input: HandInput,
        fingerState: FingerExtensionState,
        handVelocity: Float = 0f,
    ): Pose {
        val landmarks = input.landmarks

        // 1. FIST — no digit extended at all. Checked BEFORE pinch so a closed
        //    hand (thumb resting across curled fingers, tips close together) is
        //    never mistaken for a pinch (Fix A-13).
        if (fingerState.totalExtendedCount == 0) return Pose.FIST

        val aspect = input.frameAspectRatio.takeIf { it.isFinite() && it in 0.4f..2.5f } ?: 1f

        // 2. PINCH — thumb-tip/index-tip within the one shared pinch threshold,
        //    and the index must be extended (in a fist it is not).
        if (fingerState.index && isPinch(landmarks, aspect)) return Pose.PINCH

        // 3. OPEN_PALM — at least 4 of 5 digits extended (tolerates a curled pinky).
        //    Note: this intentionally takes priority over FOUR_FINGERS (pinned by FourFingerAuditTest).
        if (fingerState.totalExtendedCount >= 4) return Pose.OPEN_PALM

        // 4. POINTING — index only.
        if (fingerState.index && !fingerState.middle && !fingerState.ring && !fingerState.pinky) {
            return Pose.POINTING
        }

        // 5. VICTORY — index + middle.
        if (fingerState.index && fingerState.middle && !fingerState.ring && !fingerState.pinky) {
            return Pose.VICTORY
        }

        // 6. THREE_FINGERS — index + middle + ring.
        if (fingerState.index && fingerState.middle && fingerState.ring && !fingerState.pinky) {
            return Pose.THREE_FINGERS
        }

        // 7. FOUR_FINGERS — unreachable while OPEN_PALM accepts totalExtendedCount >= 4.
        if (fingerState.index && fingerState.middle && fingerState.ring && fingerState.pinky) {
            return Pose.FOUR_FINGERS
        }

        // 8. THUMB_UP / THUMB_DOWN — only thumb extended, the thumb must be
        //    *clearly* extended (margin over the plain threshold), and the hand
        //    must be nearly still. Fix A-12: closing the hand to disarm passes
        //    through a moment where the thumb sticks out; that used to change the
        //    volume instead of disarming.
        if (fingerState.thumb && fingerState.extendedFingerCount == 0 &&
            handVelocity.isFinite() && handVelocity <= config.thumbGestureMaxVelocity &&
            isThumbClearlyExtended(landmarks, aspect)
        ) {
            val thumbTip = landmarks[LandmarkIndex.THUMB_TIP]
            val thumbMcp = landmarks[LandmarkIndex.THUMB_MCP]
            val wrist = landmarks[LandmarkIndex.WRIST]
            val middleBase = landmarks[LandmarkIndex.MIDDLE_MCP]
            if (!thumbTip.x.isFinite() || !thumbTip.y.isFinite() ||
                !thumbMcp.x.isFinite() || !thumbMcp.y.isFinite() ||
                !wrist.x.isFinite() || !wrist.y.isFinite() ||
                !middleBase.x.isFinite() || !middleBase.y.isFinite()
            ) {
                return Pose.NONE
            }
            val axisX = (middleBase.x - wrist.x) * aspect
            val axisY = middleBase.y - wrist.y
            val axisLen = sqrt(axisX * axisX + axisY * axisY)
            val vx = (thumbTip.x - thumbMcp.x) * aspect
            val vy = thumbTip.y - thumbMcp.y
            val vLen = sqrt(vx * vx + vy * vy)
            if (!axisLen.isFinite() || !vLen.isFinite() || vLen <= EPSILON) {
                return Pose.NONE
            }
            // Handle natural sideways fist thumbs-up/down where the palm axis is horizontal
            // and the thumb points vertically up (-vy) or down (+vy).
            if (axisLen > EPSILON && kotlin.math.abs(axisX) > kotlin.math.abs(axisY) * 1.5f) {
                val verticalDir = -vy / vLen
                return when {
                    verticalDir >= THUMB_ORIENTATION_THRESHOLD -> Pose.THUMB_UP
                    verticalDir <= -THUMB_ORIENTATION_THRESHOLD -> Pose.THUMB_DOWN
                    else -> Pose.NONE
                }
            }
            val aligned = if (axisLen > EPSILON) {
                (vx * axisX + vy * axisY) / (vLen * axisLen)
            } else {
                -vy / vLen
            }
            return when {
                aligned >= THUMB_ORIENTATION_THRESHOLD -> Pose.THUMB_UP
                aligned <= -THUMB_ORIENTATION_THRESHOLD -> Pose.THUMB_DOWN
                else -> Pose.NONE
            }
        }

        return Pose.NONE
    }

    /**
     * Detects a pinch by measuring the thumb-tip/index-tip distance normalized by
     * hand size (wrist to middle-MCP), so it works at any distance from the
     * camera at any resolution.
     */
    internal fun isPinch(landmarks: List<Landmark3D>, aspect: Float = 1f): Boolean {
        val thumbTip = landmarks[LandmarkIndex.THUMB_TIP]
        val indexTip = landmarks[LandmarkIndex.INDEX_TIP]
        val wrist = landmarks[LandmarkIndex.WRIST]
        val middleMcp = landmarks[LandmarkIndex.MIDDLE_MCP]

        // 2D on purpose: MediaPipe's Z is noisy, and 3D made the ratio jitter
        // frame-to-frame.
        val pinchDistance = distance2D(thumbTip, indexTip, aspect)
        val handSize = distance2D(wrist, middleMcp, aspect)
        if (!pinchDistance.isFinite() || !handSize.isFinite() || handSize < EPSILON) return false

        return pinchDistance / handSize < config.scaledPinchDistanceRatio()
    }

    /**
     * A thumb is "clearly" extended when its IP angle exceeds the extension
     * threshold by [THUMB_CLEAR_MARGIN_DEG]. This hysteresis is what keeps a
     * half-curled thumb (during hand closure) from registering as a thumb pose.
     */
    private fun isThumbClearlyExtended(landmarks: List<Landmark3D>, aspect: Float = 1f): Boolean {
        val angle = fingerDetector.thumbAngleDeg(landmarks, aspect)
        return angle.isFinite() && angle > config.scaledThumbExtensionAngleDeg() + THUMB_CLEAR_MARGIN_DEG
    }

    /**
     * Debounce filter: a pose is only confirmed when the same raw pose has been
     * observed for [effectiveDebounceFrames] consecutive frames.
     *
     * Fix A-14: the frame count is derived from a *duration* by the engine, so
     * confirmation always takes ~[GestureEngineConfig.poseDebounceMs] milliseconds
     * — not 600ms in 5fps scan mode.
     */
    internal fun applyDebounce(rawPose: Pose): Pose {
        stateLock.lock()
        try {
            val requiredFrames = effectiveDebounceFrames.coerceAtLeast(1)
            if (rawPose == runPose) runLength++ else {
                runPose = rawPose
                runLength = 1
            }
            poseHistory.addLast(rawPose)
            while (poseHistory.size > requiredFrames) poseHistory.removeFirst()
            if (runLength >= requiredFrames && poseHistory.all { it == rawPose }) confirmedPose = rawPose
            return confirmedPose
        } finally {
            stateLock.unlock()
        }
    }

    /** Resets the classifier state. */
    fun reset() {
        stateLock.lock()
        try {
            poseHistory.clear()
            runPose = Pose.NONE
            runLength = 0
            confirmedPose = Pose.NONE
            lastFrameFistLike = false
            lastRawPose = Pose.NONE
            lastFingerState = FingerExtensionState(false, false, false, false, false)
        } finally { stateLock.unlock() }
    }

    /** Updates the config in place (sensitivity change) preserving in-progress state. */
    fun updateConfig(newConfig: GestureEngineConfig) {
        stateLock.lock()
        try {
            this.config = newConfig
            effectiveDebounceFrames = effectiveDebounceFrames.coerceIn(1, newConfig.poseDebounceFrames.coerceAtLeast(1))
            fingerDetector.updateConfig(newConfig)
        } finally { stateLock.unlock() }
    }

    /**
     * Landmark-template matching for user-defined custom gestures. Returns the
     * best matching template if its total normalized-distance error is below
     * [LandmarkTemplate.MATCH_TOLERANCE]; null on low-confidence frames.
     */
    fun matchCustomTemplate(input: HandInput): LandmarkTemplate? {
        if (!input.confidence.isFinite() || input.confidence < MIN_TEMPLATE_MATCH_CONFIDENCE) return null
        val templates = customTemplates
        if (templates.isEmpty()) return null
        if (input.landmarks.size < HandInput.LANDMARK_COUNT) return null

        val aspect = input.frameAspectRatio.takeIf { it.isFinite() && it in 0.4f..2.5f } ?: 1f
        val landmarks = input.landmarks
        val wrist = landmarks[LandmarkIndex.WRIST]
        val middleMcp = landmarks[LandmarkIndex.MIDDLE_MCP]
        val handSize = distance2D(wrist, middleMcp, aspect)
        if (!handSize.isFinite() || handSize < EPSILON) return null

        val liveDistances = FloatArray(LandmarkTemplate.EXPECTED_DISTANCE_COUNT)
        for (i in LandmarkTemplate.TEMPLATE_LANDMARK_PAIRS.indices) {
            val (a, b) = LandmarkTemplate.TEMPLATE_LANDMARK_PAIRS[i]
            val d = distance2D(landmarks[a], landmarks[b], aspect) / handSize
            if (!d.isFinite()) return null
            liveDistances[i] = d
        }

        var bestTemplate: LandmarkTemplate? = null
        var bestError = Float.MAX_VALUE
        var secondError = Float.MAX_VALUE

        for (template in templates) {
            if (template.normalizedDistances.size != LandmarkTemplate.EXPECTED_DISTANCE_COUNT) continue
            var totalError = 0f
            var valid = true
            for (i in liveDistances.indices) {
                val expected = template.normalizedDistances[i]
                if (!expected.isFinite()) {
                    valid = false
                    break
                }
                totalError += kotlin.math.abs(liveDistances[i] - expected)
            }
            if (!valid || !totalError.isFinite()) continue
            if (totalError < bestError) {
                secondError = bestError
                bestError = totalError
                bestTemplate = template
            } else if (totalError < secondError) {
                secondError = totalError
            }
        }

        if (bestTemplate != null && bestError < LandmarkTemplate.MATCH_TOLERANCE) {
            val ambiguous = templates.size > 1 &&
                secondError <= bestError * LandmarkTemplate.AMBIGUITY_RATIO
            if (ambiguous) return null
            return bestTemplate
        }
        return null
    }

    internal fun distance2D(a: Landmark3D, b: Landmark3D, aspect: Float = 1f): Float {
        if (!a.x.isFinite() || !a.y.isFinite() || !b.x.isFinite() || !b.y.isFinite()) return Float.NaN
        val dx = (a.x - b.x) * aspect
        val dy = a.y - b.y
        return sqrt(dx * dx + dy * dy)
    }

    companion object {
        private const val EPSILON = 1e-6f

        /** Degrees of extra thumb straightness required to call a thumb pose. */
        private const val THUMB_CLEAR_MARGIN_DEG = 8f

        /** Minimum directional cosine required for THUMB_UP / THUMB_DOWN (creates neutral deadzone). */
        private const val THUMB_ORIENTATION_THRESHOLD = 0.45f

        /**
         * Minimum tracking confidence for custom template matching (aligned with SafetyPolicy).
         */
        private const val MIN_TEMPLATE_MATCH_CONFIDENCE = 0.70f
    }
}
