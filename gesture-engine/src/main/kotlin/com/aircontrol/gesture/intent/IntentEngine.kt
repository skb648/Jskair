package com.aircontrol.gesture.intent

import com.aircontrol.gesture.model.GestureEngineState
import com.aircontrol.gesture.model.GestureEvent
import com.aircontrol.gesture.model.PinchPhase

/**
 * Deterministic arbitration between low-level recognition and executable intent.
 * Safety-first: ambiguous or low-confidence input resolves to NO_ACTION.
 */
class IntentEngine(
    private val minimumConfidence: Float = 0.55f,
    private val doubleClickWindowMs: Long = SafetyPolicy.DOUBLE_CLICK_WINDOW_MS,
) {
    init {
        require(minimumConfidence in 0f..1f)
        require(doubleClickWindowMs > 0L)
    }

    private var lastClickTimestampMs = Long.MIN_VALUE
    private var lastClickX = Float.NaN
    private var lastClickY = Float.NaN
    private var lastWasDoubleClick = false

    fun reset() {
        lastClickTimestampMs = Long.MIN_VALUE
        lastClickX = Float.NaN
        lastClickY = Float.NaN
        lastWasDoubleClick = false
    }

    fun classify(
        event: GestureEvent,
        engineState: GestureEngineState,
        confidence: Float = 1f,
        stationaryMs: Long = SafetyPolicy.CLICK_SETTLE_MS,
        movementSincePinchStart: Float = 0f,
    ): GestureIntent {
        val safeConfidence = if (confidence.isFinite()) confidence.coerceIn(0f, 1f) else 0f
        if (!isInteractiveState(engineState)) return noAction(event.timestampMs, "disarmed", safeConfidence)
        if (!confidence.isFinite() || confidence < minimumConfidence) {
            return noAction(event.timestampMs, "low-confidence", safeConfidence)
        }

        return when (event) {
            is GestureEvent.CursorMoved -> {
                if (event.isSilent) noAction(event.timestampMs, "arming", safeConfidence)
                else if (!event.x.isFinite() || !event.y.isFinite()) {
                    noAction(event.timestampMs, "invalid-coordinates", safeConfidence)
                } else GestureIntent(
                    type = IntentType.MOVE,
                    x = event.x.coerceIn(0f, 1f),
                    y = event.y.coerceIn(0f, 1f),
                    confidence = safeConfidence,
                    source = "palm-move",
                    timestampMs = event.timestampMs,
                )
            }

            is GestureEvent.Pinch -> when (event.phase) {
                PinchPhase.START -> {
                    if (!event.anchoredX.isFinite() || !event.anchoredY.isFinite()) {
                        return noAction(event.timestampMs, "invalid-coordinates", safeConfidence)
                    }
                    val x = event.anchoredX.coerceIn(0f, 1f)
                    val y = event.anchoredY.coerceIn(0f, 1f)
                    val now = event.timestampMs
                    val withinWindow = lastClickTimestampMs != Long.MIN_VALUE &&
                        (now - lastClickTimestampMs) in 1L..doubleClickWindowMs
                    val isDouble = !lastWasDoubleClick &&
                        withinWindow &&
                        SafetyPolicy.isDoubleClickCandidate(
                            confidence = safeConfidence,
                            nowMs = now,
                            lastClickMs = lastClickTimestampMs,
                            distanceSquared = distanceSquared(x, y, lastClickX, lastClickY),
                        )
                    val clickSafe = SafetyPolicy.isClickSafe(
                        confidence = safeConfidence,
                        stationaryMs = stationaryMs,
                        travel = movementSincePinchStart,
                        nowMs = now,
                        lastClickMs = if (isDouble) Long.MIN_VALUE else lastClickTimestampMs,
                    )
                    if (!clickSafe) {
                        noAction(now, "click-safety-gate", safeConfidence)
                    } else {
                        lastClickTimestampMs = now
                        lastClickX = x
                        lastClickY = y
                        lastWasDoubleClick = isDouble
                        GestureIntent(
                            type = IntentType.CLICK,
                            x = x,
                            y = y,
                            confidence = safeConfidence,
                            source = if (isDouble) "pinch-double-click" else "pinch-click",
                            timestampMs = now,
                        )
                    }
                }
                PinchPhase.MOVE -> {
                    if (!event.x.isFinite() || !event.y.isFinite()) {
                        noAction(event.timestampMs, "invalid-coordinates", safeConfidence)
                    } else GestureIntent(
                        type = IntentType.DRAG,
                        x = event.x.coerceIn(0f, 1f),
                        y = event.y.coerceIn(0f, 1f),
                        confidence = safeConfidence,
                        source = "pinch-drag",
                        timestampMs = event.timestampMs,
                    )
                }
                PinchPhase.END -> noAction(event.timestampMs, "pinch-end", safeConfidence)
            }

            is GestureEvent.Swipe -> GestureIntent(
                type = IntentType.SWIPE,
                confidence = safeConfidence,
                source = "swipe",
                timestampMs = event.timestampMs,
            )

            is GestureEvent.PoseTriggered -> noAction(event.timestampMs, "pose-awaiting-explicit-action", safeConfidence)
            is GestureEvent.CustomGestureTriggered -> {
                if (safeConfidence >= SafetyPolicy.MIN_CUSTOM_GESTURE_CONFIDENCE) {
                    noAction(event.timestampMs, "custom-awaiting-explicit-action", safeConfidence)
                } else {
                    noAction(event.timestampMs, "custom-confidence-gate", safeConfidence)
                }
            }
            is GestureEvent.PalmHome -> noAction(event.timestampMs, "palm-home-awaiting-policy", safeConfidence)
            is GestureEvent.Armed -> noAction(event.timestampMs, "armed", safeConfidence)
            is GestureEvent.Disarmed -> noAction(event.timestampMs, "disarmed", safeConfidence)
        }
    }

    private fun isInteractiveState(state: GestureEngineState): Boolean =
        state == GestureEngineState.ARMED ||
            state == GestureEngineState.EXECUTING ||
            state == GestureEngineState.COOLDOWN

    private fun noAction(timestampMs: Long, source: String, confidence: Float) = GestureIntent(
        type = IntentType.NO_ACTION,
        confidence = if (confidence.isFinite()) confidence.coerceIn(0f, 1f) else 0f,
        source = source,
        timestampMs = timestampMs,
    )

    private fun distanceSquared(x1: Float, y1: Float, x2: Float, y2: Float): Float {
        if (x2.isNaN() || y2.isNaN()) return Float.POSITIVE_INFINITY
        val dx = x1 - x2
        val dy = y1 - y2
        return dx * dx + dy * dy
    }
}
