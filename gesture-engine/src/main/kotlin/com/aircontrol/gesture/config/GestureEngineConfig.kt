package com.aircontrol.gesture.config

/**
 * Tunable configuration for the gesture engine.
 *
 * ---------------------------------------------------------------------------
 * SENSITIVITY MODEL (Fix A-3: "the slider breaks detection at both ends")
 * ---------------------------------------------------------------------------
 * Every user-facing threshold used to be derived as `base / (0.5 + s/100)`.
 * That single formula was wrong in three ways:
 *
 *  1. At s=0 it produced *impossible* thresholds: finger extension needed a
 *     tip/PIP ratio of 2.0 (a straight finger is ~1.35-1.55) and the thumb
 *     needed an angle of 280° (max is 180°). Result: every hand read as FIST
 *     and the app could never arm.
 *  2. At s=100 it produced *always true* thresholds: finger ratio 0.67 meant a
 *     curled finger counted as extended, so everything was OPEN_PALM.
 *  3. It scaled the pinch threshold in the *wrong direction* for the pose
 *     classifier (higher sensitivity made clicking harder), while the click FSM
 *     scaled it in the *opposite* direction with a different formula. Two
 *     disagreeing definitions of "pinch" was the root of "pinch click kaam nahi
 *     karta".
 *
 * The model now used is a single bounded "ease" multiplier:
 *
 *   ease = 0.85 .. 1.15   (1.0 at sensitivity 50)
 *
 * and each threshold is `base / ease` or `base * ease` — chosen so that
 * *higher sensitivity always means easier to trigger* — then hard-clamped to a
 * physically reachable range. No slider position can make a pose impossible or
 * unconditional any more.
 *
 * @param sensitivity User sensitivity setting (0-100, default 50).
 * @param poseDebounceFrames Upper bound on the pose debounce in frames. The
 *   engine normally derives the frame count from [poseDebounceMs] and the
 *   measured frame interval, so this acts as the cap at high frame rates and as
 *   the fallback when no frame interval is known yet (Fix A-14: a fixed 3-frame
 *   debounce was 125ms at 24fps but 600ms at 5fps, which made arming feel
 *   broken after the phone warmed up).
 * @param poseDebounceMs How long a raw pose must be held before it is
 *   confirmed. Default 120ms — the same wall-clock time at 5fps and at 30fps.
 * @param fingerExtensionThreshold tip-to-wrist / PIP-to-wrist ratio above
 *   which a finger counts as extended.
 * @param thumbExtensionAngleDeg Angle at the thumb IP joint above which the
 *   thumb counts as extended.
 * @param pinchDistanceRatio THE ONE AND ONLY definition of a pinch
 *   (Fix A-6): thumb-tip to index-tip distance, divided by hand size
 *   (wrist to middle-MCP). Both the pose classifier and the click FSM read this
 *   number, so "the pose says PINCH" and "a click fires" are now the same
 *   physical event. 0.22 corresponds to fingertip pads touching for a typical
 *   hand at 2D-landmark scale.
 * @param swipeWindowMs Sliding window duration for swipe detection.
 * @param swipeDisplacementRatio Minimum displacement as a fraction of the frame
 *   dimension to qualify as a swipe.
 * @param swipeVelocityThreshold Minimum peak velocity (normalized units/sec).
 * @param swipeAxisDominanceRatio Dominant:secondary displacement ratio needed to
 *   reject diagonal ambiguity.
 * @param swipeRequiresOpenHand Swipes only fire while an open palm is held
 *   (Fix A-11). Without this, simply moving the cursor across the screen
 *   triggered a scroll — the "kab kya swipe ho jata hai" complaint.
 * @param armingDurationMs How long the open palm must be held to arm.
 * @param cooldownDurationMs Cooldown after a gesture executes.
 * @param autoDisarmTimeoutMs No hand for this long → DISARMED.
 * @param fistDisarmDurationMs FIST hold needed to disarm.
 * @param swipeCooldownMs Minimum gap between two swipe detections.
 * @param palmHomeHoldMs How long a *still, close, deliberately presented* open
 *   palm must be held in ARMED state before Palm→Home fires (Fix A-4).
 * @param palmHomeMinHandSizeNormalized Minimum hand size (wrist→middle-MCP as a
 *   fraction of frame height) for Palm→Home. A raised-hand "presentation" fills
 *   the frame; a hand resting near the keyboard does not.
 * @param palmHomeMaxCursorMovement Normalized cursor travel allowed during the
 *   palm hold. Exceeding it means the user is pointing/browsing, not holding a
 *   palm still for Home.
 * @param thumbGestureMaxVelocity Index-tip speed (normalized units/sec) below
 *   which THUMB_UP/THUMB_DOWN may fire (Fix A-12: closing the hand to disarm
 *   used to change the volume; a closing hand is moving fast, a deliberate
 *   thumb-up is held still).
 * @param thumbGestureHoldMs How long the hand must be held still before a thumb
 *   pose executes. A hand closing passes through "thumb out" for far less than
 *   this; a deliberate thumb-up is held.
 * @param calibratedPinchRatio User-calibrated pinch distance ratio from
 *   calibration. Overrides [pinchDistanceRatio] (still sensitivity-scaled and
 *   clamped to a sane band), so calibration can actually change how a click
 *   feels — previously it was clamped to 0.08, i.e. always ignored.
 */
