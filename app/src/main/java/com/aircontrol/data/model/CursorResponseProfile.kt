package com.aircontrol.data.model

/**
 * Selectable cursor response profiles that govern kinematic velocity lead compensation,
 * One Euro adaptive cutoff parameters, and VSYNC sub-frame snapping.
 */
enum class CursorResponseProfile(
    val minCutoff: Float,
    val beta: Float,
    /** Kinematic velocity lead-time prediction in milliseconds to cancel camera + inference delay. */
    val leadMs: Float,
    /** Micro-deadzone radius in normalized [0..1] screen units for stillness tremor clamping. */
    val deadZoneNormalized: Float,
    /** Whether VSYNC snaps directly on the next display frame for zero interpolation lag. */
    val directVsyncSnap: Boolean,
) {
    /**
     * Instant: ultra-low-latency direct VSYNC snap with light smoothing and ~12 ms velocity lead.
     */
    INSTANT(
        minCutoff = 2.0f,
        beta = 8.0f,
        leadMs = 12.0f,
        deadZoneNormalized = 0.0010f,
        directVsyncSnap = true,
    ),

    /**
     * Balanced (default): steady at rest via stillness lock, crisp and responsive in motion
     * with a subtle 4 ms velocity lead to offset camera + inference delay.
     */
    BALANCED(
        minCutoff = 1.3f,
        beta = 4.5f,
        leadMs = 4.0f,
        deadZoneNormalized = 0.0014f,
        directVsyncSnap = false,
    ),

    /**
     * Precision: Extra stillness stabilization and fine micro-target locking for dense UI controls.
     */
    PRECISION(
        minCutoff = 0.7f,
        beta = 2.0f,
        leadMs = 0.0f,
        deadZoneNormalized = 0.0022f,
        directVsyncSnap = false,
    ),
}
