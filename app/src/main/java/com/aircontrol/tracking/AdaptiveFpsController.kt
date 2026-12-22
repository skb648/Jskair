package com.aircontrol.tracking

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.Volatile
import kotlin.math.ceil

/** Controls adaptive analysis FPS without ever rounding a caller's cap upward. */
class AdaptiveFpsController(
    private val scope: CoroutineScope,
    configuredFps: Int = DEFAULT_FPS,
    private val scanFps: Int = SCAN_FPS,
    private val noHandTimeoutMs: Long = 5000L,
) {
    private val stateLock = Any()

    @Volatile
    private var configuredFps: Int = coerceToSupportedFps(configuredFps)

    private val _currentFps = MutableStateFlow(this.configuredFps)
    val currentFps: StateFlow<Int> = _currentFps

    private val _isHandDetected = MutableStateFlow(false)
    val isHandDetected: StateFlow<Boolean> = _isHandDetected

    @Volatile private var isHandPresent = false
    @Volatile private var isFacePresent = false
    private val isUserPresent: Boolean get() = isHandPresent || isFacePresent
    private val downgradeJob = AtomicReference<Job?>(null)

    /**
     * Integer frame interval whose reciprocal cannot exceed the selected FPS.
     * Ceiling is intentional: floor(1000 / 30) = 33ms permits more than 30fps.
     */
    val analysisIntervalMs: Long
        get() = ceil(1000.0 / _currentFps.value.coerceAtLeast(1)).toLong().coerceAtLeast(1L)

    fun onHandDetected(timestampMs: Long) {
        val restoredFps: Int?
        synchronized(stateLock) {
            val wasInScanMode = _currentFps.value != configuredFps
            isHandPresent = true
            _isHandDetected.value = true
            downgradeJob.getAndSet(null)?.cancel()
            restoredFps = if (wasInScanMode) {
                _currentFps.value = configuredFps
                configuredFps
            } else null
        }
        if (restoredFps != null) {
            Timber.d("Hand detected at %d - restoring full FPS: %d", timestampMs, restoredFps)
        }
    }

    fun onFaceDetected(timestampMs: Long) {
        val restoredFps: Int?
        synchronized(stateLock) {
            val wasInScanMode = _currentFps.value != configuredFps
            isFacePresent = true
            downgradeJob.getAndSet(null)?.cancel()
            restoredFps = if (wasInScanMode) {
                _currentFps.value = configuredFps
                configuredFps
            } else null
        }
        if (restoredFps != null) {
            Timber.d("Face detected at %d - restoring full FPS: %d", timestampMs, restoredFps)
        }
    }

    fun onHandLost(timestampMs: Long) {
        synchronized(stateLock) {
            isHandPresent = false
            _isHandDetected.value = false
            scheduleDowngradeLocked(timestampMs)
        }
    }

    fun onFaceLost(timestampMs: Long) {
        synchronized(stateLock) {
            isFacePresent = false
            scheduleDowngradeLocked(timestampMs)
        }
    }

    private fun scheduleDowngradeLocked(timestampMs: Long) {
        if (isUserPresent || downgradeJob.get() != null) return
        val holder = AtomicReference<Job?>(null)
        val launched = scope.launch {
            delay(noHandTimeoutMs)
            val self = holder.get()
            val idleFps: Int? = synchronized(stateLock) {
                if (self != null) downgradeJob.compareAndSet(self, null)
                if (isUserPresent) return@synchronized null
                val target = minOf(coerceToSupportedFps(scanFps), configuredFps)
                _currentFps.value = target
                target
            }
            if (idleFps != null) {
                Timber.d(
                    "No user interaction since %d for %d ms - dropping to scan FPS: %d",
                    timestampMs,
                    noHandTimeoutMs,
                    idleFps,
                )
            }
        }
        holder.set(launched)
        if (!downgradeJob.compareAndSet(null, launched)) {
            launched.cancel()
        }
    }

    fun reset() {
        synchronized(stateLock) {
            downgradeJob.getAndSet(null)?.cancel()
            _currentFps.value = configuredFps
            isHandPresent = false
            isFacePresent = false
            _isHandDetected.value = false
        }
    }

    fun updateConfiguredFps(fps: Int) {
        val validFps = synchronized(stateLock) {
            val oldConfiguredFps = configuredFps
            val coerced = coerceToSupportedFps(fps)
            configuredFps = coerced
            if (_currentFps.value == oldConfiguredFps || _currentFps.value > coerced) {
                _currentFps.value = coerced
            }
            coerced
        }
        Timber.d("Configured FPS updated to: %d (requested=%d)", validFps, fps)
        com.aircontrol.runtime.PerfTelemetry.recordConfiguredFps(validFps)
    }

    companion object {
        private const val DEFAULT_FPS = 24
        private const val SCAN_FPS = 10
        private val SUPPORTED_FPS = intArrayOf(5, 10, 15, 24, 30, 60)

        /** Highest supported operating point that does not exceed [requested]. */
        internal fun coerceToSupportedFps(requested: Int): Int {
            if (requested <= SUPPORTED_FPS.first()) return SUPPORTED_FPS.first()
            return SUPPORTED_FPS.lastOrNull { it <= requested } ?: SUPPORTED_FPS.first()
        }
    }
}