data class GestureEngineConfig(
    val sensitivity: Int = 70,
    val poseDebounceFrames: Int = 4,
    val poseDebounceMs: Long = 120L,
    val fingerExtensionThreshold: Float = 1.0f,
    val thumbExtensionAngleDeg: Float = 140f,
    val pinchDistanceRatio: Float = 0.22f,
    // Fix (swipe latency): 500ms window + 300ms cooldown added a visible
    // 0.3–0.6s "did it register?" delay to every swipe. A fast hand swipe
    // completes in ~200–300ms; a 350ms window still holds enough intermediate
    // samples for every consistency check, and a 220ms cooldown still blocks
    // double-fires while feeling immediate.
    val swipeWindowMs: Long = 350L,
    /**
     * The two hysteresis levels of the swipe intent score, in `0..1`. These replace
     * `swipeDisplacementRatio`, `swipeVelocityThreshold` and `swipeAxisDominanceRatio`:
     * three separate hard gates that each had to pass is what made the gesture
     * unfixable by tuning, so the sensitivity slider now moves ONE number pair instead.
     * Committing is always strictly harder than becoming a candidate (enforced below).
     */
    val swipeCandidateScore: Float = 0.45f,
    val swipeCommitScore: Float = 0.62f,
    val swipeRequiresOpenHand: Boolean = true,
    val armingDurationMs: Long = 100L,
    val cooldownDurationMs: Long = 100L,
    // Fix U-1 ("app so jata hai"): a 3s no-hand timeout disarmed the engine every
    // time the user put their hand down to drink water or answer a call, forcing
    // a fresh open-palm arming ritual ~20x/day. Real idle behaviour needs a much
    // longer grace window; 15s keeps the engine warm across normal hand-down
    // pauses while still releasing control when the user actually walks away.
    val autoDisarmTimeoutMs: Long = 15_000L,
    val fistDisarmDurationMs: Long = 1000L,
    val swipeCooldownMs: Long = 180L,
    // Palm → Home is opt-in. OPEN_PALM is also the arming pose, so an always-on
    // palm-hold-to-Home threw users to the launcher right after starting tracking.
    val palmHomeEnabled: Boolean = false,
    val palmHomeHoldMs: Long = 2500L,
    // Fix #5: Reduced from 0.26f to 0.18f so user can rest forearm/elbow on table or lap
    // without forcing elevated "gorilla arm" hand posture right up against the lens.
    val palmHomeMinHandSizeNormalized: Float = 0.18f,
    val palmHomeMaxCursorMovement: Float = 0.05f,
    val thumbGestureMaxVelocity: Float = 0.35f,
    // Stable volume step adjustment (360ms discriminates intentional thumbs-up from resting/face touches)
    val thumbGestureHoldMs: Long = 360L,
    /**
     * Pinch confirmation window: 50ms provides fast responsiveness while
     * strictly rejecting single-frame oscillation noise.
     */
    val pinchConfirmMs: Long = 50L,
    /** Fast tap release (40ms) for snappy, lag-free click lift-off. */
    val pinchReleaseConfirmMs: Long = 40L,
    val calibratedPinchRatio: Float? = null,
) {
    init {
        require(sensitivity in 0..100) { "Sensitivity must be 0-100, got $sensitivity" }
        require(poseDebounceFrames > 0) { "Pose debounce frames must be positive" }
        require(poseDebounceMs > 0) { "Pose debounce ms must be positive" }
        require(fingerExtensionThreshold.isFinite() && fingerExtensionThreshold > 0f) { "Finger extension threshold must be finite positive" }
        require(thumbExtensionAngleDeg.isFinite() && thumbExtensionAngleDeg > 0f) { "Thumb extension angle must be finite positive" }
        require(pinchDistanceRatio.isFinite() && pinchDistanceRatio > 0f) { "Pinch distance ratio must be finite positive" }
        require(swipeWindowMs > 0) { "Swipe window must be positive" }
        require(swipeCandidateScore.isFinite() && swipeCandidateScore in 0f..1f) { "Swipe candidate score must be 0-1" }
        require(swipeCommitScore.isFinite() && swipeCommitScore in 0f..1f) { "Swipe commit score must be 0-1" }
        require(swipeCommitScore >= swipeCandidateScore) { "Swipe commit score must be >= candidate score" }
        require(armingDurationMs > 0) { "Arming duration must be positive" }
        require(cooldownDurationMs > 0) { "Cooldown duration must be positive" }
        require(autoDisarmTimeoutMs > 0) { "Auto-disarm timeout must be positive" }
        require(fistDisarmDurationMs > 0) { "Fist disarm duration must be positive" }
        require(swipeCooldownMs > 0) { "Swipe cooldown must be positive" }
        require(palmHomeHoldMs > 0) { "Palm home hold must be positive" }
        require(palmHomeMinHandSizeNormalized.isFinite() && palmHomeMinHandSizeNormalized >= 0f) {
            "Palm home min hand size must be finite and non-negative"
        }
        require(palmHomeMaxCursorMovement.isFinite() && palmHomeMaxCursorMovement >= 0f) {
            "Palm home max cursor movement must be finite and non-negative"
        }
        require(thumbGestureMaxVelocity.isFinite() && thumbGestureMaxVelocity > 0f) { "Thumb gesture velocity must be finite positive" }
        require(thumbGestureHoldMs >= 0) { "Thumb gesture hold must not be negative" }
        require(pinchConfirmMs >= 0) { "Pinch confirm must not be negative" }
        require(pinchReleaseConfirmMs >= 0) { "Pinch release confirm must not be negative" }
        require(calibratedPinchRatio == null || (calibratedPinchRatio.isFinite() && calibratedPinchRatio > 0f)) {
            "Calibrated pinch ratio must be null or finite positive"
        }
    }

    /**
     * Single bounded sensitivity multiplier: 0.85 at sensitivity 0, 1.0 at 50,
     * 1.15 at 100. Bounded so that no slider position can produce a threshold
     * that is physically unreachable (or always true).
     */
    val ease: Float
        get() = EASE_MIN + (sensitivity.coerceIn(0, 100) / 100f) * (EASE_MAX - EASE_MIN)

    /**
     * Swipe thresholds get a wider sensitivity band than pose thresholds
     * (0.60..1.40 vs 0.85..1.15). Reason: swipes are cheap to make more
     * forgiving — the false-positive risk is now handled structurally by
     * [swipeRequiresOpenHand] — while an over-loose *finger extension*
     * threshold silently turns a half-closed hand into an open palm.
     */
    val swipeEase: Float
        get() = SWIPE_EASE_MIN +
            (sensitivity.coerceIn(0, 100) / 100f) * (SWIPE_EASE_MAX - SWIPE_EASE_MIN)

    /**
     * Candidate level of the swipe intent score at the current sensitivity.
     *
     * Sensitivity used to divide raw thresholds, and each threshold was then
     * hard-clamped back into a band so the slider could not go where it was
     * documented to go: at sensitivity 0 the *displacement* gate still demanded
     * 0.06 of a frame and the *velocity* gate still demanded 0.9, i.e. the bottom
     * half of the slider was dead. A score is bounded by construction (0..1), so the
     * whole slider is live: the shift here is derived from the same `swipeEase` but
     * applied to the level, and it can never demand more evidence than a perfect
     * swipe produces (see [MAX_ASKABLE_COMMIT_SCORE]).
     */
    fun scaledSwipeCandidateScore(): Float =
        (swipeCandidateScore + sensitivityShift()).coerceIn(
            MIN_SWIPE_SCORE,
            (MAX_ASKABLE_COMMIT_SCORE - MIN_SWIPE_SCORE_HYSTERESIS).coerceAtMost(MAX_SWIPE_SCORE),
        )

    /** Commit level of the swipe intent score, keeping the candidate level's gap. */
    fun scaledSwipeCommitScore(): Float {
        val candidate = scaledSwipeCandidateScore()
        return maxOf(swipeCommitScore + sensitivityShift(), candidate + MIN_SWIPE_SCORE_HYSTERESIS)
            .coerceIn((candidate + MIN_SWIPE_SCORE_HYSTERESIS).coerceAtMost(MAX_ASKABLE_COMMIT_SCORE), MAX_ASKABLE_COMMIT_SCORE)
    }

    /** How far one slider position moves both score levels; symmetric around 50. */
    private fun sensitivityShift(): Float =
        ((1f / swipeEase) - 1f) * SWIPE_SCORE_SENSITIVITY_GAIN


    /**
     * THE pinch threshold (Fix A-6): used by the pose classifier *and* the click
     * FSM. A calibrated value replaces the generic one, but always passes
     * through the same sensitivity scaling and the same safety band, so a bad
     * calibration can never make clicking impossible or always-on.
     */
    fun scaledPinchDistanceRatio(): Float {
        val base = calibratedPinchRatio ?: pinchDistanceRatio
        // Calibration measures the distance at the moment of the *start* of a
        // pinch; add a small margin so the confirmed click is slightly easier
        // than the bare measurement (a held pinch is always tighter than the
        // first contact frame).
        val withMargin = if (calibratedPinchRatio != null) base * CALIBRATED_PINCH_MARGIN else base
        return (withMargin * ease).coerceIn(MIN_PINCH_DISTANCE_RATIO, MAX_PINCH_DISTANCE_RATIO)
    }

    /**
     * Hysteresis partner of [scaledPinchDistanceRatio]: the pinch is released
     * only once the fingers separate beyond this ratio. Derived (never
     * independent) so the enter/exit gap stays proportional.
     */
    fun scaledPinchReleaseRatio(): Float =
        scaledPinchDistanceRatio() * PINCH_RELEASE_HYSTERESIS

    /** Distance ratio at which fingers are considered "approaching" (hover). */
    fun scaledPinchHoverRatio(): Float =
        scaledPinchDistanceRatio() * PINCH_HOVER_HYSTERESIS

    /** Finger extension threshold, sensitivity-aware and always reachable. */
    fun scaledFingerExtensionThreshold(): Float =
        (fingerExtensionThreshold / ease).coerceIn(MIN_FINGER_THRESHOLD, MAX_FINGER_THRESHOLD)

    /** Thumb extension angle, sensitivity-aware and always < 180°. */
    fun scaledThumbExtensionAngleDeg(): Float =
        (thumbExtensionAngleDeg / ease).coerceIn(MIN_THUMB_ANGLE_DEG, MAX_THUMB_ANGLE_DEG)

    /**
     * Number of consecutive frames a pose must hold, for a given measured frame
     * interval (Fix A-14). At 24fps this is 3 frames; at 5fps it is 4 (capped),
     * so arming never becomes a 600ms wait.
     */
    fun debounceFramesFor(frameIntervalMs: Long): Int {
        if (frameIntervalMs <= 0L) return poseDebounceFrames.coerceAtLeast(1)
        val computed = kotlin.math.ceil(poseDebounceMs.toFloat() / frameIntervalMs).toInt()
        val maxFrames = if (poseDebounceFrames >= 4) maxOf(poseDebounceFrames, 16) else poseDebounceFrames
        return computed.coerceIn(1, maxFrames)
    }

    companion object {
        // Sensitivity multiplier bounds. 0.85..1.15 keeps every derived
        // threshold inside a physically meaningful band.
        const val EASE_MIN = 0.85f
        const val EASE_MAX = 1.15f

        // Reachable bands. A straight finger is 1.35-1.55 tip/PIP, so
        // [0.90, 1.12] leaves room to require a *fully* straight finger at the
        // strict end without ever demanding the impossible.
        const val MIN_FINGER_THRESHOLD = 0.90f
        const val MAX_FINGER_THRESHOLD = 1.12f

        // A straight thumb is ~165-178°, a bent one 60-110°.
        const val MIN_THUMB_ANGLE_DEG = 118f
        const val MAX_THUMB_ANGLE_DEG = 158f

        // Pinch band: 0.14 = pads must clearly touch (very deliberate),
        // 0.32 = half-closed hand clicks (too loose). The default 0.22 sits in
        // the middle and matches "fingertips touching".
        const val MIN_PINCH_DISTANCE_RATIO = 0.14f
        const val MAX_PINCH_DISTANCE_RATIO = 0.32f

        const val SWIPE_EASE_MIN = 0.60f
        const val SWIPE_EASE_MAX = 1.40f

        /**
         * A swipe score is only allowed to be asked for inside this band, so no
         * slider position can make the gesture unreachable in either direction.
         */
        const val MIN_SWIPE_SCORE = 0.25f
        const val MAX_SWIPE_SCORE = 0.80f

        /** Worst-case candidate/commit gap after scaling. */
        const val MIN_SWIPE_SCORE_HYSTERESIS = 0.12f

        /** A commit may never demand more than this, whatever the slider says. */
        const val MAX_ASKABLE_COMMIT_SCORE = 0.85f

        /** Score units per unit of 1/ease; see [scaledSwipeCandidateScore]. */
        const val SWIPE_SCORE_SENSITIVITY_GAIN = 0.20f

        // Fix (verified G10): 1.45x forced a very wide re-open to finish a
        // small pinch, so gentle clicks never completed and the click always
        // landed a beat late. 1.30 still rejects jitter but releases on a
        // natural small finger separation.
        const val PINCH_RELEASE_HYSTERESIS = 1.30f
        const val PINCH_HOVER_HYSTERESIS = 1.9f
        const val CALIBRATED_PINCH_MARGIN = 1.15f
    }
}
