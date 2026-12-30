package com.aircontrol.ui.debug

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.SystemClock
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aircontrol.camera.CameraService
import com.aircontrol.di.ApplicationScope
import com.aircontrol.gesture.model.GestureEngineState
import com.aircontrol.gesture.model.GestureEvent
import com.aircontrol.gesture.model.Pose
import com.aircontrol.gesture.detection.DynamicGestureDetector
import com.aircontrol.gestures.GestureDetector
import com.aircontrol.tracking.HandFrame
import com.aircontrol.tracking.HandTracker
import com.aircontrol.ui.Suppression
import com.aircontrol.util.CrashGuard
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.MPImage
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject

/**
 * ViewModel for the Debug screen.
 *
 * For the debug screen, we manage the camera directly (Preview + ImageAnalysis)
 * bound to the Activity lifecycle, rather than using the CameraService.
 * This gives us full control over the preview surface and avoids conflicts
 * between the service's lifecycle and the UI lifecycle.
 *
 * When the debug screen is active, the CameraService is stopped if running,
 * and restarted when the debug screen is disposed.
 */
@HiltViewModel
class DebugViewModel @Inject constructor(
    private val handTracker: HandTracker,
    private val gestureDetector: GestureDetector,
    private val cameraServiceManager: com.aircontrol.service.CameraServiceManager,
    private val settingsRepository: com.aircontrol.data.repository.SettingsRepository,
    @ApplicationScope private val applicationScope: CoroutineScope,
) : ViewModel() {

    private val _handFrame = MutableStateFlow(HandFrame.EMPTY)
    val handFrame: StateFlow<HandFrame> = _handFrame

    private val _isServiceRunning = MutableStateFlow(false)
    val isServiceRunning: StateFlow<Boolean> = _isServiceRunning

    private val _currentFps = MutableStateFlow(24)
    val currentFps: StateFlow<Int> = _currentFps

    init {
        viewModelScope.launch {
            settingsRepository.userPreferences.collect { prefs ->
                _currentFps.value = prefs.analysisFps
            }
        }
    }

    private val _isHandDetected = MutableStateFlow(false)
    val isHandDetected: StateFlow<Boolean> = _isHandDetected

    private val _measuredFps = MutableStateFlow(0)
    val measuredFps: StateFlow<Int> = _measuredFps

    // Gesture recognition state for debug overlay
    private val _gestureLabel = MutableStateFlow("")
    val gestureLabel: StateFlow<String> = _gestureLabel

    private val _engineState = MutableStateFlow(GestureEngineState.DISARMED)
    val engineState: StateFlow<GestureEngineState> = _engineState

    private val _currentPose = MutableStateFlow(Pose.NONE)
    val currentPose: StateFlow<Pose> = _currentPose

    private val _armingProgress = MutableStateFlow(0f)
    val armingProgress: StateFlow<Float> = _armingProgress

    // Crash-guard accounting: how often a collector died and was restarted, and what it was
    /**
     * Swipe state machine, verbatim from the detector (debug builds only). Surfaced as
     * three plain flows in the same style as the guard counters above, because the
     * point of this screen is to read what the machine saw without a debugger
     * attached: phase, score against both thresholds, hold reason, and the onset
     * counters that say whether the last minute of trying was "too strict" or
     * "nothing was moving".
     */
    private val _swipeDebug = MutableStateFlow<DynamicGestureDetector.SwipeDebugInfo?>(null)
    val swipeDebug: StateFlow<DynamicGestureDetector.SwipeDebugInfo?> = _swipeDebug

    private val _swipeRejections = MutableStateFlow<Map<String, Int>>(emptyMap())
    val swipeRejections: StateFlow<Map<String, Int>> = _swipeRejections

    private val _swipeLog = MutableStateFlow<List<String>>(emptyList())
    val swipeLog: StateFlow<List<String>> = _swipeLog

    private val _guardFailures = MutableStateFlow(0)
    val guardFailures: StateFlow<Int> = _guardFailures

    private val _guardLog = MutableStateFlow<List<String>>(emptyList())
    val guardLog: StateFlow<List<String>> = _guardLog

    // FPS measurement
    private var frameCount = 0
    private var lastFpsMeasureTimeMs = 0L

    // A debug bitmap is owned by MediaPipe until its completion callback. It is
    // never recycled or overwritten while that callback is outstanding.
    @Volatile private var reusableDebugBitmap: Bitmap? = null
    private var debugBitmapWidth: Int = 0
    private var debugBitmapHeight: Int = 0
    private val debugFrameInFlight = AtomicBoolean(false)
    @Volatile private var debugFrameIdle: CompletableDeferred<Unit> = CompletableDeferred(Unit)
    private val suppressionHeld = AtomicBoolean(false)
    private val handoffLaunched = AtomicBoolean(false)

    // Camera management
    private val analysisExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "debug-analysis").apply { isDaemon = true }
    }
    private var cameraProvider: ProcessCameraProvider? = null
    private var wasServiceRunning = false
    private val trackingJobs: MutableList<Job> = mutableListOf()
    private val isPreviewBound = AtomicBoolean(false)

    // Perf audit P4: the bind coroutine, cancellable from stopTracking.
    private var bindJob: Job? = null
    private var initTrackerJob: Job? = null

    /**
     * Starts tracking: stops CameraService if running, then initializes HandTracker
     * and prepares for camera binding via [bindPreview].
     */
    fun startTracking(context: Context) {
        if (_isServiceRunning.value) return

        handoffLaunched.set(false)
        // Declare exclusive ownership before requesting the handoff. The
        // accessibility watchdog must not race this stop with a revive.
        if (suppressionHeld.compareAndSet(false, true)) {
            Suppression.acquire()
        }
        cameraServiceManager.autoReviveEnabled = false
        wasServiceRunning = CameraService.serviceState.value.actualState != com.aircontrol.camera.TrackingState.STOPPED
        if (wasServiceRunning) {
            cameraServiceManager.stopTracking()
            Timber.d("Debug screen requested the CameraService handoff")
        }

        // Perf audit P3: tracker init runs off the main thread and is tracked so failures are logged.
        initTrackerJob?.cancel()
        initTrackerJob = viewModelScope.launch(Dispatchers.Default) {
            try {
                handTracker.initialize()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Failed to initialize HandTracker for debug screen")
            }
        }
        _isServiceRunning.value = true

        // Guard counters on their own ticker: a pipeline that stopped producing frames is
        // exactly the case where "how many collectors died?" matters, so this cannot hang off
        // the frame window below.
        trackingJobs.add(viewModelScope.launch {
            while (isActive) {
                _guardFailures.value = CrashGuard.failures
                _guardLog.value = CrashGuard.recentFailures
                delay(1000L)
            }
        })

        // Collect hand frames for skeleton overlay and FPS measurement
        trackingJobs.add(viewModelScope.launch {
            handTracker.handFrames.collect { frame ->
                _handFrame.value = frame
                _isHandDetected.value = frame.isDetected

                // Only feed the singleton detector when AccessibilityService is suppressed or disconnected
                // (prevents double-feeding duplicate timestampMs that wipes SwipeIntentArbiter windows).
                if (Suppression.isSuppressed() || !com.aircontrol.accessibility.GestureControlAccessibilityService.isConnected.value) {
                    gestureDetector.processHandFrameSuspending(frame)
                }

                // Measure FPS using 1-second windows
                frameCount++
                val now = SystemClock.elapsedRealtime()
                if (lastFpsMeasureTimeMs == 0L) {
                    lastFpsMeasureTimeMs = now
                } else if (now - lastFpsMeasureTimeMs >= 1000L) {
                    val elapsed = now - lastFpsMeasureTimeMs
                    val fps = ((frameCount * 1000L) / elapsed).toInt()
                    _measuredFps.value = fps
                    frameCount = 0
                    lastFpsMeasureTimeMs = now
                }
            }
        })

        // Collect gesture events for debug label
        trackingJobs.add(viewModelScope.launch {
            gestureDetector.gestureEvents.collect { event ->
                val label = when (event) {
                    is GestureEvent.Swipe -> "Swipe ${event.direction}"
                    is GestureEvent.Pinch -> "Pinch ${event.phase}"
                    is GestureEvent.PoseTriggered -> event.pose.name
                    is GestureEvent.CustomGestureTriggered -> "Custom: ${event.gestureName}"
                    is GestureEvent.Armed -> "ARMED"
                    is GestureEvent.Disarmed -> "DISARMED"
                    is GestureEvent.CursorMoved -> "" // Don't update label
                    is GestureEvent.PalmHome -> "Palm Home"
                }
                if (label.isNotEmpty()) {
                    _gestureLabel.value = label
                }
            }
        })

        // Collect engine state
        trackingJobs.add(viewModelScope.launch {
            gestureDetector.engineState.collect { state ->
                _engineState.value = state
            }
        })

        // Collect current pose and arming progress
        trackingJobs.add(viewModelScope.launch {
            gestureDetector.currentPose.collect { pose ->
                _currentPose.value = pose
            }
        })

        trackingJobs.add(viewModelScope.launch {
            gestureDetector.armingProgress.collect { progress ->
                _armingProgress.value = progress
            }
        })

        trackingJobs.add(viewModelScope.launch {
            gestureDetector.swipeDebug.collect { info -> _swipeDebug.value = info }
        })

        trackingJobs.add(viewModelScope.launch {
            gestureDetector.swipeRejectionCounts.collect { counts -> _swipeRejections.value = counts }
        })

        trackingJobs.add(viewModelScope.launch {
            gestureDetector.swipeDebugLog.collect { lines -> _swipeLog.value = lines }
        })
    }

    /**
     * Binds the camera (Preview + ImageAnalysis) to the given PreviewView
     * using the provided LifecycleOwner (the Activity).
     */
    fun bindPreview(previewView: PreviewView, lifecycleOwner: LifecycleOwner) {
        if (!isPreviewBound.compareAndSet(false, true)) return

        // Perf audit P4: wait for CameraService to finish stopping BEFORE
        // binding. Both share the process-wide ProcessCameraProvider; the
        // service's async ACTION_STOP teardown runs unbindAll() on the main
        // thread, which used to land *after* this screen had bound — killing
        // the debug camera and leaving the screen blind (logcat 15:10:09).
        bindJob?.cancel()
        bindJob = viewModelScope.launch {
            if (!awaitCameraServiceStopped(SERVICE_STOP_WAIT_TIMEOUT_MS)) {
                isPreviewBound.set(false)
                return@launch
            }
            if (!isPreviewBound.get() || !_isServiceRunning.value) {
                isPreviewBound.set(false)
                return@launch
            }

            val context = previewView.context.applicationContext
            val provider = withContext(Dispatchers.Default) {
                runCatching { ProcessCameraProvider.getInstance(context).get() }.getOrNull()
            }
            if (provider == null) {
                isPreviewBound.set(false)
                Timber.e("Could not obtain the camera provider for the debug screen")
                return@launch
            }
            if (!isPreviewBound.get() || !_isServiceRunning.value) {
                isPreviewBound.set(false)
                return@launch
            }
            cameraProvider = provider

            withContext(Dispatchers.Main.immediate) {
                try {
                    val cameraSelector = CameraSelector.Builder()
                        .requireLensFacing(CameraSelector.LENS_FACING_FRONT)
                        .build()

                    // Identical 4:3 resolution selector for Preview and ImageAnalysis keeps FOV
                    // and aspect ratio locked so the skeleton matches the real hand precisely.
                    val sharedResolutionSelector = ResolutionSelector.Builder()
                        .setAspectRatioStrategy(androidx.camera.core.resolutionselector.AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                        .setResolutionStrategy(
                            ResolutionStrategy(
                                android.util.Size(640, 480),
                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                            ),
                        )
                        .build()

                    val preview = Preview.Builder()
                        .setResolutionSelector(sharedResolutionSelector)
                        .build()
                    preview.surfaceProvider = previewView.surfaceProvider

                    val rgbaAnalysis = ImageAnalysis.Builder()
                        .setResolutionSelector(sharedResolutionSelector)
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                        .build()
                    rgbaAnalysis.setAnalyzer(analysisExecutor) { imageProxy ->
                        processDebugFrame(imageProxy)
                    }

                    try {
                        provider.unbindAll()
                        provider.bindToLifecycle(
                            lifecycleOwner,
                            cameraSelector,
                            preview,
                            rgbaAnalysis,
                        )
                    } catch (rgbaErr: Exception) {
                        Timber.w(rgbaErr, "Debug RGBA analysis failed; falling back to YUV")
                        val yuvAnalysis = ImageAnalysis.Builder()
                            .setResolutionSelector(sharedResolutionSelector)
                            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                            .build()
                        yuvAnalysis.setAnalyzer(analysisExecutor) { imageProxy ->
                            processDebugFrame(imageProxy)
                        }
                        provider.unbindAll()
                        provider.bindToLifecycle(
                            lifecycleOwner,
                            cameraSelector,
                            preview,
                            yuvAnalysis,
                        )
                    }

                    Timber.i("Debug camera bound successfully")
                } catch (e: CancellationException) {
                    isPreviewBound.set(false)
                    throw e
                } catch (e: Exception) {
                    isPreviewBound.set(false)
                    Timber.e(e, "Failed to bind debug camera")
                }
            }
        }
    }

    /**
     * Suspends until [CameraService] reports itself stopped (or the timeout
     * expires). Polls cheap companion state — no binder calls.
     */
    private suspend fun awaitCameraServiceStopped(timeoutMs: Long): Boolean {
        if (CameraService.serviceState.value.actualState == com.aircontrol.camera.TrackingState.STOPPED) return true
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (CameraService.serviceState.value.actualState == com.aircontrol.camera.TrackingState.STOPPED) return true
            delay(25L)
        }
        Timber.e("CameraService did not reach STOPPED before debug handoff timeout; refusing camera overlap")
        return false
    }

    private fun processDebugFrame(imageProxy: ImageProxy) {
        // Debug and accessibility use the same singleton HandTracker. A debug
        // frame is therefore a real asynchronous lease, not a temporary MPImage.
        if (!debugFrameInFlight.compareAndSet(false, true)) {
            imageProxy.close()
            return
        }
        val idle = CompletableDeferred<Unit>()
        debugFrameIdle = idle
        var ownedBitmap: Bitmap? = null
        var completed = false
        fun complete() {
            if (completed) return
            completed = true
            // Do NOT call mpImage.close(): MediaPipe's BitmapImageContainer.close()
            // calls bitmap.recycle(), which would defeat reuse (and risk native SIGSEGV
            // if reused). reusableDebugBitmap owns the bitmap lifecycle instead.
            ownedBitmap?.let { bitmap ->
                synchronized(this) {
                    if (reusableDebugBitmap == null && !bitmap.isRecycled) {
                        reusableDebugBitmap = bitmap
                    }
                }
            }
            debugFrameInFlight.set(false)
            idle.complete(Unit)
        }
        try {
            val converted = imageProxyToMPImage(imageProxy)
            if (converted == null) {
                complete()
                return
            }
            val (mpImage, bitmap) = converted
            ownedBitmap = bitmap
            val accepted = handTracker.processFrame(mpImage, SystemClock.elapsedRealtime()) {
                // MediaPipe has finished reading the pixels. Return the live
                // bitmap to the idle pool without calling MPImage.close().
                complete()
            }
            if (!accepted) {
                complete()
            }
        } catch (e: Throwable) {
            Timber.e(e, "Error processing debug frame")
            runCatching { complete() }
        } finally {
            imageProxy.close()
        }
    }

    private fun imageProxyToMPImage(imageProxy: ImageProxy): Pair<MPImage, Bitmap>? {
        return try {
            val raw = imageProxy.toBitmap()
            val rotationDegrees = imageProxy.imageInfo.rotationDegrees
            val targetWidth = if (rotationDegrees == 90 || rotationDegrees == 270) raw.height else raw.width
            val targetHeight = if (rotationDegrees == 90 || rotationDegrees == 270) raw.width else raw.height

            val target = synchronized(this) {
                val cached = reusableDebugBitmap
                if (cached != null && !cached.isRecycled &&
                    debugBitmapWidth == targetWidth && debugBitmapHeight == targetHeight
                ) {
                    reusableDebugBitmap = null
                    cached
                } else {
                    // Do not recycle a size-mismatched bitmap: it may still be
                    // held by a late consumer from the previous frame.
                    reusableDebugBitmap = null
                    Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
                }.also {
                    debugBitmapWidth = targetWidth
                    debugBitmapHeight = targetHeight
                }
            }

            val matrix = Matrix()
            when (rotationDegrees) {
                90 -> { matrix.postRotate(90f); matrix.postTranslate(raw.height.toFloat(), 0f) }
                180 -> { matrix.postRotate(180f); matrix.postTranslate(raw.width.toFloat(), raw.height.toFloat()) }
                270 -> { matrix.postRotate(270f); matrix.postTranslate(0f, raw.width.toFloat()) }
            }
            if (com.aircontrol.tracking.GazeCoordinateContract.ANALYSIS_MIRRORED_HORIZONTALLY) {
                matrix.postScale(-1f, 1f, targetWidth / 2f, targetHeight / 2f)
            }
            val canvas = android.graphics.Canvas(target)
            canvas.drawColor(android.graphics.Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR)
            canvas.drawBitmap(raw, matrix, null)
            if (target.isRecycled) return null
            BitmapImageBuilder(target).build() to target
        } catch (e: Throwable) {
            Timber.e(e, "Error converting debug ImageProxy to MPImage")
            null
        }
        // Do not recycle rawBitmap: with OUTPUT_IMAGE_FORMAT_RGBA_8888, ImageProxy.toBitmap()
        // may wrap storage owned by CameraX (matches CameraService.convertIntoLeasedBitmap).
    }

    fun stopTracking(context: Context) {
        // Perf audit P4: cancel a pending bind so it cannot land after dispose.
        bindJob?.cancel()
        bindJob = null
        initTrackerJob?.cancel()
        initTrackerJob = null
        try {
            cameraProvider?.unbindAll()
        } catch (e: Exception) {
            Timber.e(e, "Error unbinding debug camera")
        }
        cameraProvider = null
        isPreviewBound.set(false)

        trackingJobs.forEach { it.cancel() }
        trackingJobs.clear()
        // Perf audit P2: the HandTracker is a process-wide @Singleton and no
        // longer dies with this screen. Leaving it initialized means the
        // CameraService restarted below (or later, by the watchdog) reuses the
        // loaded model instead of re-reading it from assets — the churn the
        // 2026-09-07 logcat showed on every debug-screen round trip. An idle
        // tracker is released under memory pressure (AirControlApp.onTrimMemory)
        // or on an explicit gesture disable.
        _isServiceRunning.value = false

        // Complete the exclusive handoff only after the last asynchronous
        // MediaPipe submission has released its MPImage/bitmap. Run on
        // applicationScope because viewModelScope is cancelled as soon as this
        // screen finishes popping.
        val idleAtStop = debugFrameIdle
        val shouldRestart = wasServiceRunning
        wasServiceRunning = false
        if (handoffLaunched.compareAndSet(false, true)) {
            applicationScope.launch {
                try {
                    withTimeoutOrNull(3_000L) { idleAtStop.await() }
                    runCatching { gestureDetector.resetSuspending() }
                    if (shouldRestart) {
                        cameraServiceManager.startTracking()
                        Timber.d("Debug camera closed; requested CameraService handoff back")
                    }
                } finally {
                    cameraServiceManager.autoReviveEnabled = true
                    if (suppressionHeld.compareAndSet(true, false)) {
                        Suppression.release()
                    }
                }
            }
        }
    }

    override fun onCleared() {
        bindJob?.cancel()
        bindJob = null
        initTrackerJob?.cancel()
        initTrackerJob = null
        trackingJobs.forEach { it.cancel() }
        trackingJobs.clear()
        try {
            cameraProvider?.unbindAll()
        } catch (e: Exception) {
            Timber.e(e, "Error unbinding debug camera in onCleared")
        }
        cameraProvider = null
        isPreviewBound.set(false)
        if (handoffLaunched.compareAndSet(false, true)) {
            cameraServiceManager.autoReviveEnabled = true
            if (suppressionHeld.compareAndSet(true, false)) {
                Suppression.release()
            }
        }
        super.onCleared()
        // Do not recycle a bitmap here. A late MediaPipe callback may still be
        // holding the last debug lease; letting it become GC-managed is safer
        // than turning a lifecycle transition into a use-after-recycle crash.
        synchronized(this) { reusableDebugBitmap = null }
        // Perf audit P3: the old code blocked the MAIN thread here for up to
        // 2 s in awaitTermination while navigating away from the screen.
        // shutdown() is non-blocking; the bounded wait + shutdownNow run on a
        // short-lived cleanup thread instead.
        val executor = analysisExecutor
        executor.shutdown()
        Thread {
            try {
                if (!executor.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS)) {
                    executor.shutdownNow()
                }
            } catch (e: InterruptedException) {
                executor.shutdownNow()
            }
        }.apply {
            name = "debug-executor-cleanup"
            isDaemon = true
        }.start()
    }

    private companion object {
        /** Perf audit P4: how long to wait for CameraService to report stopped. */
        const val SERVICE_STOP_WAIT_TIMEOUT_MS = 2_500L
    }
}
