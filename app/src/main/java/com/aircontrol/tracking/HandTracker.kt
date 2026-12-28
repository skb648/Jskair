package com.aircontrol.tracking

import android.content.Context
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import com.aircontrol.runtime.StageLog
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.concurrent.Volatile

/** Real-time MediaPipe hand tracking wrapper. */
interface HandTracker {
    val handFrames: SharedFlow<HandFrame>
    fun initialize()

    /** Updates the preferred hand used when selecting among multiple detections. */
    fun setPreferredHand(preference: Handedness)

    /**
     * Submits [mpImage] to the graph, **only if no submission is outstanding**.
     *
     * [onConsumed] is invoked exactly once per call: immediately when the frame is refused or the
     * submission fails, otherwise when MediaPipe delivers the result. That callback is the
     * buffer's lifetime signal — the caller may not redraw or release the pixels behind
     * [mpImage] before it runs, because `LIVE_STREAM` inference reads them on its own thread after
     * this function has already returned.
     *
     * @return true when the graph accepted the frame. A false return is not an error: it means
     * "this channel is saturated, drop this frame", which is what keeps a slow device from
     * accumulating an ever-older queue instead of just running at a lower rate.
     */
    fun processFrame(mpImage: MPImage, timestampMs: Long, onConsumed: (() -> Unit)? = null): Boolean

    fun close()
    fun isInitialized(): Boolean

    /** Enables or disables GPU delegate hardware acceleration (with automatic CPU fallback). */
    fun setGpuAccelerationEnabled(enabled: Boolean) {}

    /** Active MediaPipe delegate name ("GPU" or "CPU"). */
    val activeDelegate: String get() = "CPU"

    /** Backpressure counters for telemetry: outstanding submission, refusals, reclaimed wedges. */
    fun inFlightStats(nowMs: Long): InFlightStats
}

/** What one channel's [InFlightGate] currently looks like. Values, not a live reference. */
data class InFlightStats(
    val busy: Boolean,
    val submitted: Long,
    val refused: Long,
    val expired: Long,
    val stalled: Boolean = false,
)

