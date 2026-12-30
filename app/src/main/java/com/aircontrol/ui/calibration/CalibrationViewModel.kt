package com.aircontrol.ui.calibration

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aircontrol.ui.Suppression
import com.aircontrol.data.model.UserPreferences
import com.aircontrol.data.repository.SettingsRepository
import com.aircontrol.tracking.HandFrame
import com.aircontrol.tracking.HandTracker
import com.aircontrol.gestures.GestureDetector
import com.aircontrol.gesture.model.Pose
import com.aircontrol.service.CameraServiceManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.Collections
import javax.inject.Inject

/** Steps in the calibration flow. */
enum class CalibrationStep {
    INTRO,
    PALM_DETECT,
    MEASURING,
    TEST_GESTURES,
    COMPLETE,
}

/** State for the calibration flow. */
data class CalibrationUiState(
    val step: CalibrationStep = CalibrationStep.INTRO,
    val handDetected: Boolean = false,
    val liveLandmarks: List<Pair<Float, Float>> = emptyList(),
    val frameAspectRatio: Float = 1f,
    val measuringProgress: Float = 0f,
    val handSizeMm: Float = 0f,
    val pinchDistanceMm: Float = 0f,
    val testGesturesCompleted: Int = 0,
    val testGesturesTotal: Int = 3,
    val lastTestGestureName: String = "",
    val canProceed: Boolean = false,
)

