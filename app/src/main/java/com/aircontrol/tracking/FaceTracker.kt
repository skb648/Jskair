package com.aircontrol.tracking

import android.content.Context
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarkerResult
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import com.aircontrol.runtime.StageLog
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.concurrent.Volatile
import kotlin.math.max

interface FaceTracker {
    val gazePoints: SharedFlow<GazePoint>
    val gazeObservations: SharedFlow<GazeObservation>
    fun initialize()
    fun processFrame(mpImage: MPImage, timestampMs: Long, onConsumed: (() -> Unit)? = null): Boolean
    fun close()
    fun isInitialized(): Boolean
    fun inFlightStats(nowMs: Long): InFlightStats
    fun updatePersonalizedModel(model: PersonalizedGazeCalibrationModel?)
    fun setCalibrationCollecting(active: Boolean)
    fun setAffineCalibrationActive(active: Boolean) {}
    fun setGpuAccelerationEnabled(enabled: Boolean) {}
    val activeDelegate: String get() = "CPU"
    val diagnostics: GazeDiagnostics
}

@Singleton
class FaceTrackerImpl @Inject constructor(
    @ApplicationContext private val context: Context,
) : FaceTracker {

    private var faceLandmarker: FaceLandmarker? = null
    @Volatile private var _isInitialized = false
    @Volatile private var isClosing = false

    /** One outstanding submission for the eye channel, plus its caller's completion hook. */
    private val inFlight = InFlightGate()
    private val pendingConsumed = InFlightCompletionSlot()

    private val closeLock = Any()
    private val jumpLock = Any()
    private val sessionGenCounter = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var activeSessionGen = 0L
    @Volatile private var lastSubmittedTimestampMs = Long.MIN_VALUE

    @Volatile private var calibrationCollecting = false
    @Volatile private var affineCalibrationActive = false
    private var lastPersonalizedX = Float.NaN
    private var lastPersonalizedY = Float.NaN
    private var personalizedCoastFrames = 0

    private data class ActiveModel(
        val model: PersonalizedGazeCalibrationModel,
        val reliability: Float,
    )

    @Volatile private var activeModel: ActiveModel? = null
    private val jumpPolicy = GazeJumpPolicy()

    private val _diagnostics = GazeDiagnostics()
    override val diagnostics: GazeDiagnostics get() = _diagnostics
    private val diagnosticsEnabled = com.aircontrol.BuildConfig.DEBUG

    private val _gazePoints = MutableSharedFlow<GazePoint>(
        extraBufferCapacity = 1,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )
    override val gazePoints: SharedFlow<GazePoint> = _gazePoints.asSharedFlow()

    private val _gazeObservations = MutableSharedFlow<GazeObservation>(
        extraBufferCapacity = 64,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )
    override val gazeObservations: SharedFlow<GazeObservation> = _gazeObservations.asSharedFlow()

    @Volatile private var gpuEnabled: Boolean = false
    private val gpuCrashGuard by lazy { GpuCrashGuard(context, "face") }
    @Volatile private var gpuRuntimeFailed: Boolean = false
    @Volatile private var _activeDelegate: String = "UNINITIALIZED"
    override val activeDelegate: String get() = _activeDelegate

    override fun setGpuAccelerationEnabled(enabled: Boolean) {
        synchronized(closeLock) {
            if (gpuEnabled == enabled) return
            gpuEnabled = enabled
            if (enabled) {
                gpuRuntimeFailed = false
                if (gpuCrashGuard.isBlocked) {
                    if (_isInitialized && _activeDelegate == "CPU") {
                        _activeDelegate = "CPU_FALLBACK"
                        com.aircontrol.runtime.PerfTelemetry.recordFaceDelegate(_activeDelegate)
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
                Timber.d("FaceTracker already initialized — reusing the loaded model")
                return
            }
            if (!validateModelFile()) {
                _activeDelegate = "ERROR"
                com.aircontrol.runtime.PerfTelemetry.recordFaceDelegate(_activeDelegate)
                StageLog.failure(StageLog.Stage.FACE_TRACKER_INIT, COMPONENT, "$MODEL_FILE not readable from assets")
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
                com.aircontrol.runtime.PerfTelemetry.recordFaceDelegate(_activeDelegate)
                StageLog.failure(StageLog.Stage.FACE_TRACKER_INIT, COMPONENT, "FaceLandmarker.createFromOptions($attemptedDelegateLabel) failed", lastInitError)
                return
            }
            faceLandmarker = landmarker
            _activeDelegate = resolvedDelegateLabel
            _isInitialized = true
            synchronized(jumpLock) { jumpPolicy.reset() }
            com.aircontrol.runtime.PerfTelemetry.recordFaceDelegate(_activeDelegate)
            StageLog.success(StageLog.Stage.FACE_TRACKER_INIT, COMPONENT, "delegate=${_activeDelegate} model=$MODEL_FILE")
            com.aircontrol.runtime.PerfTelemetry.recordTrackerEvent(
                "face-initialized(${_activeDelegate})",
                android.os.SystemClock.elapsedRealtime(),
            )
        }
    }

    override fun updatePersonalizedModel(model: PersonalizedGazeCalibrationModel?) {
        val next = model?.let {
            val p95 = it.validationMetrics.p95NormalizedError
            val reliability = if (p95.isFinite() && p95 >= 0.0) {
                (1f - (p95 / WORST_ACCEPTED_P95_ERROR).toFloat()).coerceIn(0f, 1f)
            } else {
                0f
            }
            ActiveModel(it, reliability)
        }
        synchronized(jumpLock) {
            activeModel = next
            jumpPolicy.reset()
        }
        Timber.i(
            if (model != null) "Personalized gaze model activated (trained %d, val p95 %.4f)"
                .format(java.util.Locale.US, model.createdAtMs, model.validationMetrics.p95NormalizedError)
            else "Personalized gaze model cleared — falling back to iris ratios",
        )
    }

    override fun processFrame(mpImage: MPImage, timestampMs: Long, onConsumed: (() -> Unit)?): Boolean {
        if (isClosing || !_isInitialized || isRecycledBitmapImage(mpImage)) {
            if (_isInitialized && !isClosing) {
                Timber.e("Refusing recycled bitmap MPImage in FaceTracker to avoid native crash")
            }
            onConsumed?.invoke()
            return false
        }
        val nowMs = android.os.SystemClock.elapsedRealtime()
        val reservationToken = inFlight.tryReserve(nowMs) ?: run {
            onConsumed?.invoke()
            return false
        }
        var accepted = false
        var displacedCallback: (() -> Unit)? = null
        try {
            synchronized(closeLock) {
                if (!isClosing) {
                    val landmarker = faceLandmarker
                    if (landmarker != null) {
                        val widthPx = runCatching { mpImage.width }.getOrDefault(0)
                        val heightPx = runCatching { mpImage.height }.getOrDefault(0)
                        val mediaPipeTimestampMs = if (timestampMs <= lastSubmittedTimestampMs) {
                            lastSubmittedTimestampMs + 1L
                        } else {
                            timestampMs
                        }
                        lastSubmittedTimestampMs = mediaPipeTimestampMs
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
            Timber.e(e, "Error processing face frame: submission failed")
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
            hadLandmarker = _isInitialized || faceLandmarker != null
            isClosing = true
            activeSessionGen = sessionGenCounter.incrementAndGet()
            try {
                faceLandmarker?.close()
            } catch (e: Throwable) {
                Timber.e(e, "Error closing FaceLandmarker")
            }
            if (hadLandmarker) {
                runCatching { gpuCrashGuard.onGracefulClose() }
            }
            faceLandmarker = null
            _isInitialized = false
            _activeDelegate = "UNINITIALIZED"
            inFlight.reset()
            pendingToRelease = pendingConsumed.clear()?.onConsumed
        }
        synchronized(jumpLock) {
            jumpPolicy.reset()
            lastPersonalizedX = Float.NaN
            lastPersonalizedY = Float.NaN
            personalizedCoastFrames = 0
        }
        pendingToRelease?.invoke()
        if (!hadLandmarker) return
        com.aircontrol.runtime.PerfTelemetry.recordFaceDelegate("UNINITIALIZED")

        Timber.i("FaceTracker closed")
        com.aircontrol.runtime.PerfTelemetry.recordTrackerEvent(
            "face-closed",
            android.os.SystemClock.elapsedRealtime(),
        )
    }

    override fun setCalibrationCollecting(active: Boolean) {
        calibrationCollecting = active
    }

    override fun setAffineCalibrationActive(active: Boolean) {
        affineCalibrationActive = active
    }

    override fun isInitialized(): Boolean = _isInitialized

    @Suppress("DEPRECATION")
    private fun handleResult(
        result: FaceLandmarkerResult,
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
            com.aircontrol.runtime.PerfTelemetry.recordFaceInference(latencyMs, nowMs)
        }

        val faceLandmarks = result.faceLandmarks()
        val width = completion.widthPx
        val height = completion.heightPx
        val currentActiveModel = activeModel
        if (faceLandmarks.isEmpty()) {
            synchronized(jumpLock) {
                jumpPolicy.reset()
                lastPersonalizedX = Float.NaN
                lastPersonalizedY = Float.NaN
                personalizedCoastFrames = 0
            }
            val ts = resultTimestampMs.coerceAtLeast(0L)
            _gazePoints.tryEmit(
                GazePoint(
                    x = 0.5f, y = 0.5f, ear = 1f, confidence = 0f,
                    eligibility = GazeEligibility.NOTHING, timestampMs = ts,
                ),
            )
            _gazeObservations.tryEmit(
                GazeObservation(
                    rawX = 0.5f, rawY = 0.5f, ear = 1f, quality = 0f,
                    poseValid = false, featureVector = null, timestampMs = ts,
                    faceDetected = false,
                ),
            )
            if (diagnosticsEnabled) {
                _diagnostics.record(
                    GazeDiagnostics.Sample(
                        timestampMs = ts, faceDetected = false, leftEyeValid = false, rightEyeValid = false,
                        leftEyeQuality = 0f, rightEyeQuality = 0f, ear = 1f, rawIrisX = 0.5f, rawIrisY = 0.5f,
                        headYawDeg = Float.NaN, headPitchDeg = Float.NaN, headPoseValid = false,
                        headPoseConfidence = 0f, calibrationActive = calibrationCollecting,
                        personalizedModelActive = currentActiveModel != null,
                        personalizedPredictionX = Float.NaN, personalizedPredictionY = Float.NaN,
                        rawConfidence = 0f, finalConfidence = 0f,
                        smoothingInputX = Float.NaN, smoothingInputY = Float.NaN,
                        smoothingOutputX = Float.NaN, smoothingOutputY = Float.NaN,
                        rejectionReason = GazeDiagnostics.RejectionReason.FACE_LOST,
                        gazeCursorX = Float.NaN, gazeCursorY = Float.NaN,
                    ),
                )
            }
            return
        }

        val landmarks = faceLandmarks[0]
        val ts = resultTimestampMs.coerceAtLeast(0L)

        var features: BinocularEyeFeatures? = null
        var pose: HeadPoseEstimate? = null
        var featureVector: CalibrationFeatureVector? = null
        val needsFeatureVector = currentActiveModel != null || calibrationCollecting
        if (landmarks.size >= CanonicalEyes.MIN_LANDMARK_COUNT && width > 0 && height > 0) {
            runCatching {
                val frame = buildFaceLandmarkFrame(result, landmarks, ts, width, height)
                val extracted = EyeFeatureExtractor.extract(frame)
                features = extracted
                val estimated = HeadPoseEstimator.estimate(frame, extracted)
                pose = estimated
                if (needsFeatureVector && estimated.isValid) {
                    featureVector = GazeCalibrationFeatureVectorBuilder.from(
                        HeadPoseNormalizer.normalize(extracted, estimated),
                    )
                }
            }.onFailure { Timber.e(it, "Gaze feature pipeline failed") }
        }

        val raw = features?.let(RawIrisGazeExtractor::from)

        val headAngleDeg = pose?.takeIf { it.isValid }?.let {
            max(kotlin.math.abs(it.yawDeg), kotlin.math.abs(it.pitchDeg))
        }
        val rollDeg = pose?.takeIf { it.isValid }?.rollDeg
        val model = currentActiveModel?.model
        val uncertainty = GazeUncertainty(
            faceDetected = true,
            eyeQuality = raw?.eyeQuality ?: 0f,
            binocularAgreement = raw?.binocularAgreement ?: 0f,
            poseConfidence = pose?.takeIf { it.isValid }?.confidence,
            headAngleDeg = headAngleDeg,
            poseValid = pose?.isValid == true,
            modelQuality = currentActiveModel?.reliability,
            modelAbsent = model == null,
            eyesUsed = raw?.eyesUsed ?: 0,
            rollDeg = rollDeg,
        )
        val eligibility = GazeEligibilityPolicy.evaluate(uncertainty)

        var screenX = 0.5f
        var screenY = 0.5f
        var space = GazePointSpace.CAMERA_RAW
        var jumpFactor = 1f
        var jumpHeld = false
        var usedPersonalizedPrediction = false
        if (raw != null) {
            // Skip head-pose compensation when affine calibration is active so serve space
            // matches GazeCalibration training observations (which are raw.h/raw.v).
            val applyHeadComp = !affineCalibrationActive && pose != null && pose.isValid
            val headCompX = if (applyHeadComp) pose!!.yawDeg * HEAD_POSE_COMP_X else 0f
            val headCompY = if (applyHeadComp) pose!!.pitchDeg * HEAD_POSE_COMP_Y else 0f
            screenX = (raw.h + headCompX).coerceIn(0f, 1f)
            screenY = (raw.v + headCompY).coerceIn(0f, 1f)
            val prediction = if (model != null && featureVector != null) {
                runCatching { model.predict(featureVector!!) }.getOrNull()
            } else {
                null
            }
            if (prediction != null && prediction.first.isFinite() && prediction.second.isFinite()) {
                // Negate raw.signedTravelX so unmirrored viewer-right aligns with screen-right predictedX.
                val decision = synchronized(jumpLock) {
                    jumpPolicy.evaluate(
                        predictedX = prediction.first.coerceIn(0f, 1f),
                        predictedY = prediction.second.coerceIn(0f, 1f),
                        irisX = -raw.signedTravelX,
                        irisY = raw.signedTravelY,
                        timestampMs = ts,
                    ).also {
                        lastPersonalizedX = it.x
                        lastPersonalizedY = it.y
                        personalizedCoastFrames = 0
                    }
                }
                screenX = decision.x
                screenY = decision.y
                space = GazePointSpace.SCREEN_NORMALIZED
                jumpFactor = decision.actionConfidenceFactor
                jumpHeld = decision.outcome == GazeJumpPolicy.JumpOutcome.HOLD
                usedPersonalizedPrediction = true
            } else if (model != null) {
                // Coast briefly during transient single-eye/pose loss instead of teleporting to CAMERA_RAW.
                val coasted = synchronized(jumpLock) {
                    if (lastPersonalizedX.isFinite() && lastPersonalizedY.isFinite() &&
                        personalizedCoastFrames < MAX_PERSONALIZED_COAST_FRAMES
                    ) {
                        personalizedCoastFrames++
                        lastPersonalizedX to lastPersonalizedY
                    } else {
                        null
                    }
                }
                if (coasted != null) {
                    screenX = coasted.first
                    screenY = coasted.second
                    space = GazePointSpace.SCREEN_NORMALIZED
                    jumpFactor = 0.5f
                    jumpHeld = true
                    usedPersonalizedPrediction = true
                }
            }
        }

        val eyeQuality = raw?.eyeQuality ?: 0f
        val confidence = when {
            raw == null -> 0f
            eligibility.eligibility == GazeEligibility.NOTHING -> 0f
            else -> eyeQuality.coerceIn(0f, 1f)
        }
        val actionConfidence = (confidence * jumpFactor).coerceIn(0f, 1f)
        val rejection = when {
            jumpHeld -> GazeDiagnostics.RejectionReason.PREDICTION_SUPPRESSED
            raw == null -> GazeDiagnostics.RejectionReason.LOW_EYE_QUALITY
            else -> eligibility.rejectionReason
        }

        val ear = raw?.eyeOpenness ?: 1f
        _gazeObservations.tryEmit(
            GazeObservation(
                rawX = raw?.h ?: 0.5f,
                rawY = raw?.v ?: 0.5f,
                ear = ear,
                quality = eyeQuality,
                poseValid = pose?.isValid == true,
                poseConfidence = pose?.takeIf { it.isValid }?.confidence ?: 0f,
                binocularAgreement = raw?.binocularAgreement ?: 0f,
                featureVector = featureVector,
                timestampMs = ts,
                faceDetected = true,
            ),
        )
        if (raw != null) {
            _gazePoints.tryEmit(
                GazePoint(
                    x = screenX,
                    y = screenY,
                    ear = ear,
                    confidence = confidence,
                    actionConfidence = actionConfidence,
                    eligibility = eligibility.eligibility,
                    timestampMs = ts,
                    space = space,
                ),
            )
        } else {
            _gazePoints.tryEmit(GazePoint(0.5f, 0.5f, ear = ear, confidence = 0f, eligibility = GazeEligibility.NOTHING, timestampMs = ts))
        }

        if (diagnosticsEnabled) {
            recordDiagnostics(
                timestampMs = ts,
                features = features,
                raw = raw,
                pose = pose,
                eligibility = eligibility,
                rejection = rejection,
                screenX = screenX,
                screenY = screenY,
                confidence = confidence,
                actionConfidence = actionConfidence,
                modelActive = model != null,
                usedPersonalizedPrediction = usedPersonalizedPrediction,
            )
        }
    }

    private fun recordDiagnostics(
        timestampMs: Long,
        features: BinocularEyeFeatures?,
        raw: RawIrisGaze?,
        pose: HeadPoseEstimate?,
        eligibility: GazeEligibilityPolicy.Decision,
        rejection: GazeDiagnostics.RejectionReason?,
        screenX: Float,
        screenY: Float,
        confidence: Float,
        actionConfidence: Float,
        modelActive: Boolean,
        usedPersonalizedPrediction: Boolean,
    ) {
        _diagnostics.record(
            GazeDiagnostics.Sample(
                timestampMs = timestampMs,
                faceDetected = true,
                leftEyeValid = features?.left != null,
                rightEyeValid = features?.right != null,
                leftEyeQuality = features?.left?.quality ?: 0f,
                rightEyeQuality = features?.right?.quality ?: 0f,
                ear = raw?.eyeOpenness ?: 0f,
                rawIrisX = raw?.h ?: 0f,
                rawIrisY = raw?.v ?: 0f,
                headYawDeg = pose?.yawDeg ?: Float.NaN,
                headPitchDeg = pose?.pitchDeg ?: Float.NaN,
                headPoseValid = pose?.isValid == true,
                headPoseConfidence = pose?.confidence ?: 0f,
                calibrationActive = calibrationCollecting,
                personalizedModelActive = modelActive,
                personalizedPredictionX = if (usedPersonalizedPrediction) screenX else Float.NaN,
                personalizedPredictionY = if (usedPersonalizedPrediction) screenY else Float.NaN,
                rawConfidence = confidence,
                finalConfidence = actionConfidence,
                smoothingInputX = screenX,
                smoothingInputY = screenY,
                smoothingOutputX = screenX,
                smoothingOutputY = screenY,
                rejectionReason = rejection ?: eligibility.rejectionReason
                    ?: GazeDiagnostics.RejectionReason.CURSOR_UPDATED,
                gazeCursorX = screenX,
                gazeCursorY = screenY,
            ),
        )
    }

    private fun buildFaceLandmarkFrame(
        result: FaceLandmarkerResult,
        landmarks: List<com.google.mediapipe.tasks.components.containers.NormalizedLandmark>,
        timestampMs: Long,
        widthPx: Int,
        heightPx: Int,
    ): FaceLandmarkFrame = checkNotNull(
        FaceLandmarkFrame.fromReader(
            frameId = timestampMs,
            timestampNs = timestampMs * 1_000_000L,
            timestampMs = timestampMs,
            trackerWidthPx = widthPx,
            trackerHeightPx = heightPx,
            isFrontCameraMirrored = GazeCoordinateContract.ANALYSIS_MIRRORED_HORIZONTALLY,
            facialTransformationMatrix = facialTransformationMatrix(result),
            reader = object : LandmarkReader {
                override val size: Int get() = landmarks.size
                override fun x(index: Int): Float = landmarks[index].x()
                override fun y(index: Int): Float = landmarks[index].y()
                override fun z(index: Int): Float = landmarks[index].z()
            },
        ),
    ) {
        "face landmark frame requires >= ${CanonicalEyes.MIN_LANDMARK_COUNT} landmarks"
    }

    private fun facialTransformationMatrix(result: FaceLandmarkerResult): FloatArray? = runCatching {
        val optional = result.facialTransformationMatrixes()
        if (!optional.isPresent || optional.get().isEmpty()) return@runCatching null
        optional.get()[0].takeIf { it.size == 16 && it.all(Float::isFinite) }?.clone()
    }.getOrNull()

    /** Last exception from [tryInitializeWithDelegate], for the stage record. */
    @Volatile internal var lastInitError: Throwable? = null

    private fun validateModelFile(): Boolean {
        return try {
            context.assets.open(MODEL_FILE).close()
            true
        } catch (e: Throwable) {
            lastInitError = e
            Timber.e(e, "Error opening face model file %s", MODEL_FILE)
            false
        }
    }

    internal fun tryInitializeWithDelegate(
        delegate: Delegate,
        sessionGen: Long = activeSessionGen,
    ): FaceLandmarker? {
        return try {
            val baseOptions = BaseOptions.builder()
                .setModelAssetPath(MODEL_FILE)
                .setDelegate(delegate)
                .build()
            val options = FaceLandmarker.FaceLandmarkerOptions.builder()
                .setBaseOptions(baseOptions)
                .setRunningMode(RunningMode.LIVE_STREAM)
                .setNumFaces(NUM_FACES)
                .setMinFaceDetectionConfidence(MIN_DETECTION_CONFIDENCE)
                .setMinFacePresenceConfidence(MIN_PRESENCE_CONFIDENCE)
                .setMinTrackingConfidence(MIN_TRACKING_CONFIDENCE)
                .setOutputFacialTransformationMatrixes(true)
                .setResultListener { result, _ ->
                    handleResult(result, result.timestampMs(), sessionGen)
                }
                .setErrorListener { error ->
                    handleRuntimeDelegateError(delegate, error, sessionGen)
                }
                .build()
            FaceLandmarker.createFromOptions(context, options).also {
                Timber.i("FaceLandmarker initialized with %s delegate", delegate)
            }
        } catch (e: Throwable) {
            lastInitError = e
            Timber.w(e, "Failed to initialize FaceLandmarker with %s delegate, initialization failed", delegate)
            null
        }
    }

    internal fun handleRuntimeDelegateError(
        delegate: Delegate,
        error: Throwable,
        sessionGen: Long = activeSessionGen,
    ) {
        Timber.e(error, "FaceLandmarker runtime error (delegate=%s)", delegate)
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
                "face-gpu-runtime-fallback",
                android.os.SystemClock.elapsedRealtime(),
            )
            Thread({
                runCatching {
                    synchronized(closeLock) {
                        if (!isClosing && sessionGen == activeSessionGen) {
                            close()
                            initialize()
                        }
                    }
                }.onFailure { Timber.e(it, "Async CPU fallback for FaceLandmarker failed") }
            }, "face-gpu-fallback").apply {
                isDaemon = true
            }.start()
        }
    }

    companion object {
        private const val COMPONENT = "FaceTrackerImpl"
        private const val MODEL_FILE = "face_landmarker.task"
        private const val NUM_FACES = 1
        private const val MIN_DETECTION_CONFIDENCE = 0.5f
        private const val MIN_PRESENCE_CONFIDENCE = 0.5f
        private const val MIN_TRACKING_CONFIDENCE = 0.5f
        private const val HEAD_POSE_COMP_X = 0.0072f
        private const val HEAD_POSE_COMP_Y = 0.0055f
        private const val MAX_PERSONALIZED_COAST_FRAMES = 3

        /** Matches GazeEligibilityPolicy normalization ceiling (fitter accepts <= 0.085). */
        private const val WORST_ACCEPTED_P95_ERROR = 0.10
    }
}
