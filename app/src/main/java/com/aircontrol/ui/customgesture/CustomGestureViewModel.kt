package com.aircontrol.ui.customgesture

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aircontrol.ui.Suppression
import com.aircontrol.accessibility.GestureAction
import com.aircontrol.data.model.CustomGesture
import com.aircontrol.data.model.CustomGestureDirection
import com.aircontrol.data.model.CustomGesturePose
import com.aircontrol.data.model.CustomGestureTrigger
import com.aircontrol.data.repository.SettingsRepository
import com.aircontrol.gesture.model.LandmarkTemplate
import com.aircontrol.tracking.HandTracker
import com.aircontrol.service.CameraServiceManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.UUID
import javax.inject.Inject
import kotlin.math.hypot

/** State for the custom gesture creation/edit screen. */
data class CustomGestureCreatorState(
    val name: String = "",
    val description: String = "",
    val selectedPose: CustomGesturePose = CustomGesturePose.PINCH,
    val selectedDirection: CustomGestureDirection = CustomGestureDirection.NONE,
    val selectedAction: GestureAction = GestureAction.TAP,
    val isEditing: Boolean = false,
    val editingGestureId: String? = null,
    val isEditingFingerCount: Boolean = false,
    val isEditingLandmarkTemplate: Boolean = false,
    // Fix (user test: custom gestures "bilkul dead"): live template recording.
    val capturedTemplate: CustomGestureTrigger.LandmarkTemplateTrigger? = null,
    val isCapturingTemplate: Boolean = false,
    val templateCaptureFailed: Boolean = false,
    val limitReached: Boolean = false,
    val isValid: Boolean = false,
    val isSaved: Boolean = false,
)

