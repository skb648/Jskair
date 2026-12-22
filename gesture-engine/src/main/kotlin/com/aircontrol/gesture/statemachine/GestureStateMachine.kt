package com.aircontrol.gesture.statemachine

import com.aircontrol.gesture.config.GestureEngineConfig
import com.aircontrol.gesture.model.GestureEngineState
import com.aircontrol.gesture.model.Pose
import kotlin.concurrent.Volatile

/** Fix (verified G11): holding a volume thumb pose repeats a step at this cadence. */
private const val HOLD_REPEAT_INTERVAL_MS = 450L

/**
 * State machine governing the gesture engine's armed/disarmed lifecycle.
 *
 * State transitions:
 *   DISARMED → ARMING: Open palm detected
 *   ARMING → ARMED: Open palm held for [GestureEngineConfig.armingDurationMs]
 *   ARMING → DISARMED: Palm lost before arming timeout
 *   ARMED → EXECUTING: Gesture triggered (swipe, pinch, pose)
 *   EXECUTING → COOLDOWN: Gesture fired, entering cooldown
 *   COOLDOWN → ARMED: Cooldown duration elapsed
 *   Any → DISARMED: No hand for [GestureEngineConfig.autoDisarmTimeoutMs]
 *   ARMED → DISARMED: FIST held for [GestureEngineConfig.fistDisarmDurationMs]
 *
 * RAPID-FIRE HOLD PREVENTION (Bug #3 Fix):
 *   When a pose triggers EXECUTING, its value is recorded in [lastExecutedPose].
 *   After COOLDOWN → ARMED, the same held pose will NOT trigger EXECUTING again —
 *   the user must first return to a neutral pose (NONE or POINTING) to clear
 *   [lastExecutedPose]. This prevents a single held VICTORY/THUMB_UP/etc. from
 *   firing the same action on every cooldown cycle (e.g., volume ramping to max
 *   in one continuous hold).
 *
 * Every state transition is tracked and can be observed for UI rendering.
 */
class GestureStateMachine(config: GestureEngineConfig) {
    // H-06 Fix: Make config mutable so sensitivity can be updated without recreating the engine
    @Volatile
    private var config: GestureEngineConfig = config

    /** Current state of the machine. */
    @Volatile
    var currentState: GestureEngineState = GestureEngineState.DISARMED
        private set

    /** Timestamp when the current state was entered. */
    @Volatile
    private var stateEntryTimeMs: Long = 0L

    /** Timestamp of the last hand detection. */
    @Volatile
    private var lastHandDetectedTimeMs: Long = 0L

    /** Whether a hand has been detected at least once since reset. */
    private var hasLastHandDetected: Boolean = false

    /** How long the FIST pose has been held continuously. */
    @Volatile
    private var fistHoldStartMs: Long = 0L
    @Volatile
    private var fistWasHeld: Boolean = false

    @Volatile
    private var lastExecutedPose: Pose = Pose.NONE

    @Volatile
    private var lastExecutedPoseMs: Long = Long.MIN_VALUE

    /** Per-frame inputs supplied by [process] (see its parameter docs). */
    private var currentFistLike: Boolean = false
    private var currentSuppressExecution: Boolean = false

    /** Arming progress: 0.0 to 1.0, where 1.0 means fully armed. */
    @Volatile
    var armingProgress: Float = 0f
        private set

    data class TransitionResult(
        val stateChanged: Boolean,
        val previousState: GestureEngineState,
        val newState: GestureEngineState,
        val shouldExecute: Boolean,
    )

    fun process(
        pose: Pose,
        handDetected: Boolean,
        timestampMs: Long,
        fistLike: Boolean = pose == Pose.FIST,
        suppressPoseExecution: Boolean = false,
    ): TransitionResult {
        currentFistLike = fistLike
        currentSuppressExecution = suppressPoseExecution
        val previousState = currentState

        if (handDetected) {
            lastHandDetectedTimeMs = timestampMs
            hasLastHandDetected = true
        }

        when (currentState) {
            GestureEngineState.DISARMED -> processDisarmed(pose, handDetected)
            GestureEngineState.ARMING -> processArming(pose, handDetected, timestampMs)
            GestureEngineState.ARMED -> processArmed(pose, handDetected, timestampMs)
            GestureEngineState.EXECUTING -> processExecuting()
            GestureEngineState.COOLDOWN -> processCooldown(timestampMs)
        }

        val stateChanged = previousState != currentState
        if (stateChanged) {
            stateEntryTimeMs = timestampMs
        }

        val shouldExecute = currentState == GestureEngineState.EXECUTING &&
            previousState == GestureEngineState.ARMED

        return TransitionResult(
            stateChanged = stateChanged,
            previousState = previousState,
            newState = currentState,
            shouldExecute = shouldExecute,
        )
    }

    /**
     * Promotes ARMING directly to ARMED when an intentional swipe or pinch commits
     * during arming, keeping GestureEngine and GestureStateMachine in strict sync.
     */
    fun forceArm(timestampMs: Long) {
        if (currentState == GestureEngineState.ARMING) {
            currentState = GestureEngineState.ARMED
            stateEntryTimeMs = timestampMs
            armingProgress = 1f
            lastHandDetectedTimeMs = timestampMs
            hasLastHandDetected = true
        }
    }