@Singleton
class HandTrackerImpl @Inject constructor(
    @ApplicationContext private val context: Context,
) : HandTracker {

    private var handLandmarker: HandLandmarker? = null
    @Volatile private var _isInitialized = false
    @Volatile private var isClosing = false

    /** One outstanding submission, and its caller's completion hook (see processFrame). */
    private val inFlight = InFlightGate()
    private val pendingConsumed = InFlightCompletionSlot()

    // Perf audit P7: guards detectAsync submission against close().
    private val closeLock = Any()
    private val sessionGenCounter = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var activeSessionGen = 0L
    @Volatile private var lastSubmittedTimestampMs = Long.MIN_VALUE

    private val multiHandAssociator = MultiHandAssociator()

    private val _handFrames = MutableSharedFlow<HandFrame>(
        extraBufferCapacity = 64,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )
    override val handFrames: SharedFlow<HandFrame> = _handFrames.asSharedFlow()

    @Volatile private var preferredHand: Handedness = Handedness.UNKNOWN
    @Volatile private var gpuEnabled: Boolean = false
    private val gpuCrashGuard by lazy { GpuCrashGuard(context, "hand") }
    @Volatile private var gpuRuntimeFailed: Boolean = false
    @Volatile private var _activeDelegate: String = "UNINITIALIZED"
    override val activeDelegate: String get() = _activeDelegate

    override fun setPreferredHand(preference: Handedness) {
        preferredHand = preference
        multiHandAssociator.onPreferredHandChanged()
    }

    override fun setGpuAccelerationEnabled(enabled: Boolean) {
        synchronized(closeLock) {
            if (gpuEnabled == enabled) return
            gpuEnabled = enabled
            if (enabled) {
                gpuRuntimeFailed = false
                if (gpuCrashGuard.isBlocked) {
                    if (_isInitialized && _activeDelegate == "CPU") {
                        _activeDelegate = "CPU_FALLBACK"
                        com.aircontrol.runtime.PerfTelemetry.recordHandDelegate(_activeDelegate)
                    }
                    return
                }
            }
            if (_isInitialized && !isClosing) {
                close()
                initialize()
            }
        }
    }

    override fun initialize() {
        synchronized(closeLock) {
            if (_isInitialized) {
                Timber.d("HandTracker already initialized — reusing the loaded model")
                return
            }
            if (!validateModelFile()) {
                _activeDelegate = "ERROR"
                com.aircontrol.runtime.PerfTelemetry.recordHandDelegate(_activeDelegate)
                StageLog.failure(StageLog.Stage.HAND_TRACKER_INIT, COMPONENT, "$MODEL_FILE not readable from assets")
                return
            }

            isClosing = false
            val sessionGen = sessionGenCounter.incrementAndGet()
            activeSessionGen = sessionGen

            val isRobolectric = android.os.Build.FINGERPRINT.equals("robolectric", ignoreCase = true)
            val gpuBlocked = gpuCrashGuard.isBlocked
            val canTryGpu = gpuEnabled && !gpuRuntimeFailed && !isRobolectric && !gpuBlocked &&
                gpuCrashGuard.beforeGpuAttempt()
            var resolvedDelegateLabel = "CPU"
            val attemptedDelegateLabel = if (canTryGpu) "GPU+CPU" else "CPU"
            val landmarker = if (canTryGpu) {
                tryInitializeWithDelegate(Delegate.GPU, sessionGen)?.also { resolvedDelegateLabel = "GPU" }
                    ?: tryInitializeWithDelegate(Delegate.CPU, sessionGen)?.also {
                        resolvedDelegateLabel = "CPU_FALLBACK"
                        gpuRuntimeFailed = true
                        gpuCrashGuard.markFailed()
                    }
            } else {
                tryInitializeWithDelegate(Delegate.CPU, sessionGen)?.also {
                    resolvedDelegateLabel = if (gpuEnabled && (gpuRuntimeFailed || gpuBlocked || isRobolectric)) "CPU_FALLBACK" else "CPU"
                }
            }
            if (landmarker == null) {
                _activeDelegate = "ERROR"
                com.aircontrol.runtime.PerfTelemetry.recordHandDelegate(_activeDelegate)
                StageLog.failure(StageLog.Stage.HAND_TRACKER_INIT, COMPONENT, "HandLandmarker.createFromOptions($attemptedDelegateLabel) failed", lastInitError)
                return
            }
            handLandmarker = landmarker
            _activeDelegate = resolvedDelegateLabel
            _isInitialized = true
            multiHandAssociator.reset()
            com.aircontrol.runtime.PerfTelemetry.recordHandDelegate(_activeDelegate)
            StageLog.success(StageLog.Stage.HAND_TRACKER_INIT, COMPONENT, "delegate=${_activeDelegate} model=$MODEL_FILE")
            com.aircontrol.runtime.PerfTelemetry.recordTrackerEvent(
                "hand-initialized(${_activeDelegate})",
                android.os.SystemClock.elapsedRealtime(),
            )
        }
    }

    override fun processFrame(mpImage: MPImage, timestampMs: Long, onConsumed: (() -> Unit)?): Boolean {
        val nowMs = android.os.SystemClock.elapsedRealtime()
        val reservationToken = inFlight.tryReserve(nowMs) ?: run {
            onConsumed?.invoke()
            return false
        }
        if (isClosing || !_isInitialized || isRecycledBitmapImage(mpImage)) {
            if (_isInitialized && !isClosing) {
                Timber.e("Refusing recycled bitmap MPImage in HandTracker to avoid native crash")
            }
            inFlight.release(reservationToken)
            onConsumed?.invoke()
            return false
        }
        var accepted = false
        var displacedCallback: (() -> Unit)? = null
        try {
            synchronized(closeLock) {
                if (!isClosing) {
                    val landmarker = handLandmarker
                    if (landmarker != null) {
                        val mediaPipeTimestampMs = if (timestampMs <= lastSubmittedTimestampMs) {
                            lastSubmittedTimestampMs + 1L
                        } else {
                            timestampMs
                        }
                        lastSubmittedTimestampMs = mediaPipeTimestampMs
                        val widthPx = runCatching { mpImage.width }.getOrDefault(0)
                        val heightPx = runCatching { mpImage.height }.getOrDefault(0)
                        displacedCallback = pendingConsumed.replace(
                            InFlightCompletionSlot.Pending(
                                reservationToken = reservationToken,
                                mediaPipeTimestampMs = mediaPipeTimestampMs,
                                onConsumed = onConsumed,
                                widthPx = widthPx,
                                heightPx = heightPx,
                                sessionGeneration = activeSessionGen,
                            ),
                        )?.onConsumed
                        landmarker.detectAsync(mpImage, mediaPipeTimestampMs)
                        accepted = true
                    }
                }
            }
        } catch (e: Throwable) {
            Timber.e(e, "Error processing hand frame: submission failed")
        }
        displacedCallback?.invoke()
        if (!accepted) {
            inFlight.release(reservationToken)
            (pendingConsumed.cancelForToken(reservationToken)?.onConsumed ?: onConsumed)?.invoke()
        }
        return accepted
    }

    override fun inFlightStats(nowMs: Long): InFlightStats {
        val stats = inFlight.stats()
        return InFlightStats(
            busy = inFlight.isBusy(nowMs),
            submitted = stats.submitted,
            refused = stats.refused,
            expired = stats.expired,
            stalled = inFlight.isStalled(nowMs),
        )
    }

    override fun close() {
        val pendingToRelease: (() -> Unit)?
        val hadLandmarker: Boolean
        synchronized(closeLock) {
            hadLandmarker = _isInitialized || handLandmarker != null
            isClosing = true
            activeSessionGen = sessionGenCounter.incrementAndGet()
            try {
                handLandmarker?.close()
            } catch (e: Throwable) {
                Timber.e(e, "Error closing HandLandmarker")
            }
            if (hadLandmarker) {
                runCatching { gpuCrashGuard.onGracefulClose() }
            }
            handLandmarker = null
            _isInitialized = false
            _activeDelegate = "UNINITIALIZED"
            // Intentionally keep isClosing = true until next initialize() so stale callbacks
            // or queued GPU-fallback threads cannot resurrect a closed tracker.
            multiHandAssociator.reset()
            inFlight.reset()
            pendingToRelease = pendingConsumed.clear()?.onConsumed
        }
        pendingToRelease?.invoke()
        if (!hadLandmarker) return
        com.aircontrol.runtime.PerfTelemetry.recordHandDelegate("UNINITIALIZED")

        Timber.i("HandTracker closed")
        com.aircontrol.runtime.PerfTelemetry.recordTrackerEvent(
            "hand-closed",
            android.os.SystemClock.elapsedRealtime(),
        )
    }

    override fun isInitialized(): Boolean = _isInitialized

    @Suppress("DEPRECATION")
    private fun handleResult(
        result: HandLandmarkerResult,
        resultTimestampMs: Long,
        sessionGen: Long,
    ) {
        if (sessionGen != activeSessionGen) return
        val completion = pendingConsumed.takeForTimestamp(resultTimestampMs) ?: return
        inFlight.release(completion.reservationToken)
        completion.onConsumed?.invoke()
        if (sessionGen != activeSessionGen || isClosing || !_isInitialized) {
            return
        }
        if (_activeDelegate == "GPU") gpuCrashGuard.onGpuResult()
        val nowMs = android.os.SystemClock.elapsedRealtime()
        val latencyMs = nowMs - resultTimestampMs
        if (latencyMs in 0..60_000L) {
            com.aircontrol.runtime.PerfTelemetry.recordHandInference(latencyMs, nowMs)
        }

        val frameAspect = if (completion.heightPx > 0 && completion.widthPx > 0) {
            completion.widthPx.toFloat() / completion.heightPx.toFloat()
        } else {
            1f
        }
        val landmarkLists = result.landmarks()
        val handednessLists = result.handednesses()

        val rawDetections = if (landmarkLists.isEmpty()) {
            emptyList()
        } else {
            landmarkLists.indices.mapNotNull { idx ->
                val lms = landmarkLists[idx]
                if (lms.isEmpty()) {
                    null
                } else {
                    val landmark3DList = lms.map { lm ->
                        Landmark3D(x = lm.x(), y = lm.y(), z = lm.z())
                    }
                    val category = if (handednessLists.size > idx && handednessLists[idx].isNotEmpty()) {
                        mapHandednessCategory(
                            categoryName = handednessLists[idx][0].categoryName(),
                            inputMirrored = GazeCoordinateContract.ANALYSIS_MIRRORED_HORIZONTALLY,
                        )
                    } else {
                        Handedness.UNKNOWN
                    }
                    val score = if (handednessLists.size > idx && handednessLists[idx].isNotEmpty()) {
                        handednessLists[idx][0].score()
                    } else {
                        0f
                    }
                    RawHandDetection(
                        landmarks = landmark3DList,
                        handedness = category,
                        confidence = score,
                    )
                }
            }
        }

        val associatedFrame = multiHandAssociator.associate(
            rawDetections = rawDetections,
            timestampMs = resultTimestampMs,
            frameAspectRatio = frameAspect,
            preferredHand = preferredHand,
        )
        _handFrames.tryEmit(associatedFrame)
    }

    internal fun handleRuntimeDelegateError(
        delegate: Delegate,
        error: Throwable,
        sessionGen: Long = activeSessionGen,
    ) {
        Timber.e(error, "HandLandmarker runtime error (delegate=%s)", delegate)
        val pendingToRelease: (() -> Unit)?
        val shouldFallback: Boolean
        synchronized(closeLock) {
            if (sessionGen != activeSessionGen) return
            inFlight.reset()
            pendingToRelease = pendingConsumed.clear()?.onConsumed
            shouldFallback = delegate == Delegate.GPU && !gpuRuntimeFailed && !isClosing
            if (shouldFallback) {
                gpuRuntimeFailed = true
                _isInitialized = false
            }
        }
        pendingToRelease?.invoke()
        if (shouldFallback) {
            runCatching { gpuCrashGuard.markFailed() }
            com.aircontrol.runtime.PerfTelemetry.recordTrackerEvent(
                "hand-gpu-runtime-fallback",
                android.os.SystemClock.elapsedRealtime(),
            )
            // Never call handLandmarker.close() synchronously inside MediaPipe's
            // ErrorListener callback: closing the native CalculatorGraph from its
            // own callback thread deadlocks or aborts (pthread_join on self).
            Thread({
                runCatching {
                    synchronized(closeLock) {
                        if (!isClosing && sessionGen == activeSessionGen) {
                            close()
                            initialize()
                        }
                    }
                }.onFailure { Timber.e(it, "Async CPU fallback for HandLandmarker failed") }
            }, "hand-gpu-fallback").apply {
                isDaemon = true
            }.start()
        }
    }

    /** Last exception from [tryInitializeWithDelegate], for the stage record. */
    @Volatile internal var lastInitError: Throwable? = null

    private fun validateModelFile(): Boolean {
        return try {
            context.assets.open(MODEL_FILE).close()
            true
        } catch (e: Throwable) {
            lastInitError = e
            Timber.e(e, "Error opening hand model file %s", MODEL_FILE)
            false
        }
    }

    internal fun tryInitializeWithDelegate(
        delegate: Delegate,
        sessionGen: Long = activeSessionGen,
    ): HandLandmarker? {
        return try {
            val baseOptions = BaseOptions.builder()
                .setModelAssetPath(MODEL_FILE)
                .setDelegate(delegate)
                .build()
            val options = HandLandmarker.HandLandmarkerOptions.builder()
                .setBaseOptions(baseOptions)
                .setRunningMode(RunningMode.LIVE_STREAM)
                .setNumHands(NUM_HANDS)
                .setMinHandDetectionConfidence(MIN_DETECTION_CONFIDENCE)
                .setMinTrackingConfidence(MIN_TRACKING_CONFIDENCE)
                .setMinHandPresenceConfidence(MIN_PRESENCE_CONFIDENCE)
                .setResultListener { result, _ ->
                    handleResult(result, result.timestampMs(), sessionGen)
                }
                .setErrorListener { error ->
                    handleRuntimeDelegateError(delegate, error, sessionGen)
                }
                .build()
            HandLandmarker.createFromOptions(context, options).also {
                Timber.i("HandLandmarker initialized with %s delegate", delegate)
            }
        } catch (e: Throwable) {
            lastInitError = e
            Timber.w(e, "Failed to initialize with %s delegate, initialization failed", delegate)
            null
        }
    }

    companion object {
        private const val COMPONENT = "HandTrackerImpl"
        private const val MODEL_FILE = "hand_landmarker.task"
        // One hand: a second detected hand (or a face/background false positive at low
        // confidence) was stealing the primary slot and resetting gestures mid-pinch.
        private const val NUM_HANDS = 1
        // Restored to MediaPipe-recommended thresholds. The lowered values (0.35-0.40) let
        // weak, flickering detections through, which made gestures fire and drop randomly.
        private const val MIN_DETECTION_CONFIDENCE = 0.55f
        private const val MIN_TRACKING_CONFIDENCE = 0.50f
        private const val MIN_PRESENCE_CONFIDENCE = 0.50f
    }
}

/**
 * Maps a raw MediaPipe HandLandmarker handedness category string to [Handedness].
 *
 * Since MediaPipe Tasks v0.10.5 (`ed0c8d8`), HandLandmarker reports the subject's
 * anatomical hand assuming an *unmirrored* image. When front-camera frames are
 * horizontally mirrored before inference ([GazeCoordinateContract.ANALYSIS_MIRRORED_HORIZONTALLY]),
 * MediaPipe's `"Left"` / `"Right"` output is swapped relative to the user's real hand,
 * so we invert it back here.
 */
internal fun mapHandednessCategory(
    categoryName: String,
    inputMirrored: Boolean,
): Handedness = when (categoryName.uppercase(java.util.Locale.ROOT)) {
    "LEFT" -> if (inputMirrored) Handedness.RIGHT else Handedness.LEFT
    "RIGHT" -> if (inputMirrored) Handedness.LEFT else Handedness.RIGHT
    else -> Handedness.UNKNOWN
}
