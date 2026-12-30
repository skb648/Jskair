package com.aircontrol.nativeinput

import com.aircontrol.tracking.HandFrame
import com.aircontrol.tracking.Handedness
import com.aircontrol.tracking.Landmark3D
import kotlin.math.abs

/**
 * Phase 1 MVP adapter: existing hand-tracking output → relative HID mouse
 * deltas. Completely isolated — it only READS HandFrames; it never touches
 * CursorController, the One Euro filter, or any accessibility path, so HID
 * tuning can never affect the existing cursor.
 *
 * Anchor: the palm centre (four MCP joints + wrist), the same stable region
 * the existing cursor uses conceptually. The calculation here is an
 * independent read-only copy — no shared state with the cursor pipeline.
 *
 * Relative semantics: dx/dy in normalized camera units are scaled to HID
 * "counts" (what a physical mouse reports). Sub-count remainders are carried
 * between frames so slow drift still accumulates instead of vanishing.
 */
class NativeHidInputAdapter(
    private val input: NativeMouseInput,
    /** Optional rate-limited movement logger (inject Timber in production; null in tests). */
    private val debug: ((String) -> Unit)? = null,
) {
    private var hasPrev = false
    private var prevX = 0f
    private var prevY = 0f
    private var residualX = 0f
    private var residualY = 0f

    /** Rate-limited movement logging (never per-frame spam). */
    private var lastDebugLogMs = 0L

    fun onHandFrame(frame: HandFrame) {
        if (!frame.isDetected || frame.landmarks.size < HandFrame.LANDMARK_COUNT) {
            // Hand lost: the next detection must re-prime the anchor, otherwise
            // the jump would be reported as a huge mouse fling.
            reset()
            return
        }
        val lm = frame.landmarks
        val palmX = (lm[5].x + lm[9].x + lm[13].x + lm[17].x + lm[0].x) / 5f
        val palmY = (lm[5].y + lm[9].y + lm[13].y + lm[17].y + lm[0].y) / 5f

        // Bad tracker output (NaN/∞ under bad lighting) must never poison the
        // residuals: NaN passes float comparisons (abs(NaN) < x is false) and
        // would silently kill all later movement until the hand is lost.
        // Re-prime and wait for a clean frame instead.
        if (!palmX.isFinite() || !palmY.isFinite()) {
            reset()
            return
        }

        if (!hasPrev) {
            prevX = palmX
            prevY = palmY
            hasPrev = true
            return
        }

        val dxN = palmX - prevX
        val dyN = palmY - prevY

        // Dead zone: suppress tracker jitter while the hand is essentially
        // still, so the receiver's cursor does not creep — without discarding
        // slow intentional accumulation toward the threshold. Still drain any
        // leftover fling residual so the next tiny nudge cannot jump stale counts.
        if (abs(dxN) < DEAD_ZONE && abs(dyN) < DEAD_ZONE) {
            if (abs(residualX) >= 1f || abs(residualY) >= 1f) {
                val outX = residualX.toInt().coerceIn(-127, 127)
                val outY = residualY.toInt().coerceIn(-127, 127)
                residualX = (residualX - outX).coerceIn(-MAX_RESIDUAL_CARRY, MAX_RESIDUAL_CARRY)
                residualY = (residualY - outY).coerceIn(-MAX_RESIDUAL_CARRY, MAX_RESIDUAL_CARRY)
                if (outX != 0 || outY != 0) input.move(outX, outY)
            }
            return
        }

        prevX = palmX
        prevY = palmY

        if (dxN * residualX < 0f) residualX = 0f
        if (dyN * residualY < 0f) residualY = 0f
        residualX += dxN * GAIN
        residualY += dyN * GAIN
        val outX = residualX.toInt().coerceIn(-127, 127)
        val outY = residualY.toInt().coerceIn(-127, 127)
        // Keep only the unsent remainder, bounded so a large fling cannot saturate reports for many frames.
        residualX = (residualX - outX).coerceIn(-MAX_RESIDUAL_CARRY, MAX_RESIDUAL_CARRY)
        residualY = (residualY - outY).coerceIn(-MAX_RESIDUAL_CARRY, MAX_RESIDUAL_CARRY)

        if (outX != 0 || outY != 0) {
            input.move(outX, outY)
            if (debug != null && (lastDebugLogMs == 0L || frame.timestampMs - lastDebugLogMs > DEBUG_LOG_INTERVAL_MS || frame.timestampMs < lastDebugLogMs)) {
                lastDebugLogMs = frame.timestampMs
                debug.invoke(String.format(java.util.Locale.US, "move dx=%d dy=%d (dN=%.4f,%.4f)", outX, outY, dxN, dyN))
            }
        }
    }

    fun reset() {
        hasPrev = false
        residualX = 0f
        residualY = 0f
    }

    companion object {
        /**
         * Camera-normalized units → HID counts. A full camera-width hand sweep
         * (1.0) ≈ 1600 counts ≈ roughly one screen of cursor travel on a
         * default-sensitivity Android host.
         */
        const val GAIN = 1_600f

        /** Normalized units; tracker jitter at rest is typically below this. */
        const val DEAD_ZONE = 0.0015f

        /** Cap carried remainder to two full HID steps so a fling never stays saturated. */
        private const val MAX_RESIDUAL_CARRY = 254f

        private const val DEBUG_LOG_INTERVAL_MS = 2_000L
    }
}

/** Convenience for tests/debugging: a uniform-landmark synthetic hand frame. */
fun syntheticHandFrame(
    x: Float,
    y: Float,
    timestampMs: Long,
    confidence: Float = 0.9f,
): HandFrame {
    // Keep the palm anchor centered exactly at (x, y), but use non-collapsed
    // geometry so HandFrame.isDetected can exercise the real quality gate.
    val geometryScale = minOf(
        1f,
        (x / 0.18f).coerceAtLeast(0f),
        ((1f - x) / 0.18f).coerceAtLeast(0f),
        (y / 0.18f).coerceAtLeast(0f),
        ((1f - y) / 0.18f).coerceAtLeast(0f),
    ).coerceIn(0.5f, 1f)
    val offsets = listOf(
        0.00f to 0.05f,
        -0.03f to 0.04f, -0.02f to 0.02f, -0.01f to 0.00f, -0.01f to -0.03f,
        -0.04f to 0.00f, -0.04f to -0.05f, -0.04f to -0.09f, -0.04f to -0.13f,
        0.00f to -0.05f, 0.00f to -0.06f, 0.00f to -0.11f, 0.00f to -0.16f,
        0.04f to 0.00f, 0.04f to -0.05f, 0.04f to -0.10f, 0.04f to -0.15f,
        0.00f to 0.02f, 0.00f to -0.03f, 0.00f to -0.08f, 0.00f to -0.13f,
    )
    return HandFrame(
        landmarks = offsets.map { (dx, dy) ->
            Landmark3D(x + dx * geometryScale, y + dy * geometryScale, 0f)
        },
        handedness = Handedness.RIGHT,
        timestampMs = timestampMs,
        confidence = confidence,
    )
}
