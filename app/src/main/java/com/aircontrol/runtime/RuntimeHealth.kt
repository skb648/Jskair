package com.aircontrol.runtime

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** Single source of truth for end-to-end AirControl readiness. */
object RuntimeHealth {
    data class Snapshot(
        val readiness: RuntimeReadiness = RuntimeReadiness.OFF,
        val trackingRequested: Boolean = false,
        val accessibilityConnected: Boolean = false,
        val cameraRunning: Boolean = false,
        val cameraPaused: Boolean = false,
        val handTrackerReady: Boolean = false,
        val freshFrames: Boolean = false,
        val reason: String? = null,
    ) {
        val isReady: Boolean get() = readiness == RuntimeReadiness.READY
    }

    private val _state = MutableStateFlow(Snapshot())
    val state: StateFlow<Snapshot> = _state.asStateFlow()

    fun update(
        trackingRequested: Boolean? = null,
        accessibilityConnected: Boolean? = null,
        cameraRunning: Boolean? = null,
        cameraPaused: Boolean? = null,
        handTrackerReady: Boolean? = null,
        freshFrames: Boolean? = null,
        reason: String? = null,
        clearReason: Boolean = false,
        readiness: RuntimeReadiness? = null,
    ) {
        _state.update { prev ->
            val nextTracking = trackingRequested ?: prev.trackingRequested
            val nextA11y = accessibilityConnected ?: prev.accessibilityConnected
            val nextRunning = cameraRunning ?: prev.cameraRunning
            val nextPaused = cameraPaused ?: prev.cameraPaused
            val nextTrackerReady = handTrackerReady ?: prev.handTrackerReady
            val nextFresh = freshFrames ?: prev.freshFrames
            val nextReason = if (clearReason) null else (reason ?: prev.reason)
            val nextReadiness = readiness ?: derive(
                nextTracking,
                nextA11y,
                nextRunning,
                nextPaused,
                nextTrackerReady,
                nextFresh,
                nextReason,
            )
            Snapshot(
                nextReadiness,
                nextTracking,
                nextA11y,
                nextRunning,
                nextPaused,
                nextTrackerReady,
                nextFresh,
                nextReason,
            )
        }
    }

    fun reset() {
        _state.value = Snapshot()
    }

    private fun derive(
        trackingRequested: Boolean,
        accessibilityConnected: Boolean,
        cameraRunning: Boolean,
        cameraPaused: Boolean,
        handTrackerReady: Boolean,
        freshFrames: Boolean,
        reason: String?,
    ): RuntimeReadiness = when {
        !trackingRequested -> RuntimeReadiness.OFF
        !accessibilityConnected -> RuntimeReadiness.BLOCKED
        cameraPaused -> RuntimeReadiness.PAUSED
        !cameraRunning -> RuntimeReadiness.RECOVERING
        !handTrackerReady -> RuntimeReadiness.STARTING
        !freshFrames -> RuntimeReadiness.DEGRADED
        reason != null -> RuntimeReadiness.DEGRADED
        else -> RuntimeReadiness.READY
    }
}
