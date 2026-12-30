package com.aircontrol.ui.gazecalibration

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aircontrol.camera.CameraService
import com.aircontrol.ui.Suppression
import com.aircontrol.data.repository.SettingsRepository
import com.aircontrol.tracking.CalibrationSample
import com.aircontrol.tracking.CalibrationTargets
import com.aircontrol.tracking.FaceTracker
import com.aircontrol.tracking.GazeCalibration
import com.aircontrol.tracking.GazeCalibrationFeatureSchema
import com.aircontrol.tracking.GazeEligibilityPolicy
import com.aircontrol.tracking.GazeUncertainty
import com.aircontrol.tracking.PersonalizedGazeCalibrationFitter
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import javax.inject.Inject

/** Why calibration is currently blocked / failed (Fix C4: specific, actionable reasons). */
enum class GazeCalibrationError {
    EYE_TRACKING_DISABLED,
    MASTER_SWITCH_OFF,
    CAMERA_NOT_RUNNING,
    FACE_NOT_VISIBLE,
    NOT_ENOUGH_SAMPLES,
    FIT_FAILED,
}

/**
 * UI state for the 9-point personalized gaze calibration flow.
 */
data class GazeCalibrationState(
    val currentPointIndex: Int = 0,
    val totalPoints: Int = CalibrationTargets.ALL.size,
    val isCollecting: Boolean = false,
    val isComplete: Boolean = false,
    val error: GazeCalibrationError? = null,
    val prerequisitesChecked: Boolean = false,
    // Fix (verified critical #5): the session never self-starts. The user
    // taps Start after they are holding the phone comfortably and looking at
    // the first dot; previously collection began the instant a face appeared.
    val awaitingStart: Boolean = true,
    // Fix (verified critical #5): show the achieved fit quality instead of a
    // silent success. Null while unknown; normalized p95 error otherwise.
    val qualityP95: Float? = null,
)

/**
 * Drives the personalized (Fix A5) 9-point gaze calibration.
 *
 * For each of the 9 targets (the deterministic [CalibrationTarget] grid) the
 * user fixates while head-pose-normalized feature vectors are sampled, then a
 * quadratic ridge regression is fitted and persisted. The legacy 5-point-style
 * affine fit on averaged iris ratios is still computed from the *same* session
 * and stored as an automatic fallback, so a model that later fails its
 * transform-signature check degrades to a working calibration instead of none.
 */
