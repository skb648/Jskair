package com.aircontrol.data.model

data class UserPreferences(
    val gesturesEnabled: Boolean = true,
    // Fix: default raised 50 → 70. At 50 the swipe displacement band required a
    // noticeably larger arm sweep than most users expect ("swipe ke liye haath
    // bahut ghumaana padta hai"); 70 lands in the comfortable part of the
    // 0.60..1.40 swipe-ease band without making accidental swipes likely.
    val sensitivity: Int = 70,
    val handPreference: HandPreference = HandPreference.ANY,
    val analysisFps: Int = 24,
    val cursorEnabled: Boolean = true,
    val hapticFeedback: Boolean = true,
    val onboardingCompleted: Boolean = false,
    val cursorSpeed: Int = 50,
    val holdDuration: Int = 600,
    val batterySaver: Boolean = false,
    val startOnBoot: Boolean = false,
    // HID POC: experimental Native HID Mouse (Bluetooth). OFF by default; the
    // whole path is isolated from the accessibility control pipeline.
    val nativeHidMouseEnabled: Boolean = false,
    // Fix (verified E2): the status pill is ON by default. It is the only
    // surface that explains why a blink/dwell/gesture was ignored; with it
    // off, rejected actions were completely silent ("kabhi chalta hai kabhi
    // nahi"). It is a small, throttled (change-only) hint, not a toast storm.
    val statusPillEnabled: Boolean = true,
    val calibratedHandSizeMm: Float = 0f,
    val calibratedPinchDistanceMm: Float = 0f,
    val isCalibrated: Boolean = false,

    // ---- Vision Pro feature toggles ----
    // F1: Dwell-to-click (cursor held still for dwellDurationMs = auto click)
    val dwellEnabled: Boolean = false,
    val dwellDurationMs: Int = 800,
    // F8: Stationary-click — ignore pinches that start while the hand is moving
    val stationaryClickEnabled: Boolean = true,
    // F4: Palm → Home gesture.
    //
    // Fix A-4: default OFF. OPEN_PALM is the pose that arms the app and the
    // natural resting pose while armed, so an enabled-by-default "hold an open
    // palm for 2s → go Home" meant users were thrown out of whatever app they
    // were using just for pausing to think. The gesture is still available (and
    // now requires a still, deliberately presented palm) for people who want it.
    val palmHomeEnabled: Boolean = false,

    // Fix A-11: only an open-palm sweep counts as a swipe, so moving the pointer
    // across the screen can never scroll the page. Turn off for swipe-while-pointing.
    val swipeRequiresOpenHand: Boolean = true,
    // Invert scroll direction (natural vs traditional swipe-to-scroll)
    val invertScrollDirection: Boolean = false,
    // F6: Sit-back mode — reduce how high the user must raise their hand
    val sitBackMode: Boolean = false,
    // F9: Reduced motion — disable pulse/glow/ripple animations
    val reducedMotion: Boolean = false,
    // F7: Cursor gain (0..100) — how much hand movement maps to screen
    val cursorGain: Int = 50,

    // ---- Eye tracking ("eye is mouse") ----
    // When enabled, the cursor follows your gaze (face landmarker) instead of the
    // index fingertip; hand pinch still performs clicks.
    val eyeTrackingEnabled: Boolean = false,
    // Gaze sensitivity (0..100) — how much eye movement maps to cursor movement.
    val gazeSensitivity: Int = 50,
    // Inverts the horizontal gaze axis (front-camera mirroring varies by device).
    val gazeInvertX: Boolean = true,

    // Blink-to-click (Eye Aspect Ratio): both eyes closed 300–800ms → click.
    val blinkClickEnabled: Boolean = false,
    // Fix A10: user-tunable minimum blink duration (ms). Natural blinks are
    // 100–250ms; the old fixed 300ms minimum demanded a slow, deliberate blink.
    // 150–500 slider range, max = min + 500.
    val blinkWindowMs: Int = 250,
    // Persisted 5-point gaze calibration coefficients (comma-separated, 6 floats).
    val gazeCalibration: String = "",
    // Fix A5: serialized personalized (head-pose-aware, 9-point ridge) gaze
    // calibration model. Empty string = not calibrated. Takes priority over
    // [gazeCalibration] when present and loadable.
    val personalizedGazeCalibration: String = "",
    // Adaptive cursor motion profile (BALANCED default for smooth, responsive control).
    val cursorResponseProfile: CursorResponseProfile = CursorResponseProfile.BALANCED,
    // Auto GPU hardware acceleration with safe CPU fallback.
    val gpuAccelerationEnabled: Boolean = false,
    // When enabled, sync analysis cadence directly to the negotiated camera sensor FPS
    // (eliminating 24-on-30 frame-skip judder) when unthrottled and active.
    val autoFpsMatch: Boolean = false,
) {
    /**
     * Legacy name for the smoothing slider. The stored key is `cursor_speed` for
     * compatibility with existing installs, but the control is labelled "Cursor
     * smoothing" in the UI and it only ever touched the filter — actual pointer
     * speed is [cursorGain]. Kept as an alias so both names stay readable at the
     * call sites.
     */
    val cursorSmoothing: Int
        get() = cursorSpeed

    /** How much hand travel maps to screen travel (the real "speed"). */
    val effectiveCursorGain: Int
        get() = cursorGain
}