    private fun processDisarmed(pose: Pose, handDetected: Boolean) {
        if (handDetected && pose == Pose.OPEN_PALM) {
            transitionTo(GestureEngineState.ARMING)
        }
    }

    private fun processArming(pose: Pose, handDetected: Boolean, timestampMs: Long) {
        val elapsed = (timestampMs - stateEntryTimeMs).coerceAtLeast(0L)
        armingProgress = (elapsed.toFloat() / config.armingDurationMs).coerceIn(0f, 1f)

        if (!handDetected || pose != Pose.OPEN_PALM) {
            armingProgress = 0f
            transitionTo(GestureEngineState.DISARMED)
        } else if (elapsed >= config.armingDurationMs) {
            armingProgress = 1f
            transitionTo(GestureEngineState.ARMED)
        }
    }

    private fun processArmed(pose: Pose, handDetected: Boolean, timestampMs: Long) {
        // Auto-disarm on no hand
        if (!handDetected && hasLastHandDetected) {
            val timeSinceHand = (timestampMs - lastHandDetectedTimeMs).coerceAtLeast(0L)
            if (timeSinceHand >= config.autoDisarmTimeoutMs) {
                resetFistTracking()
                lastExecutedPose = Pose.NONE
                lastExecutedPoseMs = Long.MIN_VALUE
                transitionTo(GestureEngineState.DISARMED)
                return
            }
        }

        // Pause/reset fist-disarm while the user intentionally holds a still THUMB_UP/DOWN
        // volume pose so continuous volume adjustment >1s does not disarm the engine.
        val isDeliberateThumbHold = !currentSuppressExecution &&
            (pose == Pose.THUMB_UP || pose == Pose.THUMB_DOWN)
        if ((pose == Pose.FIST || currentFistLike) && !isDeliberateThumbHold) {
            if (!fistWasHeld) {
                fistHoldStartMs = timestampMs
                fistWasHeld = true
            } else if ((timestampMs - fistHoldStartMs).coerceAtLeast(0L) >= config.fistDisarmDurationMs) {
                resetFistTracking()
                lastExecutedPose = Pose.NONE
                lastExecutedPoseMs = Long.MIN_VALUE
                transitionTo(GestureEngineState.DISARMED)
                return
            }
        } else {
            resetFistTracking()
        }

        if (pose == Pose.NONE || pose == Pose.POINTING || pose == Pose.OPEN_PALM ||
            (currentFistLike && pose != Pose.THUMB_UP && pose != Pose.THUMB_DOWN)
        ) {
            if (lastExecutedPose != Pose.NONE) {
                lastExecutedPose = Pose.NONE
                lastExecutedPoseMs = Long.MIN_VALUE
            }
        }

        val heldLongEnoughToRepeat =
            pose == Pose.THUMB_UP || pose == Pose.THUMB_DOWN
        val isHeldRepeat = heldLongEnoughToRepeat &&
            pose == lastExecutedPose &&
            lastExecutedPoseMs != Long.MIN_VALUE &&
            (timestampMs - lastExecutedPoseMs) >= HOLD_REPEAT_INTERVAL_MS

        if (!currentSuppressExecution &&
            pose != Pose.NONE && pose != Pose.OPEN_PALM && pose != Pose.FIST &&
            pose != Pose.PINCH && pose != Pose.POINTING &&
            (pose != lastExecutedPose || isHeldRepeat)
        ) {
            lastExecutedPose = pose
            lastExecutedPoseMs = timestampMs
            transitionTo(GestureEngineState.EXECUTING)
        }
    }

    private fun processExecuting() {
        transitionTo(GestureEngineState.COOLDOWN)
    }

    /**
     * COOLDOWN: Brief pause after gesture execution. Always returns to ARMED once
     * elapsed so a single dropped frame does not break the 15s auto-disarm grace window.
     */
    private fun processCooldown(timestampMs: Long) {
        val elapsed = (timestampMs - stateEntryTimeMs).coerceAtLeast(0L)
        if (elapsed >= config.cooldownDurationMs) {
            transitionTo(GestureEngineState.ARMED)
        }
    }

    private fun transitionTo(state: GestureEngineState) {
        currentState = state
        if (state == GestureEngineState.DISARMED) {
            armingProgress = 0f
        }
    }

    private fun resetFistTracking() {
        fistWasHeld = false
        fistHoldStartMs = 0L
    }

    /** Resets the state machine to DISARMED. */
    fun reset() {
        currentState = GestureEngineState.DISARMED
        stateEntryTimeMs = 0L
        lastHandDetectedTimeMs = 0L
        hasLastHandDetected = false
        handCurrentlyDetected = false
        fistHoldStartMs = 0L
        fistWasHeld = false
        currentFistLike = false
        currentSuppressExecution = false
        lastExecutedPose = Pose.NONE
        lastExecutedPoseMs = Long.MIN_VALUE
        armingProgress = 0f
    }

    /**
     * H-06 Fix: Update the config (e.g., sensitivity change) without recreating the state machine.
     * This preserves the current state and timing, avoiding disruption of in-progress gestures.
     */
    fun updateConfig(newConfig: GestureEngineConfig) {
        this.config = newConfig
    }
}