@HiltViewModel
class CalibrationViewModel @Inject constructor(
    private val settingsRepository: SettingsRepository,
    private val handTracker: HandTracker,
    private val gestureDetector: GestureDetector,
    private val cameraServiceManager: CameraServiceManager,
) : ViewModel() {

    val userPreferences: StateFlow<UserPreferences> = settingsRepository.userPreferences
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = UserPreferences(),
        )

    private val _uiState = MutableStateFlow(CalibrationUiState())
    val uiState: StateFlow<CalibrationUiState> = _uiState.asStateFlow()

    val engineState = gestureDetector.engineState
    val currentPose = gestureDetector.currentPose
    val pinchProximity = gestureDetector.pinchProximity

    // Collected hand size samples for averaging
    private val handSizeSamples = Collections.synchronizedList(mutableListOf<Float>())
    private var measurementCount = 0
    /** Plausible wrist-to-middle-MCP length, in millimetres (see the clamp). */
    private val MIN_PLAUSIBLE_HAND_MM = 90f
    private val MAX_PLAUSIBLE_HAND_MM = 230f
    private val REQUIRED_MEASUREMENTS = 20

    // Tracking job for hand frames
    private var handFrameJob: kotlinx.coroutines.Job? = null
    private var measuringJob: kotlinx.coroutines.Job? = null
    private var gestureTestJob: kotlinx.coroutines.Job? = null
    @Volatile private var latestFrame: HandFrame = HandFrame.EMPTY
    private var startedCameraForCalibration = false
    @Volatile private var initialGesturesEnabled = false

    fun startCalibration() {
        viewModelScope.launch {
            initialGesturesEnabled = runCatching {
                settingsRepository.userPreferences.first().gesturesEnabled
            }.getOrDefault(false)
            if (!cameraServiceManager.isTracking()) {
                cameraServiceManager.startTracking()
                startedCameraForCalibration = true
            }
            _uiState.value = CalibrationUiState(step = CalibrationStep.PALM_DETECT)
            startMonitoringHandFrames()
        }
    }

    fun onHandDetected(detected: Boolean) {
        _uiState.value = _uiState.value.copy(
            handDetected = detected,
            canProceed = detected,
        )
    }

    fun proceedFromPalmDetect() {
        _uiState.value = _uiState.value.copy(step = CalibrationStep.MEASURING, measuringProgress = 0f)
        startMeasuring()
    }

    private fun startMonitoringHandFrames() {
        handFrameJob?.cancel()
        handFrameJob = viewModelScope.launch {
            handTracker.handFrames.collect { frame ->
                latestFrame = frame
                if (Suppression.isSuppressed() || !com.aircontrol.accessibility.GestureControlAccessibilityService.isConnected.value) {
                    runCatching { gestureDetector.processHandFrameSuspending(frame) }
                }
                val pts = if (frame.isDetected && frame.landmarks.size >= 21) {
                    // Frames are already mirrored once before MediaPipe inference.
                    frame.landmarks.map { it.x.coerceIn(0f, 1f) to it.y.coerceIn(0f, 1f) }
                } else {
                    emptyList()
                }
                _uiState.value = _uiState.value.copy(
                    handDetected = frame.isDetected,
                    liveLandmarks = pts,
                    frameAspectRatio = frame.frameAspectRatio,
                    canProceed = frame.isDetected && _uiState.value.step == CalibrationStep.PALM_DETECT,
                )
            }
        }
    }

    private fun startMeasuring() {
        // Real measurement from HandTracker — collect hand frame samples
        // and compute hand size (wrist to middle MCP) and pinch distance (thumb tip to index tip)
        handSizeSamples.clear()
        measurementCount = 0

        measuringJob?.cancel()
        measuringJob = viewModelScope.launch {
            handTracker.handFrames.collect { frame ->
                if (!frame.isDetected || frame.landmarks.size < 21) return@collect
                if (_uiState.value.step != CalibrationStep.MEASURING) return@collect

                // Calculate aspect-corrected hand size: wrist (0) to middle MCP (9) in normalized units
                val aspect = frame.frameAspectRatio.takeIf { it.isFinite() && it in 0.4f..2.5f } ?: 1f
                val wrist = frame.landmarks[0]
                val middleMcp = frame.landmarks[9]
                val dx = (middleMcp.x - wrist.x) * aspect
                val dy = middleMcp.y - wrist.y
                val dz = (middleMcp.z - wrist.z) * aspect
                val handSizeNorm = kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)

                // This phase measures only hand scale while the palm is open. Pinch
                // distance is captured later, while the user performs a real pinch.
                if (handSizeNorm.isFinite() && handSizeNorm > 0.05f && handSizeNorm < 0.8f && frame.confidence >= 0.5f) {
                    handSizeSamples.add(handSizeNorm)
                    measurementCount++

                    val progress = (measurementCount.toFloat() / REQUIRED_MEASUREMENTS).coerceAtMost(1f)
                    _uiState.value = _uiState.value.copy(measuringProgress = progress)

                    if (measurementCount >= REQUIRED_MEASUREMENTS) {
                        val sorted = synchronized(handSizeSamples) { handSizeSamples.sorted() }
                        val trim = (sorted.size * 0.2).toInt().coerceAtLeast(0)
                        val trimmed = if (sorted.size > trim * 2) sorted.drop(trim).dropLast(trim) else sorted
                        val avgHandSizeNorm = trimmed.takeIf { it.isNotEmpty() }?.average()?.toFloat() ?: return@collect
                        if (!avgHandSizeNorm.isFinite()) return@collect
                        // Clamp estimated wrist-to-MCP length to plausible human range (90..230 mm).
                        val handSizeMm = ((avgHandSizeNorm / 0.20f) * 95f)
                            .coerceIn(MIN_PLAUSIBLE_HAND_MM, MAX_PLAUSIBLE_HAND_MM)

                        _uiState.value = _uiState.value.copy(
                            handSizeMm = handSizeMm,
                            pinchDistanceMm = 0f,
                            canProceed = false,
                            step = CalibrationStep.TEST_GESTURES,
                        )
                        startGestureVerification()
                        Timber.i("Hand scale measured: estimatedHandSize=%.1fmm", handSizeMm)
                        measuringJob?.cancel() // Cancel self when done
                        return@collect // Done measuring
                    }
                }
            }
        }
    }

    private fun startGestureVerification() {
        gestureTestJob?.cancel()
        gestureTestJob = viewModelScope.launch {
            // Monitor both static poses and live pinch proximity so a natural
            // bent-index pinch is recognized immediately during step 2.
            var openPalmFrames = 0
            handTracker.handFrames.collect { frame ->
                if (!frame.isDetected || _uiState.value.step != CalibrationStep.TEST_GESTURES) {
                    openPalmFrames = 0
                    return@collect
                }
                val expectedIndex = _uiState.value.testGesturesCompleted
                val pose = gestureDetector.currentPose.value
                val proximity = gestureDetector.pinchProximity.value
                when (expectedIndex) {
                    0 -> {
                        if (pose == Pose.OPEN_PALM || pose == Pose.FOUR_FINGERS) {
                            openPalmFrames++
                            if (openPalmFrames >= 6) {
                                openPalmFrames = 0
                                onTestGestureRecognized(Pose.OPEN_PALM.name)
                            }
                        } else {
                            openPalmFrames = 0
                        }
                    }
                    1 -> {
                        if (pose == Pose.FIST) {
                            onTestGestureRecognized(Pose.FIST.name)
                        }
                    }
                    2 -> {
                        if (pose == Pose.PINCH || proximity >= 0.80f) {
                            captureRealPinchDistance()
                            if (_uiState.value.pinchDistanceMm > 0f) {
                                onTestGestureRecognized(Pose.PINCH.name)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun captureRealPinchDistance() {
        val frame = latestFrame
        if (frame.landmarks.size < 21 || _uiState.value.handSizeMm <= 0f) return
        val aspect = frame.frameAspectRatio.takeIf { it.isFinite() && it in 0.4f..2.5f } ?: 1f
        val wrist = frame.landmarks[0]
        val middleMcp = frame.landmarks[9]
        val thumbTip = frame.landmarks[4]
        val indexTip = frame.landmarks[8]
        val handDx = (middleMcp.x - wrist.x) * aspect
        val handDy = middleMcp.y - wrist.y
        val handNorm = kotlin.math.sqrt(handDx * handDx + handDy * handDy)
        val pinchDx = (thumbTip.x - indexTip.x) * aspect
        val pinchDy = thumbTip.y - indexTip.y
        val pinchNorm = kotlin.math.sqrt(pinchDx * pinchDx + pinchDy * pinchDy)
        if (handNorm.isFinite() && pinchNorm.isFinite() && handNorm > 0.05f && pinchNorm > 0f) {
            val safeRatio = (pinchNorm / handNorm).coerceIn(0.12f, 0.45f)
            _uiState.value = _uiState.value.copy(
                pinchDistanceMm = safeRatio * _uiState.value.handSizeMm,
            )
        }
    }

    fun onTestGestureRecognized(gestureName: String) {
        if (_uiState.value.testGesturesCompleted == 2 && _uiState.value.pinchDistanceMm <= 0f) {
            captureRealPinchDistance()
            if (_uiState.value.pinchDistanceMm <= 0f) return
        }
        val current = _uiState.value
        if (current.testGesturesCompleted < current.testGesturesTotal) {
            val newCount = current.testGesturesCompleted + 1
            _uiState.value = current.copy(
                testGesturesCompleted = newCount,
                lastTestGestureName = gestureName,
                canProceed = newCount >= current.testGesturesTotal &&
                    _uiState.value.pinchDistanceMm > 0f,
            )
        }
    }

    fun skipCalibration() {
        stopCalibrationJobs()
        _uiState.value = _uiState.value.copy(step = CalibrationStep.COMPLETE)
        releaseCalibrationCameraIfNeeded()
    }

    fun completeCalibration() {
        stopCalibrationJobs()
        val handSize = _uiState.value.handSizeMm
        val pinchDist = _uiState.value.pinchDistanceMm
        if (!handSize.isFinite() || handSize <= 0f || !pinchDist.isFinite() || pinchDist <= 0f) return
        viewModelScope.launch {
            runCatching {
                settingsRepository.updateCalibrationData(
                    handSizeMm = handSize,
                    pinchDistanceMm = pinchDist,
                )
            }.onFailure {
                Timber.e(it, "Failed to persist hand calibration")
            }
            _uiState.value = _uiState.value.copy(step = CalibrationStep.COMPLETE)
            releaseCalibrationCameraIfNeeded()
            Timber.i("Calibration complete and persisted: handSize=%.1fmm, pinchDist=%.1fmm",
                handSize, pinchDist)
        }
    }

    private fun stopCalibrationJobs() {
        handFrameJob?.cancel()
        measuringJob?.cancel()
        gestureTestJob?.cancel()
    }

    private fun releaseCalibrationCameraIfNeeded() {
        if (startedCameraForCalibration && !initialGesturesEnabled) {
            cameraServiceManager.stopTracking()
        }
        startedCameraForCalibration = false
    }

    init {
        // Fix B-3: while a setup flow is on screen, the accessibility service
        // must not act on the gestures the user is making *for* that flow. Without
        // this, pinching to press "Next" also sent a tap through to the
        // calibration screen, and swiping to test a pose scrolled the app out from
        // under the finger. The service reads [Suppression.isSuppressed].
        Suppression.acquire()
    }

    override fun onCleared() {
        Suppression.release()
        super.onCleared()
        stopCalibrationJobs()
        releaseCalibrationCameraIfNeeded()
    }
}