@HiltViewModel
class CustomGestureViewModel @Inject constructor(
    private val settingsRepository: SettingsRepository,
    private val handTracker: HandTracker,
    private val cameraServiceManager: CameraServiceManager,
) : ViewModel() {

    // Fix (verified U1): recording used to subscribe to hand frames while
    // tracking was OFF, time out, and then blame "bad lighting". Start the
    // camera ourselves for the capture; stop it again if we started it and
    // the user did not have gestures enabled.
    private var startedCameraForCapture = false
    private var resumedCameraForCapture = false
    private var captureJob: kotlinx.coroutines.Job? = null
    private var editingOriginalGesture: CustomGesture? = null
    @Volatile private var preCaptureGesturesEnabled = false

    init {
        Suppression.acquire()
    }

    override fun onCleared() {
        captureJob?.cancel()
        captureJob = null
        Suppression.release()
        releaseCaptureCamera()
        super.onCleared()
    }

    private fun releaseCaptureCamera() {
        if (startedCameraForCapture) {
            startedCameraForCapture = false
            if (!preCaptureGesturesEnabled) {
                cameraServiceManager.stopTracking()
            }
        }
        if (resumedCameraForCapture) {
            resumedCameraForCapture = false
            if (!preCaptureGesturesEnabled) {
                cameraServiceManager.pauseTracking(systemInitiated = false)
            }
        }
    }

    val customGestures = settingsRepository.customGestures
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyList(),
        )

    private val _creatorState = MutableStateFlow(CustomGestureCreatorState())
    val creatorState: StateFlow<CustomGestureCreatorState> = _creatorState.asStateFlow()

    fun updateName(name: String) {
        _creatorState.value = _creatorState.value.copy(
            name = name,
            limitReached = false,
            isValid = name.isNotBlank(),
        )
    }

    fun updateDescription(description: String) {
        _creatorState.value = _creatorState.value.copy(description = description)
    }

    fun updatePose(pose: CustomGesturePose) {
        _creatorState.value = _creatorState.value.copy(selectedPose = pose)
    }

    fun updateDirection(direction: CustomGestureDirection) {
        _creatorState.value = _creatorState.value.copy(selectedDirection = direction)
    }

    fun updateAction(action: GestureAction) {
        _creatorState.value = _creatorState.value.copy(selectedAction = action)
    }

    fun clearCapturedTemplate() {
        captureJob?.cancel()
        captureJob = null
        releaseCaptureCamera()
        _creatorState.value = _creatorState.value.copy(
            capturedTemplate = null,
            isCapturingTemplate = false,
            templateCaptureFailed = false,
            isEditingLandmarkTemplate = false,
        )
    }

    fun startEditing(gesture: CustomGesture) {
        captureJob?.cancel()
        captureJob = null
        releaseCaptureCamera()
        editingOriginalGesture = gesture
        when (gesture.triggerPose) {
            is CustomGestureTrigger.FingerCount -> {
                _creatorState.value = CustomGestureCreatorState(
                    name = gesture.name,
                    description = gesture.description,
                    selectedPose = CustomGesturePose.PINCH,
                    selectedDirection = CustomGestureDirection.NONE,
                    selectedAction = gesture.action,
                    isEditing = true,
                    editingGestureId = gesture.id,
                    isEditingFingerCount = true,
                    isValid = gesture.name.isNotBlank(),
                )
            }
            is CustomGestureTrigger.LandmarkTemplateTrigger -> {
                _creatorState.value = CustomGestureCreatorState(
                    name = gesture.name,
                    description = gesture.description,
                    selectedPose = CustomGesturePose.PINCH,
                    selectedDirection = CustomGestureDirection.NONE,
                    selectedAction = gesture.action,
                    isEditing = true,
                    editingGestureId = gesture.id,
                    isEditingLandmarkTemplate = true,
                    isValid = gesture.name.isNotBlank(),
                )
            }
            else -> {
                val trigger = gesture.triggerPose as? CustomGestureTrigger.PoseWithDirection
                _creatorState.value = CustomGestureCreatorState(
                    name = gesture.name,
                    description = gesture.description,
                    selectedPose = trigger?.pose ?: CustomGesturePose.PINCH,
                    selectedDirection = trigger?.direction ?: CustomGestureDirection.NONE,
                    selectedAction = gesture.action,
                    isEditing = true,
                    editingGestureId = gesture.id,
                    isEditingFingerCount = false,
                    isValid = gesture.name.isNotBlank(),
                )
            }
        }
    }

    fun resetCreator() {
        captureJob?.cancel()
        captureJob = null
        releaseCaptureCamera()
        editingOriginalGesture = null
        _creatorState.value = CustomGestureCreatorState()
    }

    fun captureTemplate() {
        if (_creatorState.value.isCapturingTemplate) return
        _creatorState.value = _creatorState.value.copy(
            isCapturingTemplate = true,
            templateCaptureFailed = false,
            capturedTemplate = null,
        )
        captureJob?.cancel()
        captureJob = viewModelScope.launch {
            preCaptureGesturesEnabled = runCatching {
                settingsRepository.userPreferences.first().gesturesEnabled
            }.getOrDefault(false)
            if (!cameraServiceManager.isTracking()) {
                cameraServiceManager.startTracking()
                startedCameraForCapture = true
            } else if (cameraServiceManager.isPaused()) {
                cameraServiceManager.resumeTracking()
                resumedCameraForCapture = true
            }
            try {
                val frames = withTimeoutOrNull(TEMPLATE_CAPTURE_TIMEOUT_MS) {
                    handTracker.handFrames
                        .filter {
                            it.isDetected &&
                                it.landmarks.size >= 21 &&
                                it.confidence.isFinite() &&
                                it.confidence >= MIN_TEMPLATE_CAPTURE_CONFIDENCE
                        }
                        .take(TEMPLATE_CAPTURE_FRAMES)
                        .toList()
                }
                if (frames == null || frames.size < TEMPLATE_CAPTURE_FRAMES) {
                    _creatorState.value = _creatorState.value.copy(
                        isCapturingTemplate = false,
                        templateCaptureFailed = true,
                    )
                    Timber.w("Template capture failed: only %d usable frames", frames?.size ?: 0)
                    return@launch
                }
                val pairCount = LandmarkTemplate.EXPECTED_DISTANCE_COUNT
                val acc = FloatArray(pairCount)
                val frameDist = FloatArray(pairCount)
                var validFrames = 0
                for (frame in frames) {
                    val lm = frame.landmarks
                    val aspect = frame.frameAspectRatio.takeIf { it.isFinite() && it in 0.4f..2.5f } ?: 1f
                    val handSize = hypot((lm[0].x - lm[9].x) * aspect, lm[0].y - lm[9].y)
                    if (!handSize.isFinite() || handSize < 1e-3f) continue
                    var frameValid = true
                    for (i in LandmarkTemplate.TEMPLATE_LANDMARK_PAIRS.indices) {
                        val (a, b) = LandmarkTemplate.TEMPLATE_LANDMARK_PAIRS[i]
                        val d = hypot((lm[a].x - lm[b].x) * aspect, lm[a].y - lm[b].y) / handSize
                        if (!d.isFinite()) {
                            frameValid = false
                            break
                        }
                        frameDist[i] = d
                    }
                    if (!frameValid) continue
                    for (i in 0 until pairCount) {
                        acc[i] += frameDist[i]
                    }
                    validFrames++
                }
                if (validFrames == 0) {
                    _creatorState.value = _creatorState.value.copy(
                        isCapturingTemplate = false,
                        templateCaptureFailed = true,
                    )
                    Timber.w("Template capture failed: zero valid frames after normalization")
                    return@launch
                }
                val averaged = acc.map { it / validFrames }
                if (averaged.any { !it.isFinite() }) {
                    _creatorState.value = _creatorState.value.copy(
                        isCapturingTemplate = false,
                        templateCaptureFailed = true,
                    )
                    return@launch
                }
                // Match CustomGesture.id on edit or seed the ID used on create so
                // ActionDispatcher (which matches CustomGesture.id == event.gestureId) finds it.
                val templateGestureId = _creatorState.value.editingGestureId ?: UUID.randomUUID().toString()
                val template = LandmarkTemplate(
                    gestureId = templateGestureId,
                    name = _creatorState.value.name.trim().ifBlank { "Shape" },
                    normalizedDistances = averaged,
                )
                _creatorState.value = _creatorState.value.copy(
                    isCapturingTemplate = false,
                    capturedTemplate = CustomGestureTrigger.LandmarkTemplateTrigger(template),
                    isValid = _creatorState.value.name.isNotBlank(),
                )
                Timber.i("Hand-shape template recorded (%d valid frames)", validFrames)
            } finally {
                releaseCaptureCamera()
            }
        }
    }

    fun saveGesture() {
        val state = _creatorState.value
        val trimmedName = state.name.trim()
        if (!state.isValid || trimmedName.isEmpty()) return

        if (!state.isEditing && customGestures.value.size >= MAX_CUSTOM_GESTURES) {
            _creatorState.value = state.copy(limitReached = true)
            Timber.w("Custom gesture limit reached (%d)", MAX_CUSTOM_GESTURES)
            return
        }

        val originalGesture = if (state.isEditing && state.editingGestureId != null) {
            editingOriginalGesture?.takeIf { it.id == state.editingGestureId }
                ?: customGestures.value.find { it.id == state.editingGestureId }
        } else {
            null
        }

        val rawTrigger = when {
            state.capturedTemplate != null -> state.capturedTemplate
            state.isEditingFingerCount && originalGesture?.triggerPose is CustomGestureTrigger.FingerCount ->
                originalGesture.triggerPose
            state.isEditingLandmarkTemplate && originalGesture?.triggerPose is CustomGestureTrigger.LandmarkTemplateTrigger ->
                originalGesture.triggerPose
            else -> CustomGestureTrigger.PoseWithDirection(
                pose = state.selectedPose,
                direction = state.selectedDirection,
            )
        }

        val gestureId = when {
            state.editingGestureId != null -> state.editingGestureId
            rawTrigger is CustomGestureTrigger.LandmarkTemplateTrigger -> rawTrigger.template.gestureId
            else -> UUID.randomUUID().toString()
        }

        val triggerPose = if (rawTrigger is CustomGestureTrigger.LandmarkTemplateTrigger) {
            CustomGestureTrigger.LandmarkTemplateTrigger(
                rawTrigger.template.copy(
                    gestureId = gestureId,
                    name = trimmedName,
                ),
            )
        } else {
            rawTrigger
        }

        val gesture = CustomGesture(
            id = gestureId,
            name = trimmedName,
            description = state.description.trim(),
            triggerPose = triggerPose,
            action = state.selectedAction,
            isEnabled = originalGesture?.isEnabled ?: true,
        )

        viewModelScope.launch {
            if (state.isEditing) {
                settingsRepository.updateCustomGesture(gesture)
            } else {
                settingsRepository.addCustomGesture(gesture)
            }
            editingOriginalGesture = null
            _creatorState.value = _creatorState.value.copy(isSaved = true, limitReached = false)
            Timber.i("Custom gesture saved: %s -> %s", gesture.name, gesture.action)
        }
    }

    fun deleteGesture(gestureId: String) {
        viewModelScope.launch {
            settingsRepository.deleteCustomGesture(gestureId)
        }
    }

    fun toggleGesture(gestureId: String, enabled: Boolean) {
        viewModelScope.launch {
            settingsRepository.enableCustomGesture(gestureId, enabled)
        }
    }

    companion object {
        /** ~2s of usable frames at ~15fps of clean hand detections. */
        private const val TEMPLATE_CAPTURE_FRAMES = 30
        private const val TEMPLATE_CAPTURE_TIMEOUT_MS = 10_000L
        private const val MIN_TEMPLATE_CAPTURE_CONFIDENCE = 0.70f
        private const val MAX_CUSTOM_GESTURES = 50
    }
}