@HiltViewModel
class GazeCalibrationViewModel @Inject constructor(
    private val settingsRepository: SettingsRepository,
    private val faceTracker: FaceTracker,
    @ApplicationContext private val appContext: Context,
) : ViewModel() {

    private var activePointJob: kotlinx.coroutines.Job? = null
    private var prereqJob: kotlinx.coroutines.Job? = null
    private var collectSessionGen = 0L
    @Volatile private var isFinishingFit = false

    override fun onCleared() {
        activePointJob?.cancel()
        prereqJob?.cancel()
        // Perf audit P8: belt-and-braces — if the VM dies mid-collection the
        // coroutine's finally normally runs, but never leave the tracker's
        // advanced pipeline latched on for a dead session.
        runCatching { faceTracker.setCalibrationCollecting(false) }
        Suppression.release()
        super.onCleared()
    }

    private val _uiState = MutableStateFlow(GazeCalibrationState())
    val uiState: StateFlow<GazeCalibrationState> = _uiState.asStateFlow()

    val reducedMotion: StateFlow<Boolean> = settingsRepository.userPreferences
        .map { it.reducedMotion }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = false,
        )

    // Fit quality of the last successful save (for the complete screen).
    private var savedP95: Float? = null

    // Accumulated calibration data.
    // Per-point sample lists so a Retry can replace one dot without
    // misaligning or discarding the whole session (verified critical #5).
    private val featureSamplesPerPoint =
        ArrayList<MutableList<CalibrationSample>>(CalibrationTargets.ALL.size)
    private val rawGazeAverages = ArrayList<Pair<Float, Float>>(CalibrationTargets.ALL.size)
    private val screenPoints = ArrayList<Pair<Float, Float>>(CalibrationTargets.ALL.size)

    private val featureSamples: List<CalibrationSample>
        get() = featureSamplesPerPoint.flatten()

    init {
        // Fix B-3: while a setup flow is on screen, the accessibility service
        // must not act on the gestures the user is making *for* that flow.
        Suppression.acquire()
        _uiState.value = GazeCalibrationState(totalPoints = CalibrationTargets.ALL.size)
        checkPrerequisites()
    }

    /** Fix C4: checks every real precondition, each with its own actionable error. */
    private fun checkPrerequisites() {
        prereqJob?.cancel()
        val gen = ++collectSessionGen
        prereqJob = viewModelScope.launch {
            val prefs = settingsRepository.userPreferences.first()
            if (gen != collectSessionGen) return@launch
            val blockedBy = when {
                !prefs.eyeTrackingEnabled -> GazeCalibrationError.EYE_TRACKING_DISABLED
                !prefs.gesturesEnabled -> GazeCalibrationError.MASTER_SWITCH_OFF
                !CameraService.isRunning.value -> GazeCalibrationError.CAMERA_NOT_RUNNING
                else -> null
            }
            if (blockedBy != null) {
                _uiState.value = _uiState.value.copy(
                    error = blockedBy,
                    prerequisitesChecked = true,
                    isCollecting = false,
                )
                return@launch
            }
            // The camera service may still be initializing the face landmarker
            // right after the toggle; wait briefly for the first face frame.
            val firstFace = withTimeoutOrNull(FACE_WARMUP_TIMEOUT_MS) {
                faceTracker.gazeObservations.first { it.faceDetected }
            }
            if (gen != collectSessionGen) return@launch
            _uiState.value = _uiState.value.copy(
                error = if (firstFace == null) GazeCalibrationError.FACE_NOT_VISIBLE else null,
                prerequisitesChecked = true,
                // Stay at the Ready gate until the user taps Start.
                awaitingStart = firstFace != null,
            )
        }
    }

    /** Fix (verified critical #5): explicit user gate — "Ready? Start". */
    fun startCollection() {
        _uiState.value = _uiState.value.copy(awaitingStart = false, error = null)
        collectCurrentPoint()
    }

    /** Re-checks prerequisites (called when the user returns to the screen). */
    fun refreshEyeTracking() {
        activePointJob?.cancel()
        _uiState.value = _uiState.value.copy(prerequisitesChecked = false, isCollecting = false, error = null)
        checkPrerequisites()
    }

    /**
     * Collects calibration data for the currently active target.
     *
     * Applies a fixate delay first so the user has time to look at the dot
     * before sampling begins (Fix C5: 1.2s → 1.5s, sampling 0.9s → 2.5s; the
     * old timing captured mid-saccade looks and fed the fitter garbage).
     */
    fun collectCurrentPoint() {
        val state = _uiState.value
        if (state.isCollecting || state.isComplete) return
        if (!state.prerequisitesChecked || state.error != null) return
        if (state.awaitingStart) return
        val index = state.currentPointIndex
        // Fix (verified critical #5): a Retry recollects the current dot by
        // trimming any data already stored at/after this index first, so the
        // fit inputs never end up misaligned.
        trimCollectedDataTo(index)
        val target = CalibrationTargets.ALL[index]
        _uiState.value = state.copy(isCollecting = true, error = null)

        activePointJob?.cancel()
        val gen = ++collectSessionGen
        activePointJob = viewModelScope.launch {
            // Perf audit P8: request feature vectors for this fixation + window.
            faceTracker.setCalibrationCollecting(true)
            try {
                // Fixate delay: let the user settle their gaze (and head) on the target.
                delay(FIXATE_MS)
                if (gen != collectSessionGen) return@launch

                val samples = ArrayList<CalibrationSample>()
                var rawSumX = 0f
                var rawSumY = 0f
                var faceFrames = 0
                var qualifiedFrames = 0

                val activeCollectJob = launch {
                    faceTracker.gazeObservations.collect { obs ->
                        if (!obs.faceDetected) return@collect
                        faceFrames++
                        val canUseForRaw = obs.quality >= CALIBRATION_RAW_MIN_QUALITY &&
                            obs.ear > CALIBRATION_MIN_OPEN_EAR &&
                            obs.poseValid
                        if (canUseForRaw) {
                            rawSumX += obs.rawX
                            rawSumY += obs.rawY
                            qualifiedFrames++
                        }
                        val eligibilityOk = GazeEligibilityPolicy.calibrationEligible(
                            u = GazeUncertainty(
                                faceDetected = obs.faceDetected,
                                eyeQuality = obs.quality,
                                binocularAgreement = obs.binocularAgreement,
                                poseConfidence = obs.poseConfidence,
                                headAngleDeg = null,
                                poseValid = obs.poseValid,
                                modelQuality = null,
                                modelAbsent = true,
                                eyesUsed = 2,
                                rollDeg = null,
                            ),
                            eyeOpenness = obs.ear,
                        )
                        if (!eligibilityOk) return@collect
                        val vector = obs.featureVector ?: return@collect
                        val sample = CalibrationSample.acceptOrNull(
                            target = target,
                            featureVector = vector,
                            timestampMs = obs.timestampMs,
                            quality = obs.quality,
                            poseValid = obs.poseValid,
                        )
                        if (sample != null) {
                            samples.add(sample)
                            if (samples.size >= TARGET_SAMPLE_GOAL) {
                                this@launch.coroutineContext[kotlinx.coroutines.Job]?.cancel()
                            }
                        }
                    }
                }
                if (samples.size >= TARGET_SAMPLE_GOAL) activeCollectJob.cancel()

                // Scale collection timeout adaptively when a slow device hasn't gathered enough frames yet.
                val startWaitMs = System.currentTimeMillis()
                withTimeoutOrNull(COLLECT_WINDOW_MS) { activeCollectJob.join() }
                if (samples.size < MIN_SAMPLES_PER_TARGET && faceFrames > 0) {
                    val elapsedSec = ((System.currentTimeMillis() - startWaitMs) / 1000.0).coerceAtLeast(0.5)
                    val observedFps = faceFrames / elapsedSec
                    if (observedFps < 15.0 && activeCollectJob.isActive) {
                        val extraMs = ((MIN_SAMPLES_PER_TARGET - samples.size) / observedFps.coerceAtLeast(4.0) * 1500.0)
                            .toLong()
                            .coerceIn(500L, 2_500L)
                        withTimeoutOrNull(extraMs) { activeCollectJob.join() }
                    }
                }
                activeCollectJob.cancel()
                withTimeoutOrNull(500L) { activeCollectJob.join() }
                if (gen != collectSessionGen) return@launch

                if (faceFrames < MIN_FACE_FRAMES_PER_TARGET) {
                    _uiState.value = _uiState.value.copy(isCollecting = false, error = GazeCalibrationError.FACE_NOT_VISIBLE)
                    return@launch
                }
                if (samples.size < MIN_SAMPLES_PER_TARGET) {
                    _uiState.value = _uiState.value.copy(isCollecting = false, error = GazeCalibrationError.NOT_ENOUGH_SAMPLES)
                    return@launch
                }
                if (qualifiedFrames == 0) {
                    _uiState.value = _uiState.value.copy(isCollecting = false, error = GazeCalibrationError.NOT_ENOUGH_SAMPLES)
                    return@launch
                }

                if (featureSamplesPerPoint.size > index) featureSamplesPerPoint[index] = ArrayList(samples)
                else featureSamplesPerPoint.add(ArrayList(samples))
                if (rawGazeAverages.size > index) rawGazeAverages[index] = (rawSumX / qualifiedFrames) to (rawSumY / qualifiedFrames)
                else rawGazeAverages.add((rawSumX / qualifiedFrames) to (rawSumY / qualifiedFrames))
                if (screenPoints.size > index) screenPoints[index] = target.x to target.y
                else screenPoints.add(target.x to target.y)

                val next = index + 1
                if (next >= CalibrationTargets.ALL.size) {
                    isFinishingFit = true
                    try {
                        finishCalibration()
                    } finally {
                        isFinishingFit = false
                    }
                } else {
                    _uiState.value = _uiState.value.copy(
                        currentPointIndex = next,
                        isCollecting = false,
                    )
                }
            } finally {
                if (gen == collectSessionGen) {
                    faceTracker.setCalibrationCollecting(false)
                }
            }
        }
    }

    private suspend fun finishCalibration() {
        val (fullScreenW, fullScreenH) = runCatching {
            val wm = appContext.getSystemService(android.content.Context.WINDOW_SERVICE) as android.view.WindowManager
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                val b = wm.currentWindowMetrics.bounds
                b.width() to b.height()
            } else {
                val dm = android.util.DisplayMetrics()
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getRealMetrics(dm)
                dm.widthPixels to dm.heightPixels
            }
        }.getOrElse {
            val m = appContext.resources.displayMetrics
            m.widthPixels to m.heightPixels
        }
        var anySaved = false

        val centroids = rawGazeAverages.toList()
        if (centroids.size >= 2) {
            var spreadX = 0f
            var spreadY = 0f
            for (i in centroids.indices) {
                for (j in i + 1 until centroids.size) {
                    spreadX = maxOf(spreadX, kotlin.math.abs(centroids[i].first - centroids[j].first))
                    spreadY = maxOf(spreadY, kotlin.math.abs(centroids[i].second - centroids[j].second))
                }
            }
            if (spreadX < MIN_TARGET_SIGNAL_SPREAD_X || spreadY < MIN_TARGET_SIGNAL_SPREAD_Y) {
                Timber.w(
                    "Calibration gaze signal spread x=%.4f (min %.4f) y=%.4f (min %.4f) — rejecting session",
                    spreadX,
                    MIN_TARGET_SIGNAL_SPREAD_X,
                    spreadY,
                    MIN_TARGET_SIGNAL_SPREAD_Y,
                )
                _uiState.value = _uiState.value.copy(isCollecting = false, error = GazeCalibrationError.FIT_FAILED)
                return
            }
        }

        // ---- 1) Personalized (head-pose aware) model ----
        val samplesSnapshot = featureSamples.toList()
        val fit = withContext(Dispatchers.Default) {
            PersonalizedGazeCalibrationFitter.fit(
                rawSamples = samplesSnapshot,
                regularization = PERSONALIZED_RIDGE_REGULARIZATION,
                transformSignature = GazeCalibrationFeatureSchema.TRANSFORM_SIGNATURE,
                screenWidthPx = fullScreenW,
                screenHeightPx = fullScreenH,
                createdAtMs = System.currentTimeMillis(),
            )
        }
        if (fit.isSuccess && fit.model != null) {
            settingsRepository.updatePersonalizedGazeCalibration(fit.model.toSerialized())
            anySaved = true
            savedP95 = fit.model.validationMetrics.p95NormalizedError.toFloat()
            Timber.i(
                "Personalized gaze calibration saved (%d samples, val p95=%.4f)",
                fit.model.validationMetrics.sampleCount,
                fit.model.validationMetrics.p95NormalizedError,
            )
        } else {
            Timber.w("Personalized gaze calibration failed: %s — falling back to affine", fit.failure)
        }

        // ---- 2) Affine fallback on the same session's averaged raw ratios ----
        val affineSaved = fitAffineFallback()
        if (affineSaved) {
            anySaved = true
            if (!fit.isSuccess || fit.model == null) {
                // Clear any stale personalized model so the newly saved affine calibration takes effect.
                settingsRepository.updatePersonalizedGazeCalibration("")
                savedP95 = null
            }
        } else if (fit.isSuccess && fit.model != null) {
            // Clear any stale affine calibration so a fresh personalized fit never mixes with old affine fallback.
            settingsRepository.updateGazeCalibration("")
        }

        if (anySaved) {
            _uiState.value = _uiState.value.copy(
                isCollecting = false,
                isComplete = true,
                qualityP95 = savedP95,
            )
        } else {
            _uiState.value = _uiState.value.copy(
                isCollecting = false,
                error = GazeCalibrationError.FIT_FAILED,
            )
        }
    }

    /** Drops collected samples at/after [index] so a point can be retried cleanly. */
    private fun trimCollectedDataTo(index: Int) {
        while (featureSamplesPerPoint.size > index) featureSamplesPerPoint.removeAt(featureSamplesPerPoint.lastIndex)
        if (rawGazeAverages.size > index) {
            repeat(rawGazeAverages.size - index) { rawGazeAverages.removeAt(rawGazeAverages.lastIndex) }
        }
        if (screenPoints.size > index) {
            repeat(screenPoints.size - index) { screenPoints.removeAt(screenPoints.lastIndex) }
        }
    }

    private suspend fun fitAffineFallback(): Boolean {
        return try {
            val gazeSnapshot = rawGazeAverages.toList()
            val screenSnapshot = screenPoints.toList()
            if (gazeSnapshot.size < 3) return false

            val (calibration, meanResidual) = withContext(Dispatchers.Default) {
                var gaze = gazeSnapshot
                var screen = screenSnapshot
                var cal = GazeCalibration.fit(gaze, screen)
                var residuals = cal.residuals(gaze, screen)

                if (residuals.isNotEmpty()) {
                    val worst = residuals.indices.maxByOrNull { residuals[it] } ?: -1
                    val median = residuals.sorted().getOrNull(residuals.size / 2) ?: 0f
                    if (worst >= 0 && residuals[worst] > OUTLIER_ABSOLUTE &&
                        residuals[worst] > median * OUTLIER_RELATIVE && gaze.size > MIN_FIT_POINTS
                    ) {
                        gaze = gaze.filterIndexed { i, _ -> i != worst }
                        screen = screen.filterIndexed { i, _ -> i != worst }
                        cal = GazeCalibration.fit(gaze, screen)
                        residuals = cal.residuals(gaze, screen)
                    }
                }
                val mean = if (residuals.isEmpty()) 1f else residuals.average().toFloat()
                cal to mean
            }
            if (!meanResidual.isFinite() || meanResidual > MAX_MEAN_RESIDUAL) {
                Timber.w("Affine gaze fallback rejected: mean residual %.3f", meanResidual)
                return false
            }
            settingsRepository.updateGazeCalibration(
                com.aircontrol.tracking.GazeCalibration.toStringV2(calibration.toFloatArray()),
            )
            Timber.i("Affine gaze fallback saved (mean residual %.3f)", meanResidual)
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "Affine gaze fallback fit failed")
            false
        }
    }

    /** Clears the error and retries the current point (explicit user action). */
    fun retryCurrentPoint() {
        activePointJob?.cancel()
        prereqJob?.cancel()
        val gen = ++collectSessionGen
        val index = _uiState.value.currentPointIndex
        trimCollectedDataTo(index)
        _uiState.value = _uiState.value.copy(
            error = null,
            isCollecting = false,
            prerequisitesChecked = false,
            awaitingStart = false,
        )
        prereqJob = viewModelScope.launch {
            val prefs = settingsRepository.userPreferences.first()
            if (gen != collectSessionGen) return@launch
            val blockedBy = when {
                !prefs.eyeTrackingEnabled -> GazeCalibrationError.EYE_TRACKING_DISABLED
                !prefs.gesturesEnabled -> GazeCalibrationError.MASTER_SWITCH_OFF
                !CameraService.isRunning.value -> GazeCalibrationError.CAMERA_NOT_RUNNING
                else -> null
            }
            if (blockedBy != null) {
                _uiState.value = _uiState.value.copy(error = blockedBy, prerequisitesChecked = true)
                return@launch
            }
            val firstFace = withTimeoutOrNull(FACE_WARMUP_TIMEOUT_MS) {
                faceTracker.gazeObservations.first { it.faceDetected }
            }
            if (gen != collectSessionGen) return@launch
            if (firstFace == null) {
                _uiState.value = _uiState.value.copy(
                    error = GazeCalibrationError.FACE_NOT_VISIBLE,
                    prerequisitesChecked = true,
                )
                return@launch
            }
            _uiState.value = _uiState.value.copy(prerequisitesChecked = true)
            collectCurrentPoint()
        }
    }

    /** Restarts calibration from scratch. */
    fun restartCalibration() {
        activePointJob?.cancel()
        prereqJob?.cancel()
        collectSessionGen++
        faceTracker.setCalibrationCollecting(false)
        featureSamplesPerPoint.clear()
        rawGazeAverages.clear()
        screenPoints.clear()
        savedP95 = null
        _uiState.value = GazeCalibrationState(totalPoints = CalibrationTargets.ALL.size)
        checkPrerequisites()
    }

    /** Pauses active point collection when the user leaves the screen. */
    fun pauseCollection() {
        if (!_uiState.value.isCollecting || isFinishingFit) return
        activePointJob?.cancel()
        activePointJob = null
        collectSessionGen++
        faceTracker.setCalibrationCollecting(false)
        _uiState.value = _uiState.value.copy(isCollecting = false, awaitingStart = true)
    }

    /** Removes both personalized and affine gaze calibrations and restarts from scratch. */
    fun clearCalibration() {
        viewModelScope.launch {
            settingsRepository.updatePersonalizedGazeCalibration("")
            settingsRepository.updateGazeCalibration("")
            savedP95 = null
            restartCalibration()
        }
    }

    companion object {
        /**
         * The 9 calibration targets as (x, y) screen-normalized pairs — the UI
         * renders exactly these (single source of truth with the fitter).
         */
        val CALIBRATION_TARGET_POINTS: List<Pair<Float, Float>> =
            CalibrationTargets.ALL.map { it.x to it.y }

        /** A point this far off (normalized screen units) is a miss, not noise. */
        private const val OUTLIER_ABSOLUTE = 0.16f

        /** ...and only dropped when it is this many times worse than the median. */
        private const val OUTLIER_RELATIVE = 3f

        /** Refuse to save an affine mapping that is on average this far off. */
        private const val MAX_MEAN_RESIDUAL = 0.09f

        /** An affine fit needs three points; below that a dropped outlier is fatal. */
        private const val MIN_FIT_POINTS = 3

        /** How long to wait for the first face frame before declaring failure. */
        private const val FACE_WARMUP_TIMEOUT_MS = 4_000L

        // Fix C5: generous, human-paced timing.
        // Fix (audit #30): trimmed 1500→1200 / 2500→2200 and the early-stop above
        // (TARGET_SAMPLE_GOAL) — a ~36s continuous stare session is a fatigue and
        // dropout risk for accessibility users; this lands near ~26s in practice.
        private const val FIXATE_MS = 1_200L
        private const val COLLECT_WINDOW_MS = 2_200L
        private const val MIN_FACE_FRAMES_PER_TARGET = 15

        /**
         * 12 per target × 9 targets = 108 raw samples, comfortably above the
         * fitter's MIN_TOTAL_SAMPLES (90) even after its robust outlier filter
         * drops a few — otherwise the personalized fit would silently fail and
         * every session would degrade to the affine fallback.
         */
        private const val MIN_SAMPLES_PER_TARGET = 12

        // Fix (audit #30): once a target has this many clean samples the
        // collector ends it early (see collectCurrentPoint).
        private const val TARGET_SAMPLE_GOAL = 20

        // Fix (audit #33): frames allowed into the affine-fallback averages.
        private const val CALIBRATION_RAW_MIN_QUALITY = 0.45f
        private const val CALIBRATION_MIN_OPEN_EAR = 0.16f

        // Stronger ridge penalty prevents overfitting collinear iris/head-pose features on 9 targets.
        private const val PERSONALIZED_RIDGE_REGULARIZATION = 0.5

        // Separate horizontal and vertical raw-gaze spread minimums so 1D-only motion is rejected.
        private const val MIN_TARGET_SIGNAL_SPREAD_X = 0.04f
        private const val MIN_TARGET_SIGNAL_SPREAD_Y = 0.03f
    }
}
