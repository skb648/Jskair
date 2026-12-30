package com.aircontrol.camera

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.hardware.camera2.CameraManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Display
import android.view.OrientationEventListener
import android.view.Surface
import java.util.concurrent.atomic.AtomicInteger
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import com.aircontrol.MainActivity
import com.aircontrol.R
import com.aircontrol.runtime.PerfTelemetry
import com.aircontrol.runtime.ResourceGovernor
import com.aircontrol.util.CrashGuard
import com.aircontrol.tracking.AdaptiveFpsController
import com.aircontrol.tracking.HandTracker
import com.aircontrol.tracking.SlotPool
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.MPImage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import com.aircontrol.util.collectGuarded
import com.aircontrol.util.launchGuarded
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import com.aircontrol.runtime.StageLog
import timber.log.Timber
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Foreground service that manages the camera and feeds frames to HandTracker.
 *
 * Key fixes in this revision:
 * - returns START_NOT_STICKY so Android does not silently re-arm the camera
 *   after a process kill (fix #14)
 * - checks camera permission before binding (fix #15)
 * - defers start while the keyguard is locked (fix #7)
 * - frame watchdog respects user pause and keyguard (fix #7, #8)
 * - face tracker only runs when eye tracking is enabled (fix #11)
 * - tracker init is off the main thread (fix #12)
 * - pipelineJobs access is thread-safe (fix #20)
 * - executor shutdown runs off the main thread (fix #22)
 * - single source of truth for isRunning/isPaused in companion state so
 *   external consumers (CameraServiceManager, ViewModels) can read it
 * - only FOREGROUND_SERVICE_TYPE_CAMERA is declared (fix #88)
 */
class CameraService : LifecycleService() {

    companion object {
        /**
         * P0-2: how many frames may be in flight at once. Five slots ensure the camera thread
         * is never starved and frames are not dropped while concurrent Hand and Face models execute.
         */
        private const val FRAME_BUFFER_SLOTS = 5

        /** Analysis resolution; smaller in hand-only mode (44% fewer pixels than VGA) for faster conversion and cooler thermals. */
        private const val ANALYSIS_WIDTH = 640
        private const val ANALYSIS_HEIGHT = 480
        private const val HAND_ONLY_ANALYSIS_WIDTH = 480
        private const val HAND_ONLY_ANALYSIS_HEIGHT = 360
        const val CHANNEL_ID = "aircontrol_tracking"

        /** How often the watchdog checks the pipeline (ms). Fix (verified R6):
         *  5 s period + 5 s stall threshold made a wedged camera freeze for
         *  10-15 s before recovery; 3 s/3 s lands around 6-8 s worst case. */
        private const val WATCHDOG_PERIOD_MS = 3_000L

        /** Capped at 30 FPS while eye tracking is active to balance gaze latency and thermals. */
        private const val EYE_MODE_FPS_CAP = 30

        /** After a tracker is found missing, retry every N ticks. */
        private const val TRACKER_RETRY_TICKS = 3
        private const val CAMERA_RETRY_BASE_MS = 2_000L

        const val NOTIFICATION_ID = 1001

        private const val STAGE_COMPONENT = "CameraService"
        const val ACTION_START = "com.aircontrol.action.START_TRACKING"
        const val ACTION_STOP = "com.aircontrol.action.STOP_TRACKING"
        const val ACTION_PAUSE = "com.aircontrol.action.PAUSE_TRACKING"
        // Fix (audit #21): the screen-off pause must be distinguishable from the
        // notification's Pause button. A user pause is sticky (the watchdog may
        // never revive it); a system pause may be auto-recovered on wake.
        const val ACTION_SYSTEM_PAUSE = "com.aircontrol.action.SYSTEM_PAUSE_TRACKING"
        const val ACTION_RESUME = "com.aircontrol.action.RESUME_TRACKING"

        const val COMMAND_START = 1
        // Fix B-4: the notification's Stop button. Used to be a bare ACTION_STOP,
        // which left the master gesture switch ON; the accessibility service
        // watchdog then revived the camera a few seconds later and the "Stop"
        // button appeared to do nothing. This variant stops the session *and*
        // turns the switch off, so the app state and the notification agree.
        const val ACTION_STOP_AND_DISABLE = "com.aircontrol.action.STOP_AND_DISABLE"
        const val COMMAND_STOP = 2
        const val COMMAND_PAUSE = 3
        const val COMMAND_RESUME = 4

        data class ServiceState(
            /** True only after CameraX is bound and the analyzer is accepting frames. */
            val isRunning: Boolean = false,
            val isPaused: Boolean = false,
            val actualState: TrackingState = TrackingState.STOPPED,
            val desiredTrackingEnabled: Boolean = false,
            val generation: Long = 0L,
            val reason: String? = null,
        )

        // Single companion-held MutableStateFlow so external consumers can read
        // running/paused state without a service binding.
        private val _state = MutableStateFlow(ServiceState())
        val serviceState: StateFlow<ServiceState> = _state.asStateFlow()
        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()
        private val _isPaused = MutableStateFlow(false)
        val isPaused: StateFlow<Boolean> = _isPaused.asStateFlow()

        // Fix (audit #21): lets the accessibility service check "did the USER
        // pause this?" before auto-resuming after an unlock.
        private val _userPaused = MutableStateFlow(false)
        val isUserPaused: StateFlow<Boolean> = _userPaused.asStateFlow()

        private val _thermalStatus = MutableStateFlow(com.aircontrol.tracking.ThermalStatus.NONE)
        val thermalStatus: StateFlow<com.aircontrol.tracking.ThermalStatus> = _thermalStatus.asStateFlow()

        private val stateLock = Any()
        private fun publishState(state: ServiceState) {
            synchronized(stateLock) {
                _state.value = state
                _isRunning.value = state.isRunning
                _isPaused.value = state.isPaused
            }
        }

        fun resetState() {
            _thermalStatus.value = com.aircontrol.tracking.ThermalStatus.NONE
            publishState(ServiceState())
        }

        // Service-instance ownership. Android keeps at most one CameraService
        // instance alive, but the previous instance's asynchronous teardown
        // (tracker close, executor drain) can still be running when the next
        // instance starts. Without these guards that late teardown closed the
        // Hilt-singleton trackers the NEW session had just initialized and
        // published a STOPPED state over the new RUNNING state, which made the
        // analyzer drop every frame ("service is on but nothing works").
        private val instanceCounter = java.util.concurrent.atomic.AtomicLong(0L)
        private val teardownLock = Any()
        @Volatile private var activeInstanceId: Long = 0L
        @Volatile private var pendingTeardown: kotlinx.coroutines.Job? = null
        private const val TEARDOWN_WAIT_MS = 3_000L
        private const val ORIENTATION_HYSTERESIS_DEG = 10
        private const val SEVERE_FPS_CAP = 10
        private const val HYBRID_HAND_INTERVAL_MS = 95L

        /**
         * Selects the best Camera2 AE target FPS range for [desiredFps].
         *
         * Previously, ranges with `upper <= targetMax` were preferred first, which
         * locked devices offering `[15, 15], [15, 30], [30, 30]` down to `[15, 15]`
         * whenever `desiredFps = 24` (halving tracking smoothness and doubling
         * latency). Now we prefer ranges with `upper >= targetMax` (closest upper,
         * then highest lower so AE stays responsive in normal lighting), and let
         * [AdaptiveFpsController] pace software frames down to [desiredFps].
         */
        internal fun selectPreferredFpsRange(
            ranges: Array<android.util.Range<Int>>,
            desiredFps: Int,
        ): android.util.Range<Int>? {
            if (ranges.isEmpty()) return null
            val targetMax = desiredFps.coerceAtLeast(15)
            return ranges
                .filter { it.upper >= targetMax }
                .minWithOrNull(
                    compareBy<android.util.Range<Int>> { it.upper }.thenByDescending { it.lower },
                )
                ?: ranges.maxWithOrNull(
                    compareBy<android.util.Range<Int>> { it.upper }.thenBy { it.lower },
                )
        }

        /**
         * Chooses the analysis resolution based on active trackers.
         * Hand-only mode uses 480x360 (44% fewer pixels to rotate/mirror than 640x480)
         * while still well above MediaPipe's 192x192 palm detector and 224x224 crop.
         * Eye+Hand mode retains 640x480 for crisp iris landmarks.
         */
        internal fun selectAnalysisSize(eyeTrackingEnabled: Boolean): Pair<Int, Int> =
            if (eyeTrackingEnabled) {
                ANALYSIS_WIDTH to ANALYSIS_HEIGHT
            } else {
                HAND_ONLY_ANALYSIS_WIDTH to HAND_ONLY_ANALYSIS_HEIGHT
            }

        /**
         * Computes the effective target FPS, honoring battery saver, eye-tracking cap,
         * and optional [autoFpsMatch] sensor-sync mode.
         */
        internal fun resolveEffectiveFpsTarget(
            userFps: Int,
            autoFpsMatch: Boolean,
            batterySaver: Boolean,
            eyeTrackingEnabled: Boolean,
            negotiatedSensorUpperFps: Int?,
        ): Int {
            val base = if (autoFpsMatch) {
                val sensorFps = negotiatedSensorUpperFps?.takeIf { it >= 15 } ?: 30
                sensorFps.coerceIn(15, if (eyeTrackingEnabled) EYE_MODE_FPS_CAP else 60)
            } else {
                userFps
            }
            return when {
                batterySaver -> minOf(15, base)
                eyeTrackingEnabled -> minOf(EYE_MODE_FPS_CAP, base)
                else -> base
            }
        }
    }

    private var instanceId: Long = 0L

    // Dependencies
    private lateinit var handTracker: HandTracker
    private lateinit var faceTracker: com.aircontrol.tracking.FaceTracker
    private lateinit var settingsRepository: com.aircontrol.data.repository.SettingsRepository

    // Fix B-1: the handler is essential. This scope runs the camera pipeline's
    // collectors for the whole life of the service; an exception that escaped one
    // of them reached the default uncaught handler and killed the process, which
    // is what the user sees as "AirControl closes by itself".
    private val serviceScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + com.aircontrol.util.CrashGuard.handler,
    )
    private val lifecycleMutex = Mutex()

    @Volatile private var analysisExecutor: java.util.concurrent.ExecutorService? = null

    @Volatile private var cameraProvider: ProcessCameraProvider? = null
    @Volatile private var imageAnalysis: ImageAnalysis? = null
    /**
     * False whenever the camera device is released - while the screen is off or while
     * we are thermally paused. The session stays alive (same foreground service, same
     * trackers), only the sensor is given back, which is what turns the system's
     * "camera in use" indicator off and stops the HAL powering the sensor in a pocket.
     */
    @Volatile private var cameraBound = false
    /** CameraX callbacks can race a stop/rebind; this gate makes old analyzer callbacks no-ops. */
    @Volatile private var acceptingFrames = false
    @Volatile private var bindInProgress = false
    @Volatile private var desiredTrackingEnabled = false
    @Volatile private var isDestroyed = false
    @Volatile private var lifecycleGeneration = 0L
    private var cameraRetryJob: Job? = null
    private var faceRebuildJob: Job? = null
    private val nextFrameId = java.util.concurrent.atomic.AtomicLong(0L)

    @Volatile private var userPaused = false
    // Fix (audit #21): pause raised by the system (screen off), revivable.
    @Volatile private var systemPaused = false
    @Volatile private var thermalPaused = false
    @Volatile private var thermalFpsCap: Int? = null
    @Volatile private var lastFrameTimestampMs: Long = 0L
    @Volatile private var lastProcessedFrameMs: Long = 0L
    private val consecutiveConversionFailures = AtomicInteger(0)
    @Volatile private var configuredFps = 24 // match UserPreferences default (fix #55)
    @Volatile private var eyeTrackingEnabled = false
    @Volatile private var eyeOnlyMode = false
    @Volatile private var lastHybridHandSubmitMs: Long = 0L
    @Volatile private var autoFpsMatch = false
    @Volatile private var batterySaverEnabled = false
    @Volatile private var negotiatedSensorUpperFps: Int? = null
    @Volatile private var lastBoundUpperFps: Int = 0
    @Volatile private var cameraRetryAttempt: Int = 0

    private var frameWatchdogJob: Job? = null

    /** Watchdog bookkeeping for a missing/uninitialized hand tracker (Fix A-1b). */
    private var deadTrackerTicks: Int = 0
    private var nextTrackerRetryTick: Int = TRACKER_RETRY_TICKS

    // Fix (audit #3): independent counters for the eye-only rebuild loop.
    private var eyeDeadTicks: Int = 0
    private var nextEyeRetryTick: Int = TRACKER_RETRY_TICKS
    private val pipelineJobs = mutableListOf<Job>()
    private val jobsLock = Any()

    /** Serializes face-tracker init/close across settings toggle, watchdog rebuild, restart, and teardown. */
    private val faceTrackerMutex = Mutex()

    private lateinit var thermalMonitor: com.aircontrol.tracking.ThermalMonitor
    private var thermalMonitoringJob: Job? = null
    private var thermalRecoveryJob: Job? = null
    @Volatile private var postRecoveryFps: Int = 0

    /**
     * P0-2: the pixel buffers the analysers draw into — one reusable bitmap per *in-flight* frame,
     * leased until every channel that was handed the frame reports back, never recycled at the end
     * of the camera callback while MediaPipe is still reading the same pixels on its own thread.
     * Exhausting the pool drops a frame and counts it; it never blocks the camera thread and never
     * queues work behind inference.
     */
    private val frameBitmaps = SlotPool<Bitmap>(
        capacity = FRAME_BUFFER_SLOTS,
        create = {
            Bitmap.createBitmap(
                conversionTargetWidth.coerceAtLeast(1),
                conversionTargetHeight.coerceAtLeast(1),
                Bitmap.Config.ARGB_8888,
            )
        },
        destroy = { bitmap ->
            synchronized(canvasLock) { reusableBitmapCanvases.remove(bitmap) }
            if (!bitmap.isRecycled) bitmap.recycle()
        },
    )

    @Volatile
    private var conversionTargetWidth: Int = 0

    @Volatile
    private var conversionTargetHeight: Int = 0

    private val matrixLock = Any()
    private var cachedRotationDegrees = -1
    private var cachedSrcW = -1
    private var cachedSrcH = -1
    private var cachedTargetW = -1
    private var cachedTargetH = -1
    private var cachedMatrix: android.graphics.Matrix? = null
    private val bitmapPaint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)

    private var restartJob: Job? = null

    private lateinit var adaptiveFpsController: AdaptiveFpsController

    // Perf audit P5: hysteresis/debounce over raw thermal samples — FPS tiers
    // only change on a governor-confirmed transition.
    private val thermalGovernor = com.aircontrol.tracking.ThermalGovernor()

    // Perf audit P9: OS power-save mode caps the analysis FPS. Battery LEVEL
    // is deliberately not an input (see ResourceGovernor).
    private val resourceGovernor = ResourceGovernor()
    private var powerSaveReceiver: BroadcastReceiver? = null

    // Perf audit P6: set once if RGBA_8888 analysis output could not bind on
    // this device; later binds then use the YUV conversion path.
    @Volatile private var rgbaOutputFailed = false

    // Perf audit P9: the mode-configured FPS before the power-save cap.
    @Volatile private var baseConfiguredFps = 24

    private var orientationEventListener: OrientationEventListener? = null
    @Volatile private var lastOrientationRotation: Int = Surface.ROTATION_0
    private var cameraManager: CameraManager? = null
    @Volatile private var targetFrontCameraId: String? = null
    @Volatile private var cachedFpsRanges: Array<android.util.Range<Int>>? = null
    private var isCameraConflictPaused = false

    private fun resolveFrontCameraMetadata() {
        val cm = cameraManager ?: return
        runCatching {
            val frontCamId = cm.cameraIdList.firstOrNull { id ->
                val chars = cm.getCameraCharacteristics(id)
                chars.get(android.hardware.camera2.CameraCharacteristics.LENS_FACING) ==
                    android.hardware.camera2.CameraCharacteristics.LENS_FACING_FRONT
            } ?: return@runCatching
            targetFrontCameraId = frontCamId
            val chars = cm.getCameraCharacteristics(frontCamId)
            cachedFpsRanges = chars.get(
                android.hardware.camera2.CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES,
            )
        }.onFailure {
            Timber.d(it, "Could not resolve front camera metadata")
        }
    }

    private fun isDeviceLockedOrAsleep(): Boolean {
        val km = getSystemService(KEYGUARD_SERVICE) as? android.app.KeyguardManager
        val pm = getSystemService(POWER_SERVICE) as? PowerManager
        return km?.isKeyguardLocked == true || pm?.isInteractive == false
    }

    private val cameraAvailabilityCallback = object : CameraManager.AvailabilityCallback() {
        override fun onCameraUnavailable(cameraId: String) {
            if (isDestroyed) return
            val targetId = targetFrontCameraId
            if (targetId != null && cameraId != targetId) return
            // CameraManager reports the camera as unavailable to *other clients* when
            // this service owns it. Treating that observation as a pause request was
            // the first bad transition in the reported loop: our own unbind made the
            // camera available again, which immediately requested a resume and a new
            // bind. Availability is an input to the lifecycle owner, never a direct
            // start/stop command.
            if (bindInProgress || cameraBound) {
                Timber.d("Camera %s unavailable while owned by this session; ignoring availability edge", cameraId)
                return
            }
            serviceScope.launch {
                lifecycleMutex.withLock {
                    if (isDestroyed || !desiredTrackingEnabled || userPaused || systemPaused || thermalPaused) {
                        return@withLock
                    }
                    if (bindInProgress || cameraBound) return@withLock
                    if (targetFrontCameraId == null) resolveFrontCameraMetadata()
                    val resolvedTarget = targetFrontCameraId
                    if (resolvedTarget != null && cameraId != resolvedTarget) return@withLock
                    val curState = _state.value.actualState
                    if (curState in setOf(
                            TrackingState.STARTING,
                            TrackingState.WAITING_FOR_CAMERA,
                            TrackingState.RUNNING,
                            TrackingState.CAMERA_LOST,
                        )
                    ) {
                        Timber.w("Camera %s temporarily unavailable; waiting without tearing down the service", cameraId)
                        isCameraConflictPaused = true
                        publishState(_state.value.copy(
                            isRunning = false,
                            isPaused = false,
                            actualState = if (curState == TrackingState.RUNNING) {
                                TrackingState.CAMERA_LOST
                            } else TrackingState.WAITING_FOR_CAMERA,
                            reason = "camera-unavailable",
                        ))
                        updateNotification(isPaused = false, isWaiting = true)
                        PerfTelemetry.recordCameraUnavailable(SystemClock.elapsedRealtime())
                    }
                }
            }
        }

        override fun onCameraAvailable(cameraId: String) {
            if (isDestroyed) return
            val targetId = targetFrontCameraId
            if (targetId != null && cameraId != targetId) return
            serviceScope.launch {
                lifecycleMutex.withLock {
                    if (isDestroyed || !desiredTrackingEnabled || !isCameraConflictPaused ||
                        userPaused || systemPaused || thermalPaused || cameraBound
                    ) return@withLock
                    if (targetFrontCameraId == null) resolveFrontCameraMetadata()
                    val resolvedTarget = targetFrontCameraId
                    if (resolvedTarget != null && cameraId != resolvedTarget) return@withLock
                    if (_state.value.actualState !in setOf(TrackingState.WAITING_FOR_CAMERA, TrackingState.CAMERA_LOST)) {
                        return@withLock
                    }
                    // Fix (verified R1): never rebind while the screen is off or
                    // the keyguard is showing. A camera-conflict recovery used to
                    // race the screen-off pause and silently re-enabled the
                    // camera in a pocket/against an ear (privacy + heat + drain).
                    if (isDeviceLockedOrAsleep()) {
                        Timber.i("Camera %s available while locked/screen-off; staying unbound", cameraId)
                        return@withLock
                    }
                    isCameraConflictPaused = false
                    Timber.i("Camera %s available; lifecycle owner will attempt recovery", cameraId)
                    val generation = lifecycleGeneration
                    publishState(_state.value.copy(
                        actualState = TrackingState.STARTING,
                        generation = generation,
                        reason = null,
                    ))
                    if (attemptCameraBindLocked(generation)) {
                        if (isDestroyed || !desiredTrackingEnabled || generation != lifecycleGeneration) return@withLock
                        cameraRetryAttempt = 0
                        isCameraConflictPaused = false
                        acceptingFrames = true
                        // Fix (verified R5): the conflict out-age can easily
                        // exceed the 5 s stall threshold. Without resetting the
                        // bookkeeping, the very next watchdog tick mistook the
                        // recovered pipeline for a stall and pointlessly
                        // rebuilt the whole camera graph (a second "blink").
                        lastFrameTimestampMs = 0L
                        lastProcessedFrameMs = SystemClock.elapsedRealtime()
                        consecutiveConversionFailures.set(0)
                        publishState(_state.value.copy(
                            isRunning = true,
                            isPaused = false,
                            actualState = TrackingState.RUNNING,
                            generation = generation,
                            desiredTrackingEnabled = true,
                            reason = null,
                        ))
                        updateNotification(isPaused = false, isThermal = isThermalThrottled())
                    } else {
                        if (isDestroyed || !desiredTrackingEnabled || generation != lifecycleGeneration) return@withLock
                        isCameraConflictPaused = true
                        publishState(_state.value.copy(
                            actualState = TrackingState.WAITING_FOR_CAMERA,
                            reason = "camera-unavailable",
                        ))
                        updateNotification(isPaused = false, isWaiting = true)
                        scheduleCameraRetryLocked(generation)
                    }
                }
            }
        }
    }

    private fun startOrientationListener() {
        if (orientationEventListener != null) return
        orientationEventListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                val current = lastOrientationRotation
                val rotation = when {
                    orientation in (45 + ORIENTATION_HYSTERESIS_DEG)..(135 - ORIENTATION_HYSTERESIS_DEG) -> Surface.ROTATION_270
                    orientation in (135 + ORIENTATION_HYSTERESIS_DEG)..(225 - ORIENTATION_HYSTERESIS_DEG) -> Surface.ROTATION_180
                    orientation in (225 + ORIENTATION_HYSTERESIS_DEG)..(315 - ORIENTATION_HYSTERESIS_DEG) -> Surface.ROTATION_90
                    orientation >= (315 + ORIENTATION_HYSTERESIS_DEG) || orientation <= (45 - ORIENTATION_HYSTERESIS_DEG) -> Surface.ROTATION_0
                    else -> current
                }
                if (rotation != current) {
                    val autoRotate = runCatching {
                        Settings.System.getInt(contentResolver, Settings.System.ACCELEROMETER_ROTATION, 1) == 1
                    }.getOrDefault(true)
                    val target = if (autoRotate) {
                        rotation
                    } else {
                        val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                        dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: current
                    }
                    if (target != current) {
                        lastOrientationRotation = target
                        imageAnalysis?.targetRotation = target
                    }
                }
            }
        }.also {
            if (it.canDetectOrientation()) it.enable()
        }
    }

    private fun stopOrientationListener() {
        orientationEventListener?.disable()
        orientationEventListener = null
    }

    /** Fix (verified R3): the availability callback is registered once per
     *  service creation, so it must be released on every stop/destroy. It used
     *  to be registered for the process lifetime and never unregistered,
     *  leaking one callback (and its service capture) per start/stop cycle. */
    private fun unregisterCameraAvailability() {
        cameraManager?.let { cm ->
            runCatching { cm.unregisterAvailabilityCallback(cameraAvailabilityCallback) }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instanceId = instanceCounter.incrementAndGet()
        activeInstanceId = instanceId

        StageLog.success(StageLog.Stage.SERVICE_CREATE, STAGE_COMPONENT, "pid=${android.os.Process.myPid()}")
        val app = applicationContext as? com.aircontrol.AirControlApp
        if (app == null) {
            StageLog.failure(
                StageLog.Stage.DI_INIT, STAGE_COMPONENT,
                "applicationContext is ${applicationContext?.javaClass?.name} — not AirControlApp; stopping camera service (accessibility service unaffected)",
            )
            publishState(_state.value.copy(actualState = TrackingState.FAILED, reason = "di-app-class"))
            stopSelf()
            return
        }

        try {
            val entryPoint = com.aircontrol.di.AccessibilityServiceEntryPoint.getFromApplication(app)
            handTracker = entryPoint.handTracker()
            faceTracker = entryPoint.faceTracker()
            settingsRepository = entryPoint.settingsRepository()
            StageLog.success(StageLog.Stage.DI_INIT, STAGE_COMPONENT)
        } catch (e: Exception) {
            StageLog.failure(StageLog.Stage.DI_INIT, STAGE_COMPONENT, "stopping camera service (accessibility service unaffected)", e)
            publishState(_state.value.copy(actualState = TrackingState.FAILED, reason = "di-failed"))
            stopSelf()
            return
        }

        adaptiveFpsController = AdaptiveFpsController(scope = serviceScope, configuredFps = configuredFps)
        thermalMonitor = com.aircontrol.tracking.ThermalMonitor(context = app, scope = serviceScope)
        createNotificationChannel()
        analysisExecutor = Executors.newSingleThreadExecutor { r ->
            Thread({
                runCatching {
                    // URGENT_DISPLAY (-8) starved the UI and system threads on mid-range phones.
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY)
                }
                r.run()
            }, "aircontrol-analysis").apply { isDaemon = true }
        }
        val cm = getSystemService(Context.CAMERA_SERVICE) as? CameraManager
        if (cm != null) {
            cameraManager = cm
            serviceScope.launch(Dispatchers.IO) { resolveFrontCameraMetadata() }
            runCatching { cm.registerAvailabilityCallback(cameraAvailabilityCallback, null) }
        }
        val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation?.let { initialRotation ->
            lastOrientationRotation = initialRotation
        }
        Timber.i("CameraService created (rotation=%d)", lastOrientationRotation)
    }

    @Volatile
    private var isInForeground: Boolean = false

    private fun promoteToForegroundOnMainThread(): Boolean {
        if (isDestroyed) return false
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            publishState(_state.value.copy(
                actualState = TrackingState.FAILED,
                reason = "camera-permission-missing",
            ))
            Timber.e("Camera permission missing; cannot start foreground camera service")
            satisfyAndStopForegroundBeforeExit()
            return false
        }
        return try {
            val notification = buildNotification(
                isPaused = _state.value.isPaused,
                isThermal = isThermalThrottled(),
                isWaiting = !_state.value.isRunning && !_state.value.isPaused,
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            isInForeground = true
            true
        } catch (e: Throwable) {
            isInForeground = false
            publishState(_state.value.copy(actualState = TrackingState.FAILED, reason = "foreground-start-failed"))
            StageLog.failure(StageLog.Stage.CAMERA_INIT_FOREGROUND, STAGE_COMPONENT, "startForeground(FOREGROUND_SERVICE_TYPE_CAMERA) rejected", e)
            satisfyAndStopForegroundBeforeExit()
            false
        }
    }

    private fun satisfyAndStopForegroundBeforeExit() {
        stopForegroundCompat()
        stopSelf()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (isDestroyed) {
            stopSelfForCommand(startId)
            return START_NOT_STICKY
        }

        // Android 12–15 requires startForeground() to complete promptly on the main
        // thread whenever ContextCompat.startForegroundService() is used. Promoting
        // synchronously here before queueing behind lifecycleMutex prevents
        // ForegroundServiceDidNotStartInTimeException when multiple callers request
        // ACTION_START or while tracker/camera init is running.
        if (intent?.action == ACTION_START) {
            if (!promoteToForegroundOnMainThread()) {
                return START_NOT_STICKY
            }
        }

        serviceScope.launch {
            lifecycleMutex.withLock {
                when (intent?.action) {
                    ACTION_STOP_AND_DISABLE -> {
                        desiredTrackingEnabled = false
                        lifecycleGeneration++
                        stopTrackingLocked(clearDesired = true, commandStartId = startId, deferStopSelf = true)
                        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                            runCatching {
                                if (::settingsRepository.isInitialized) settingsRepository.updateGesturesEnabled(false)
                            }.onFailure { Timber.e(it, "Could not persist gesturesEnabled=false on stop") }
                        }
                        stopSelfForCommand(startId)
                        return@launch
                    }
                    ACTION_STOP -> {
                        desiredTrackingEnabled = false
                        lifecycleGeneration++
                        stopTrackingLocked(clearDesired = true, commandStartId = startId)
                        return@launch
                    }
                    ACTION_PAUSE -> {
                        if (isDestroyed) return@withLock
                        desiredTrackingEnabled = true
                        pauseTrackingLocked(userInitiated = true)
                    }
                    ACTION_SYSTEM_PAUSE -> {
                        if (isDestroyed) return@withLock
                        desiredTrackingEnabled = true
                        pauseTrackingLocked(userInitiated = false)
                    }
                    ACTION_RESUME -> {
                        if (isDestroyed) return@withLock
                        desiredTrackingEnabled = true
                        resumeTrackingLocked()
                    }
                    ACTION_START -> {
                        if (isDestroyed) return@withLock
                        if (!desiredTrackingEnabled || _state.value.actualState == TrackingState.STOPPED) {
                            desiredTrackingEnabled = true
                            lifecycleGeneration++
                        }
                        startTrackingLocked()
                    }
                    else -> {
                        Timber.d("Null/unknown intent; not auto-starting camera (fix #14).")
                    }
                }
            }
        }
        // Fix #14: START_NOT_STICKY so a killed service does not restart with null intent.
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return null
    }

    override fun onDestroy() {
        // Invalidate the generation before any platform teardown. Queued analyzer
        // callbacks and late MediaPipe results can then only close their own
        // resources; they cannot publish into the next session.
        isDestroyed = true
        acceptingFrames = false
        desiredTrackingEnabled = false
        isInForeground = false
        lifecycleGeneration++
        val ownsSharedState = activeInstanceId == instanceId
        if (ownsSharedState) {
            publishState(ServiceState(
                isRunning = false,
                isPaused = false,
                actualState = TrackingState.STOPPING,
                desiredTrackingEnabled = false,
                generation = lifecycleGeneration,
                reason = "service-destroyed",
            ))
        }
        synchronized(jobsLock) {
            pipelineJobs.forEach { it.cancel() }
            pipelineJobs.clear()
        }
        frameWatchdogJob?.cancel(); frameWatchdogJob = null
        cameraRetryJob?.cancel(); cameraRetryJob = null
        faceRebuildJob?.cancel(); faceRebuildJob = null
        restartJob?.cancel(); restartJob = null
        thermalRecoveryJob?.cancel(); thermalRecoveryJob = null
        stopThermalMonitoring()
        runCatching { unregisterPowerSaveReceiver() }
        stopOrientationListener()
        unregisterCameraAvailability() // Fix (verified R3)
        runCatching {
            // onDestroy is on the main thread for LifecycleService, so this
            // closes the CameraX ownership edge synchronously before the service
            // reports STOPPED to a debug handoff.
            imageAnalysis?.clearAnalyzer()
            cameraProvider?.unbindAll()
        }.onFailure { Timber.e(it, "CameraService destroy unbind failed") }
        cameraBound = false
        imageAnalysis = null
        cameraProvider = null
        PerfTelemetry.recordCameraLifecycle("service-destroyed", SystemClock.elapsedRealtime())

        val executor = analysisExecutor
        analysisExecutor = null
        val destroyedInstanceId = instanceId
        synchronized(teardownLock) {
            val previousTeardown = pendingTeardown
            val newTeardown = serviceScope.launch(Dispatchers.IO) {
                previousTeardown?.let { prev ->
                    if (!prev.isCompleted) {
                        withTimeoutOrNull(TEARDOWN_WAIT_MS) { prev.join() }
                    }
                }
                if (activeInstanceId == destroyedInstanceId) {
                    if (::handTracker.isInitialized) {
                        runCatching { handTracker.close() }.onFailure { Timber.e(it, "hand tracker close on destroy failed") }
                    }
                    if (::faceTracker.isInitialized) {
                        faceTrackerMutex.withLock {
                            runCatching { faceTracker.close() }.onFailure { Timber.e(it, "face tracker close on destroy failed") }
                        }
                    }
                }
                executor?.shutdown()
                try {
                    if (executor != null && !executor.awaitTermination(2, TimeUnit.SECONDS)) executor.shutdownNow()
                } catch (_: InterruptedException) {
                    executor?.shutdownNow()
                }
                // SlotPool drains only free buffers and retires busy ones; the graph
                // closes above release any outstanding lease first.
                frameBitmaps.drain()
                synchronized(matrixLock) {
                    cachedMatrix = null
                    cachedRotationDegrees = -1
                    cachedSrcW = -1
                    cachedSrcH = -1
                    cachedTargetW = -1
                    cachedTargetH = -1
                }
                // Only the newest instance may publish into the shared state flow.
                if (activeInstanceId == destroyedInstanceId) {
                    _thermalStatus.value = com.aircontrol.tracking.ThermalStatus.NONE
                    publishState(ServiceState())
                }
                serviceScope.cancel()
            }
            pendingTeardown = newTeardown
        }
        Timber.i("CameraService destroyed")
        super.onDestroy()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Android trim constants are not globally monotonic (UI_HIDDEN=20 > RUNNING_CRITICAL=15).
        // Never drain the active 6 MB bitmap pool just because the user switched to another app
        // to actually use air gestures.
        val shouldDrain = when (level) {
            ResourceGovernor.TRIM_UI_HIDDEN,
            ResourceGovernor.TRIM_RUNNING_MODERATE,
            ResourceGovernor.TRIM_RUNNING_LOW -> false
            ResourceGovernor.TRIM_RUNNING_CRITICAL,
            ResourceGovernor.TRIM_BACKGROUND_MODERATE,
            ResourceGovernor.TRIM_BACKGROUND_COMPLETE -> true
            else -> resourceGovernor.classifyTrim(level) == ResourceGovernor.MemoryLevel.CRITICAL
        }
        if (shouldDrain && !isDestroyed) {
            Timber.w("CameraService onTrimMemory (level=%d) — draining intermediate frame pool", level)
            serviceScope.launch(Dispatchers.IO) {
                frameBitmaps.drain()
            }
        }
    }

    // ------------------- start/stop/pause/resume -------------------

    private suspend fun startTrackingLocked() {
        if (isDestroyed || !desiredTrackingEnabled) return
        val current = _state.value.actualState
        if (current == TrackingState.RUNNING || current == TrackingState.STARTING ||
            current == TrackingState.WAITING_FOR_CAMERA || current == TrackingState.CAMERA_LOST
        ) return

        val generation = lifecycleGeneration
        publishState(_state.value.copy(
            isRunning = false,
            isPaused = false,
            actualState = TrackingState.STARTING,
            desiredTrackingEnabled = true,
            generation = generation,
            reason = null,
        ))

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            publishState(_state.value.copy(
                actualState = TrackingState.FAILED,
                reason = "camera-permission-missing",
            ))
            Timber.e("Camera permission missing; tracking remains requested but is not active")
            return
        }
        if (thermalPaused) {
            publishState(_state.value.copy(
                isRunning = false,
                isPaused = true,
                actualState = TrackingState.PAUSED,
                desiredTrackingEnabled = true,
                generation = generation,
                reason = "thermal-critical",
            ))
            updateNotification(isPaused = true, isThermal = true)
            Timber.i("Thermal pause active — waiting for cooldown before starting camera")
            return
        }
        if (isDeviceLockedOrAsleep()) {
            publishState(_state.value.copy(
                actualState = TrackingState.WAITING_FOR_CAMERA,
                reason = "device-locked",
            ))
            updateNotification(isPaused = false, isWaiting = true)
            Timber.i("Keyguard locked or screen off — waiting without starting the camera")
            return
        }
        if (!::handTracker.isInitialized || !::settingsRepository.isInitialized) {
            publishState(_state.value.copy(actualState = TrackingState.FAILED, reason = "dependencies-not-ready"))
            Timber.e("Tracking dependencies are not initialized")
            return
        }

        if (!isInForeground) {
            val promoted = withContext(Dispatchers.Main.immediate) {
                promoteToForegroundOnMainThread()
            }
            if (!promoted) return
        }
        StageLog.success(StageLog.Stage.CAMERA_INIT_FOREGROUND, STAGE_COMPONENT, "generation=$generation")

        acceptingFrames = false
        awaitPreviousInstanceTeardown()
        if (isDestroyed || !desiredTrackingEnabled || generation != lifecycleGeneration) return

        // Pre-seed mode, GPU delegate, and FPS prefs before initializing MediaPipe or binding the
        // camera so cold start avoids double CPU->GPU reloads and picks the right stream in one bind.
        val initialPrefs = runCatching {
            kotlinx.coroutines.withTimeoutOrNull(400L) { settingsRepository.userPreferences.first() }
        }.getOrNull()
        if (initialPrefs != null) {
            handTracker.setGpuAccelerationEnabled(initialPrefs.gpuAccelerationEnabled)
            if (::faceTracker.isInitialized) {
                faceTracker.setGpuAccelerationEnabled(initialPrefs.gpuAccelerationEnabled)
            }
            autoFpsMatch = initialPrefs.autoFpsMatch
            batterySaverEnabled = initialPrefs.batterySaver
            eyeTrackingEnabled = initialPrefs.eyeTrackingEnabled
            eyeOnlyMode = initialPrefs.eyeTrackingEnabled && (initialPrefs.blinkClickEnabled || initialPrefs.dwellEnabled)
            baseConfiguredFps = resolveEffectiveFpsTarget(
                userFps = initialPrefs.analysisFps,
                autoFpsMatch = initialPrefs.autoFpsMatch,
                batterySaver = initialPrefs.batterySaver,
                eyeTrackingEnabled = initialPrefs.eyeTrackingEnabled,
                negotiatedSensorUpperFps = negotiatedSensorUpperFps,
            )
            applyConfiguredFps()
        }

        withContext(Dispatchers.Default) { handTracker.initialize() }
        if (isDestroyed || !desiredTrackingEnabled || generation != lifecycleGeneration) return
        if (!handTracker.isInitialized()) {
            StageLog.failure(StageLog.Stage.HAND_TRACKER_INIT, STAGE_COMPONENT, "handTracker.isInitialized()=false after initialize(); session FAILED, retry scheduled")
            publishState(_state.value.copy(actualState = TrackingState.FAILED, reason = "hand-tracker-not-ready"))
            scheduleCameraRetryLocked(generation)
            updateNotification(isPaused = false, isWaiting = true)
            ensureWatchdogAndMonitoring()
            registerPowerSaveReceiver()
            return
        }

        if (initialPrefs != null && eyeTrackingEnabled && ::faceTracker.isInitialized && !faceTracker.isInitialized()) {
            faceTrackerMutex.withLock {
                if (!isDestroyed && desiredTrackingEnabled && !faceTracker.isInitialized()) {
                    runCatching { withContext(Dispatchers.Default) { faceTracker.initialize() } }
                        .onFailure { Timber.e(it, "Initial face tracker init failed") }
                }
            }
        }

        // These collectors are session-owned and are installed exactly once. A
        // duplicate START therefore cannot create duplicate consumers/watchdogs.
        synchronized(jobsLock) {
            if (pipelineJobs.isEmpty()) {
                installPipelineCollectors()
            }
        }

        if (!attemptCameraBindLocked(generation)) {
            if (isDestroyed || !desiredTrackingEnabled || generation != lifecycleGeneration) return
            StageLog.failure(
                StageLog.Stage.CAMERA_INIT_BIND, STAGE_COMPONENT,
                "bind refused: lockedOrAsleep=${isDeviceLockedOrAsleep()} — WAITING_FOR_CAMERA, retry scheduled",
            )
            isCameraConflictPaused = true
            publishState(_state.value.copy(
                isRunning = false,
                isPaused = false,
                actualState = TrackingState.WAITING_FOR_CAMERA,
                desiredTrackingEnabled = true,
                generation = generation,
                reason = "camera-unavailable",
            ))
            scheduleCameraRetryLocked(generation)
            updateNotification(isPaused = false, isWaiting = true)
            ensureWatchdogAndMonitoring()
            registerPowerSaveReceiver()
            return
        }

        if (isDestroyed || !desiredTrackingEnabled || generation != lifecycleGeneration) return
        cameraRetryAttempt = 0
        isCameraConflictPaused = false
        acceptingFrames = true
        userPaused = false
        systemPaused = false
        _userPaused.value = false
        lastFrameTimestampMs = 0L
        lastHybridHandSubmitMs = 0L
        lastProcessedFrameMs = SystemClock.elapsedRealtime()
        consecutiveConversionFailures.set(0)
        publishState(_state.value.copy(
            isRunning = true,
            isPaused = false,
            actualState = TrackingState.RUNNING,
            desiredTrackingEnabled = true,
            generation = generation,
            reason = null,
        ))
        updateNotification(isPaused = false, isThermal = isThermalThrottled())
        StageLog.success(StageLog.Stage.CAMERA_INIT_RUNNING, STAGE_COMPONENT, "generation=$generation fps=$configuredFps eye=$eyeTrackingEnabled")
        Timber.i("Tracking reached RUNNING (generation=%d)", generation)
        PerfTelemetry.recordCameraLifecycle("started", SystemClock.elapsedRealtime())
        ensureWatchdogAndMonitoring()
        registerPowerSaveReceiver()
    }

    /**
     * Waits (bounded) for a previous service instance to finish closing the shared
     * trackers, so its teardown cannot close the trackers this session initializes.
     */
    private suspend fun awaitPreviousInstanceTeardown() {
        val teardown = synchronized(teardownLock) { pendingTeardown } ?: return
        if (teardown.isCompleted) {
            synchronized(teardownLock) {
                if (pendingTeardown === teardown) pendingTeardown = null
            }
            return
        }
        StageLog.success(StageLog.Stage.CAMERA_INIT_FOREGROUND, STAGE_COMPONENT, "waiting for previous instance teardown")
        withTimeoutOrNull(TEARDOWN_WAIT_MS) { teardown.join() }
        synchronized(teardownLock) {
            if (pendingTeardown === teardown && teardown.isCompleted) pendingTeardown = null
        }
    }

    /** Installs all long-lived service collectors. */
    private fun installPipelineCollectors() {
        pipelineJobs.add(serviceScope.launchGuarded("camera settings", restart = true) {
            settingsRepository.userPreferences.collectGuarded("camera settings") { prefs ->
                if (isDestroyed) return@collectGuarded
                if (::handTracker.isInitialized) handTracker.setGpuAccelerationEnabled(prefs.gpuAccelerationEnabled)
                if (::faceTracker.isInitialized) faceTracker.setGpuAccelerationEnabled(prefs.gpuAccelerationEnabled)
                val prevAuto = autoFpsMatch
                val prevBatterySaver = batterySaverEnabled
                val prevEye = eyeTrackingEnabled
                val prevEyeOnly = eyeOnlyMode
                autoFpsMatch = prefs.autoFpsMatch
                batterySaverEnabled = prefs.batterySaver
                baseConfiguredFps = resolveEffectiveFpsTarget(
                    userFps = prefs.analysisFps,
                    autoFpsMatch = prefs.autoFpsMatch,
                    batterySaver = prefs.batterySaver,
                    eyeTrackingEnabled = prefs.eyeTrackingEnabled,
                    negotiatedSensorUpperFps = negotiatedSensorUpperFps,
                )
                applyConfiguredFps()
                eyeOnlyMode = prefs.eyeTrackingEnabled && (prefs.blinkClickEnabled || prefs.dwellEnabled)
                if (eyeOnlyMode && !prevEyeOnly && ::adaptiveFpsController.isInitialized) {
                    adaptiveFpsController.onHandLost(SystemClock.elapsedRealtime())
                }
                val eyeChanged = prevEye != prefs.eyeTrackingEnabled
                if (eyeChanged) {
                    eyeTrackingEnabled = prefs.eyeTrackingEnabled
                    if (::faceTracker.isInitialized) {
                        faceTrackerMutex.withLock {
                            if (isDestroyed || !desiredTrackingEnabled) return@withLock
                            if (eyeTrackingEnabled && !faceTracker.isInitialized()) {
                                runCatching { withContext(Dispatchers.Default) { faceTracker.initialize() } }
                                    .onFailure { Timber.e(it, "Face tracker init failed; eye mode stays off") }
                            } else if (!eyeTrackingEnabled && faceTracker.isInitialized()) {
                                runCatching { withContext(Dispatchers.Default) { faceTracker.close() } }
                                    .onFailure { Timber.e(it, "Face tracker close failed") }
                                if (::adaptiveFpsController.isInitialized) {
                                    adaptiveFpsController.onFaceLost(SystemClock.elapsedRealtime())
                                }
                            }
                        }
                    }
                }
                val targetRangeUpper = cachedFpsRanges
                    ?.let {
                        selectPreferredFpsRange(
                            it,
                            if (prefs.autoFpsMatch && !prefs.eyeTrackingEnabled && !prefs.batterySaver) 60 else baseConfiguredFps,
                        )?.upper
                    }
                    ?: lastBoundUpperFps
                val fpsRangeChanged = lastBoundUpperFps > 0 && targetRangeUpper != lastBoundUpperFps &&
                    (baseConfiguredFps > lastBoundUpperFps || prefs.autoFpsMatch != prevAuto ||
                        baseConfiguredFps < lastBoundUpperFps || prefs.batterySaver != prevBatterySaver)
                if ((eyeChanged || fpsRangeChanged) && cameraBound && desiredTrackingEnabled && !isDestroyed) {
                    serviceScope.launch {
                        lifecycleMutex.withLock {
                            if (!isDestroyed && desiredTrackingEnabled && cameraBound && !userPaused && !systemPaused && !thermalPaused) {
                                val gen = ++lifecycleGeneration
                                if (attemptCameraBindLocked(gen)) {
                                    if (isDestroyed || !desiredTrackingEnabled || gen != lifecycleGeneration) return@withLock
                                    cameraRetryAttempt = 0
                                    acceptingFrames = true
                                    lastFrameTimestampMs = 0L
                                    lastProcessedFrameMs = SystemClock.elapsedRealtime()
                                    consecutiveConversionFailures.set(0)
                                    publishState(_state.value.copy(
                                        isRunning = true,
                                        isPaused = false,
                                        actualState = TrackingState.RUNNING,
                                        desiredTrackingEnabled = true,
                                        generation = gen,
                                        reason = null,
                                    ))
                                    updateNotification(isPaused = false, isThermal = isThermalThrottled())
                                } else if (!isDestroyed && desiredTrackingEnabled && gen == lifecycleGeneration) {
                                    publishState(_state.value.copy(
                                        isRunning = false,
                                        isPaused = false,
                                        actualState = TrackingState.WAITING_FOR_CAMERA,
                                        desiredTrackingEnabled = true,
                                        generation = gen,
                                        reason = "camera-rebind-failed",
                                    ))
                                    isCameraConflictPaused = true
                                    scheduleCameraRetryLocked(gen)
                                    updateNotification(isPaused = false, isWaiting = true)
                                }
                            }
                        }
                    }
                }
            }
        })
        pipelineJobs.add(serviceScope.launchGuarded("hand fps", restart = true) {
            handTracker.handFrames.collectGuarded("hand fps") { frame ->
                if (!::adaptiveFpsController.isInitialized) return@collectGuarded
                if (frame.isDetected) adaptiveFpsController.onHandDetected(frame.timestampMs)
                else adaptiveFpsController.onHandLost(frame.timestampMs)
            }
        })
        pipelineJobs.add(serviceScope.launchGuarded("face fps", restart = true) {
            faceTracker.gazeObservations.collectGuarded("face fps") { obs ->
                if (!::adaptiveFpsController.isInitialized) return@collectGuarded
                if (obs.faceDetected) adaptiveFpsController.onFaceDetected(obs.timestampMs)
                else adaptiveFpsController.onFaceLost(obs.timestampMs)
            }
        })
    }

    private fun ensureWatchdogAndMonitoring() {
        if (isDestroyed) return
        if (frameWatchdogJob?.isActive != true) startFrameWatchdog()
        if (::thermalMonitor.isInitialized && thermalMonitoringJob?.isActive != true) startThermalMonitoring()
    }

    private suspend fun attemptCameraBindLocked(generation: Long): Boolean {
        if (isDestroyed || !desiredTrackingEnabled || generation != lifecycleGeneration) return false
        // Fix (verified R1): defense in depth — no bind while locked/asleep,
        // regardless of which recovery path requests it.
        if (isDeviceLockedOrAsleep()) return false
        bindInProgress = true
        return try {
            val ok = bindAnalysisUseCase(generation)
            if (ok) PerfTelemetry.recordCameraLifecycle("bound", SystemClock.elapsedRealtime())
            ok
        } finally {
            bindInProgress = false
        }
    }

    private fun scheduleCameraRetryLocked(generation: Long) {
        if (isDestroyed || !desiredTrackingEnabled || generation != lifecycleGeneration) return
        if (userPaused || systemPaused || thermalPaused) return
        if (cameraRetryJob?.isActive == true) return
        val attempt = cameraRetryAttempt.coerceIn(0, 4)
        val backoffMs = (CAMERA_RETRY_BASE_MS * (1L shl attempt)).coerceAtMost(30_000L)
        cameraRetryAttempt = (attempt + 1).coerceAtMost(4)
        cameraRetryJob = serviceScope.launch {
            delay(backoffMs)
            lifecycleMutex.withLock {
                if (isDestroyed || !desiredTrackingEnabled || generation != lifecycleGeneration) return@withLock
                if (userPaused || systemPaused || thermalPaused) return@withLock
                // Fix (verified R2): a FAILED session (e.g. tracker init failed
                // under low RAM just after boot) used to be a permanent dead
                // end — the scheduled retry only acted on WAITING/CAMERA_LOST/
                // STARTING and the watchdog skips non-RUNNING states, so the UI
                // showed "waiting" forever until a manual toggle. FAILED now
                // re-enters the full (re)start path, which re-initializes the
                // trackers before binding the camera.
                if (_state.value.actualState == TrackingState.FAILED) {
                    startTrackingLocked()
                } else if (_state.value.actualState in setOf(
                        TrackingState.WAITING_FOR_CAMERA,
                        TrackingState.CAMERA_LOST,
                        TrackingState.STARTING,
                    )
                ) {
                    if (isDeviceLockedOrAsleep()) {
                        cameraRetryJob = null
                        scheduleCameraRetryLocked(generation)
                        return@withLock
                    }
                    attemptCameraBindLocked(generation)
                    if (isDestroyed || !desiredTrackingEnabled || generation != lifecycleGeneration) return@withLock
                    if (cameraBound) {
                        cameraRetryAttempt = 0
                        isCameraConflictPaused = false
                        acceptingFrames = true
                        lastFrameTimestampMs = 0L
                        lastProcessedFrameMs = SystemClock.elapsedRealtime()
                        consecutiveConversionFailures.set(0)
                        publishState(_state.value.copy(
                            isRunning = true,
                            isPaused = false,
                            actualState = TrackingState.RUNNING,
                            desiredTrackingEnabled = true,
                            generation = generation,
                            reason = null,
                        ))
                        updateNotification(isPaused = false, isThermal = isThermalThrottled())
                    } else {
                        publishState(_state.value.copy(actualState = TrackingState.WAITING_FOR_CAMERA, reason = "camera-unavailable"))
                        cameraRetryJob = null
                        scheduleCameraRetryLocked(generation)
                    }
                }
            }
        }
    }

    /**
     * Binds (or re-binds) the front camera analysis use case to this service's lifecycle.
     *
     * One place for start, restart-after-stall and resume-from-pause, so a pause that released
     * the camera comes back exactly the way a cold start does - including the analyzer, which
     * is what a resumed session was missing when the binding code lived only in the start path.
     */
    private suspend fun bindAnalysisUseCase(expectedGeneration: Long): Boolean {
        if (isDestroyed || !desiredTrackingEnabled || expectedGeneration != lifecycleGeneration) return false
        val executor = analysisExecutor
        if (executor == null) {
            Timber.e("Analysis executor is gone; cannot bind the camera")
            return false
        }
        return try {
            val provider = cameraProvider
                ?: withContext(Dispatchers.IO) {
                    ProcessCameraProvider.getInstance(this@CameraService)
                        .get(5_000L, TimeUnit.MILLISECONDS)
                }
            if (isDestroyed || !desiredTrackingEnabled || expectedGeneration != lifecycleGeneration) {
                return false
            }
            if (cachedFpsRanges == null || targetFrontCameraId == null) {
                withContext(Dispatchers.IO) { resolveFrontCameraMetadata() }
            }
            cameraProvider = provider
            var bound = false
            withContext(Dispatchers.Main.immediate) {
                if (isDestroyed || !desiredTrackingEnabled || expectedGeneration != lifecycleGeneration) {
                    return@withContext
                }
                val cameraSelector = CameraSelector.Builder()
                    .requireLensFacing(CameraSelector.LENS_FACING_FRONT).build()
                // Perf audit P6: RGBA_8888 analysis output lets
                // ImageProxy.toBitmap() wrap the existing frame buffer instead
                // of allocating a fresh 640×480 ARGB bitmap (~1.2 MB large
                // object) per analyzed frame — the young-GC LOS churn proven
                // in the 2026-09-07 logcat. If this device cannot bind the
                // RGBA stream, fall back to YUV once and remember it.
                val analysis = buildAnalysisUseCase(executor, rgbaOutput = !rgbaOutputFailed)
                try {
                    provider.unbindAll()
                    provider.bindToLifecycle(this@CameraService, cameraSelector, analysis)
                    imageAnalysis = analysis
                } catch (rgbaError: Exception) {
                    if (rgbaOutputFailed) throw rgbaError
                    Timber.w(rgbaError, "RGBA analysis output failed to bind; falling back to YUV")
                    rgbaOutputFailed = true
                    val fallback = buildAnalysisUseCase(executor, rgbaOutput = false)
                    try {
                        provider.unbindAll()
                        provider.bindToLifecycle(this@CameraService, cameraSelector, fallback)
                        imageAnalysis = fallback
                    } catch (fallbackError: Exception) {
                        // A generic bind failure (camera in use, HAL hiccup) also breaks YUV;
                        // don't permanently downgrade future sessions away from zero-copy RGBA.
                        rgbaOutputFailed = false
                        throw fallbackError
                    }
                }
                if (isDestroyed || !desiredTrackingEnabled || expectedGeneration != lifecycleGeneration) {
                    runCatching { imageAnalysis?.clearAnalyzer() }
                    runCatching { provider.unbindAll() }
                    imageAnalysis = null
                    cameraBound = false
                    stopOrientationListener()
                    return@withContext
                }
                cameraBound = true
                startOrientationListener()
                bound = true
            }
            bound
        } catch (e: Exception) {
            cameraBound = false
            acceptingFrames = false
            PerfTelemetry.recordCameraLifecycle("bind-failed", SystemClock.elapsedRealtime())
            Timber.e(e, "Failed to bind the analysis use case")
            false
        }
    }

    private val canvasLock = Any()
    private val reusableBitmapCanvases = java.util.WeakHashMap<Bitmap, android.graphics.Canvas>(FRAME_BUFFER_SLOTS)

    @androidx.annotation.OptIn(androidx.camera.camera2.interop.ExperimentalCamera2Interop::class)
    private fun buildAnalysisUseCase(
        executor: java.util.concurrent.ExecutorService,
        rgbaOutput: Boolean,
    ): ImageAnalysis {
        val (targetW, targetH) = selectAnalysisSize(eyeTrackingEnabled)
        val resolutionSelector = ResolutionSelector.Builder()
            .setResolutionStrategy(
                ResolutionStrategy(
                    android.util.Size(targetW, targetH),
                    if (eyeTrackingEnabled) {
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                    } else {
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                    },
                )
            ).build()
        val builder = ImageAnalysis.Builder()
            .setResolutionSelector(resolutionSelector)
            .setTargetRotation(lastOrientationRotation)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .apply {
                if (rgbaOutput) setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            }
        val rangeTargetFps = if (autoFpsMatch && !eyeTrackingEnabled && !batterySaverEnabled) {
            60
        } else {
            baseConfiguredFps
        }
        applySupportedFpsRange(builder, rangeTargetFps)
        return builder.build()
            .also { img ->
                img.setAnalyzer(executor) { imageProxy -> processImageFrame(imageProxy) }
            }
    }

    @androidx.annotation.OptIn(androidx.camera.camera2.interop.ExperimentalCamera2Interop::class)
    private fun applySupportedFpsRange(builder: ImageAnalysis.Builder, desiredFps: Int) {
        runCatching {
            val ranges = cachedFpsRanges ?: return
            val selected = selectPreferredFpsRange(ranges, desiredFps) ?: return
            negotiatedSensorUpperFps = selected.upper
            lastBoundUpperFps = selected.upper
            androidx.camera.camera2.interop.Camera2Interop.Extender(builder).setCaptureRequestOption(
                android.hardware.camera2.CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE,
                selected,
            )
            Timber.d("Negotiated camera AE target FPS range: %s (desired=%d)", selected, desiredFps)
        }.onFailure {
            Timber.d(it, "Could not negotiate explicit Camera2 FPS range; using CameraX default")
        }
    }

    private suspend fun stopTrackingLocked(
        clearDesired: Boolean = false,
        commandStartId: Int? = null,
        deferStopSelf: Boolean = false,
    ) {
        val jobsEmpty = synchronized(jobsLock) { pipelineJobs.isEmpty() }
        val wasStopped = _state.value.actualState == TrackingState.STOPPED &&
            !cameraBound && jobsEmpty
        if (wasStopped) {
            publishState(_state.value.copy(
                isRunning = false,
                isPaused = false,
                actualState = TrackingState.STOPPED,
                desiredTrackingEnabled = if (clearDesired) false else desiredTrackingEnabled,
                generation = lifecycleGeneration,
            ))
            stopForegroundCompat()
            if (!deferStopSelf) stopSelfForCommand(commandStartId)
            return
        }

        acceptingFrames = false
        cameraRetryJob?.cancel(); cameraRetryJob = null
        faceRebuildJob?.cancel(); faceRebuildJob = null
        restartJob?.cancel(); restartJob = null
        frameWatchdogJob?.cancel(); frameWatchdogJob = null
        thermalRecoveryJob?.cancel(); thermalRecoveryJob = null
        isCameraConflictPaused = false
        publishState(_state.value.copy(
            isRunning = false,
            isPaused = false,
            actualState = TrackingState.STOPPING,
            desiredTrackingEnabled = if (clearDesired) false else desiredTrackingEnabled,
            generation = lifecycleGeneration,
        ))

        // Stop accepting callbacks before touching CameraX. The analyzer can
        // already have a queued ImageProxy; its first line is the generation/state
        // gate and it will close that proxy without touching a bitmap.
        synchronized(jobsLock) {
            pipelineJobs.forEach { it.cancel() }
            pipelineJobs.clear()
        }
        stopThermalMonitoring()
        unregisterPowerSaveReceiver()
        stopOrientationListener()
        runCatching {
            withContext(Dispatchers.Main.immediate) {
                imageAnalysis?.clearAnalyzer()
                cameraProvider?.unbindAll()
            }
        }.onFailure { Timber.e(it, "camera close failed") }
        cameraProvider = null
        imageAnalysis = null
        cameraBound = false

        // A stop is a resource boundary. Close both async graphs before
        // retiring pixel leases; otherwise a debug handoff or a rapid
        // start→stop→start can leave the old callback holding a bitmap.
        withContext(Dispatchers.Default) {
            if (::handTracker.isInitialized) {
                runCatching { handTracker.close() }.onFailure { Timber.e(it, "hand tracker close failed") }
            }
            if (::faceTracker.isInitialized) {
                faceTrackerMutex.withLock {
                    runCatching { faceTracker.close() }.onFailure { Timber.e(it, "face tracker close failed") }
                }
            }
        }
        // Busy buffers are retired, not recycled. Tracker.close() above releases
        // any outstanding leases; a late callback can only release a retired slot.
        frameBitmaps.drain()
        synchronized(matrixLock) {
            cachedMatrix = null
            cachedRotationDegrees = -1
            cachedSrcW = -1
            cachedSrcH = -1
            cachedTargetW = -1
            cachedTargetH = -1
        }
        if (::adaptiveFpsController.isInitialized) adaptiveFpsController.reset()
        deadTrackerTicks = 0
        nextTrackerRetryTick = TRACKER_RETRY_TICKS
        eyeDeadTicks = 0
        nextEyeRetryTick = TRACKER_RETRY_TICKS
        consecutiveConversionFailures.set(0)
        cameraRetryAttempt = 0
        desiredTrackingEnabled = if (clearDesired) false else desiredTrackingEnabled
        userPaused = false
        systemPaused = false
        _userPaused.value = false
        thermalPaused = false
        thermalFpsCap = null
        postRecoveryFps = 0
        _thermalStatus.value = com.aircontrol.tracking.ThermalStatus.NONE
        publishState(ServiceState(
            isRunning = false,
            isPaused = false,
            actualState = TrackingState.STOPPED,
            desiredTrackingEnabled = desiredTrackingEnabled,
            generation = lifecycleGeneration,
        ))
        PerfTelemetry.onTrackingPaused()
        PerfTelemetry.recordCameraLifecycle("stopped", SystemClock.elapsedRealtime())
        stopForegroundCompat()
        if (!deferStopSelf) stopSelfForCommand(commandStartId)
        Timber.i("Tracking stopped (desired=%s)", desiredTrackingEnabled)
    }

    /**
     * Stops the service only if no newer start command arrived after the stop
     * command. A plain stopSelf() also destroyed a START that was queued behind
     * the STOP (rapid Stop → Start, Quick Settings tile, activity auto-resume).
     */
    private fun stopSelfForCommand(commandStartId: Int?) {
        if (commandStartId == null) {
            stopSelf()
        } else if (!stopSelfResult(commandStartId)) {
            Timber.i("Newer start command pending; keeping CameraService alive")
        }
    }

    private fun stopForegroundCompat() {
        isInForeground = false
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) stopForeground(STOP_FOREGROUND_REMOVE)
            else @Suppress("DEPRECATION") stopForeground(true)
        }
    }

    private suspend fun pauseTrackingLocked(userInitiated: Boolean = true) {
        if (_state.value.actualState !in setOf(
                TrackingState.RUNNING,
                TrackingState.STARTING,
                TrackingState.WAITING_FOR_CAMERA,
                TrackingState.CAMERA_LOST,
            )
        ) return
        if (userInitiated) userPaused = true else systemPaused = true
        _userPaused.value = userPaused
        isCameraConflictPaused = false
        cameraRetryJob?.cancel(); cameraRetryJob = null
        acceptingFrames = false
        publishState(_state.value.copy(
            isRunning = false,
            isPaused = true,
            actualState = TrackingState.PAUSING,
            desiredTrackingEnabled = true,
            reason = if (userInitiated) "user-paused" else if (thermalPaused) "thermal-critical" else "screen-off",
        ))
        withContext(Dispatchers.Main.immediate) {
            imageAnalysis?.clearAnalyzer()
            runCatching { cameraProvider?.unbindAll() }
                .onFailure { Timber.e(it, "unbindAll on pause failed") }
            cameraBound = false
            // Fix (verified R8): the service deliberately stays alive while the
            // screen is off; the orientation listener must not keep the
            // accelerometer waking the CPU all night in a pocket. It is
            // re-enabled on rebind (bindAnalysisUseCase).
            stopOrientationListener()
        }
        publishState(_state.value.copy(
            isRunning = false,
            isPaused = true,
            actualState = TrackingState.PAUSED,
            desiredTrackingEnabled = true,
        ))
        updateNotification(isPaused = true, isThermal = thermalPaused || isThermalThrottled())
        Timber.i(if (userInitiated) "Tracking paused by user (sticky)" else "Tracking paused by system")
        PerfTelemetry.onTrackingPaused()
        PerfTelemetry.recordCameraLifecycle(
            if (userInitiated) "paused-user" else "paused-system",
            SystemClock.elapsedRealtime(),
        )
    }

    private suspend fun resumeTrackingLocked() {
        if (isDestroyed || !desiredTrackingEnabled) return
        if (_state.value.actualState == TrackingState.RUNNING) return
        if (_state.value.actualState == TrackingState.STOPPED || _state.value.actualState == TrackingState.FAILED) {
            lifecycleGeneration++
            startTrackingLocked()
            return
        }
        if (_state.value.actualState !in setOf(TrackingState.PAUSED, TrackingState.CAMERA_LOST, TrackingState.WAITING_FOR_CAMERA)) return
        // Fix (verified critical #1): clear the pause latches BEFORE the thermal
        // gate. An explicit user Resume during a thermal CRITICAL state must not
        // be treated as "stay paused forever"; it arms the auto-recovery that
        // fires as soon as the device cools (applyThermalThrottling NONE/LIGHT).
        userPaused = false
        systemPaused = false
        _userPaused.value = false
        if (thermalPaused) {
            Timber.i("Resume requested during thermal pause; latched, will resume when device cools")
            updateNotification(isPaused = true, isThermal = true)
            return
        }
        if (isDeviceLockedOrAsleep()) {
            publishState(_state.value.copy(actualState = TrackingState.PAUSED, reason = "device-locked"))
            updateNotification(isPaused = true, isThermal = isThermalThrottled())
            return
        }
        val generation = ++lifecycleGeneration
        publishState(_state.value.copy(
            isRunning = false,
            isPaused = false,
            actualState = TrackingState.STARTING,
            generation = generation,
            desiredTrackingEnabled = true,
            reason = null,
        ))
        lastFrameTimestampMs = 0L
        lastProcessedFrameMs = SystemClock.elapsedRealtime()
        consecutiveConversionFailures.set(0)
        if (!attemptCameraBindLocked(generation)) {
            if (isDestroyed || !desiredTrackingEnabled || generation != lifecycleGeneration) return
            isCameraConflictPaused = true
            publishState(_state.value.copy(
                isRunning = false,
                isPaused = false,
                actualState = TrackingState.WAITING_FOR_CAMERA,
                generation = generation,
                reason = "camera-unavailable",
            ))
            scheduleCameraRetryLocked(generation)
            updateNotification(isPaused = false, isWaiting = true)
            ensureWatchdogAndMonitoring()
            registerPowerSaveReceiver()
            return
        }
        if (isDestroyed || !desiredTrackingEnabled || generation != lifecycleGeneration) return
        cameraRetryAttempt = 0
        isCameraConflictPaused = false
        acceptingFrames = true
        lastFrameTimestampMs = 0L
        lastProcessedFrameMs = SystemClock.elapsedRealtime()
        consecutiveConversionFailures.set(0)
        publishState(_state.value.copy(
            isRunning = true,
            isPaused = false,
            actualState = TrackingState.RUNNING,
            generation = generation,
            desiredTrackingEnabled = true,
            reason = null,
        ))
        updateNotification(isPaused = false, isThermal = isThermalThrottled())
        registerPowerSaveReceiver()
        Timber.i("Tracking resumed (generation=%d)", generation)
        PerfTelemetry.recordCameraLifecycle("resumed", SystemClock.elapsedRealtime())
    }

    // ------------------- Frame processing -------------------

    private fun processImageFrame(imageProxy: ImageProxy) {
        val startMs = SystemClock.elapsedRealtime()
        var leased: Bitmap? = null
        var handedOff = false
        var releaseOnFailure = false
        try {
            val state = _state.value
            if (isDestroyed || !acceptingFrames || state.actualState != TrackingState.RUNNING ||
                state.generation != lifecycleGeneration || state.isPaused
            ) return
            val bypassDeadlineThrottle = autoFpsMatch &&
                (!eyeTrackingEnabled || (negotiatedSensorUpperFps ?: 30) <= 35) &&
                !batterySaverEnabled &&
                thermalFpsCap == null &&
                postRecoveryFps <= 0 &&
                adaptiveFpsController.currentFps.value > 15
            if (!bypassDeadlineThrottle) {
                val intervalMs = adaptiveFpsController.analysisIntervalMs
                val acceptThresholdMs = if (intervalMs >= 17L) intervalMs - 2L else intervalMs
                // Fix (verified critical #2): absolute-deadline pacing. The old code
                // reset the timer to the ACCEPTED frame's timestamp
                // (`lastFrameTimestampMs = startMs`). With a 33 ms camera and a
                // 41 ms (24 fps) interval that phase-locks into an accept-skip-accept
                // pattern at 66 ms = ~15 fps, so "24 fps" silently ran at 15 fps on
                // every 30 fps device. Advance a fixed deadline instead, and snap the
                // deadline to now when the pipeline fell behind (stall/GC) so no
                // frame burst tries to repay the debt.
                if (lastFrameTimestampMs != 0L && startMs - lastFrameTimestampMs < acceptThresholdMs) {
                    PerfTelemetry.recordFrameDroppedThrottle()
                    return
                }
                lastFrameTimestampMs = if (lastFrameTimestampMs == 0L) {
                    startMs
                } else {
                    val nextDeadline = lastFrameTimestampMs + intervalMs
                    if (startMs - nextDeadline > intervalMs) startMs else nextDeadline
                }
            } else {
                lastFrameTimestampMs = startMs
            }

            // Gate CPU bitmap allocation/conversion on tracker availability so backpressured
            // frames never pay for toBitmap()/drawBitmap() only to be refused by InFlightGate.
            val eyeChannelWanted = eyeTrackingEnabled && ::faceTracker.isInitialized && faceTracker.isInitialized()
            val hybridHandDue = startMs - lastHybridHandSubmitMs >= HYBRID_HAND_INTERVAL_MS
            val handChannelWanted = !eyeOnlyMode || !eyeChannelWanted || hybridHandDue
            val handReady = handChannelWanted && !handTracker.inFlightStats(startMs).busy
            val eyeReady = eyeChannelWanted && !faceTracker.inFlightStats(startMs).busy
            if (!handReady && !eyeReady) {
                PerfTelemetry.recordFrameDroppedBackpressure()
                return
            }

            val rotation = imageProxy.imageInfo.rotationDegrees
            val swapped = rotation == 90 || rotation == 270
            val targetW = if (swapped) imageProxy.height else imageProxy.width
            val targetH = if (swapped) imageProxy.width else imageProxy.height
            if (targetW <= 0 || targetH <= 0) {
                PerfTelemetry.recordFrameDroppedConversion()
                return
            }
            if (targetW != conversionTargetWidth || targetH != conversionTargetHeight) {
                conversionTargetWidth = targetW
                conversionTargetHeight = targetH
                // SlotPool.drain retires busy slots; it never recycles a bitmap
                // still visible to MediaPipe.
                frameBitmaps.drain()
            }
            val bitmap = frameBitmaps.acquire()
            if (bitmap == null) {
                PerfTelemetry.recordFrameDroppedBackpressure()
                return
            }
            if (bitmap.isRecycled) {
                frameBitmaps.discard(bitmap)
                PerfTelemetry.recordFrameDroppedConversion()
                return
            }
            leased = bitmap

            val conversionStart = SystemClock.elapsedRealtime()
            val mpImage = convertIntoLeasedBitmap(bitmap, imageProxy)
            PerfTelemetry.recordImageConversion(SystemClock.elapsedRealtime() - conversionStart)
            if (mpImage == null) {
                releaseOnFailure = !bitmap.isRecycled
                val failures = consecutiveConversionFailures.incrementAndGet()
                if (failures >= 3 && !rgbaOutputFailed) {
                    rgbaOutputFailed = true
                    Timber.w("RGBA runtime conversion failed %d times; next rebind will fall back to YUV", failures)
                } else if (failures == 1 || failures % 30 == 0) {
                    Timber.w("Frame conversion failed (%d consecutive); watchdog will recover if persistent", failures)
                }
                PerfTelemetry.recordFrameDroppedConversion()
                return
            }
            consecutiveConversionFailures.set(0)
            lastProcessedFrameMs = startMs

            val frameId = nextFrameId.incrementAndGet()
            val generation = lifecycleGeneration
            // Do NOT call MPImage.close() on pooled bitmaps: MediaPipe's
            // BitmapImageContainer.close() calls bitmap.recycle(), which caused a
            // native SIGSEGV on the very next frame (AndroidBitmap_lockPixels() == -2)
            // when SlotPool returned the recycled bitmap to the free list (or when
            // two concurrent channels shared it). SlotPool.destroy owns recycling
            // exclusively, only after drain() retires the slot and all leases complete.
            val faceMpImage = if (handReady && eyeReady) {
                runCatching { BitmapImageBuilder(bitmap).build() }.getOrNull()
            } else if (eyeReady) {
                mpImage
            } else {
                null
            }
            val effectiveEyeWanted = eyeReady && faceMpImage != null
            val effectiveConsumers = (if (handReady) 1 else 0) + (if (effectiveEyeWanted) 1 else 0)
            if (effectiveConsumers <= 0) {
                releaseOnFailure = !bitmap.isRecycled
                return
            }
            val ownership = com.aircontrol.tracking.FrameOwnership(
                frameId = frameId,
                generation = generation,
                bitmapId = System.identityHashCode(bitmap),
                createdAtMs = startMs,
                consumerCount = effectiveConsumers,
                onReleased = {
                    if (bitmap.isRecycled) frameBitmaps.discard(bitmap) else frameBitmaps.release(bitmap)
                },
                onViolation = { reason ->
                    Timber.e("Frame ownership violation frame=%d generation=%d bitmap=%d: %s", frameId, generation, System.identityHashCode(bitmap), reason)
                    PerfTelemetry.recordFrameOwnershipViolation()
                },
            )
            handedOff = true

            if (handReady) {
                if (eyeOnlyMode && eyeChannelWanted) {
                    lastHybridHandSubmitMs = startMs
                }
                ownership.markSubmitted(com.aircontrol.tracking.FrameOwnership.Consumer.HAND)
                try {
                    handTracker.processFrame(mpImage, startMs) {
                        ownership.markCompleted(com.aircontrol.tracking.FrameOwnership.Consumer.HAND)
                        PerfTelemetry.recordHandFrameCompleted(frameId, SystemClock.elapsedRealtime() - startMs)
                    }
                } catch (e: Throwable) {
                    ownership.markCompleted(com.aircontrol.tracking.FrameOwnership.Consumer.HAND)
                    CrashGuard.report("hand frame $frameId", e)
                }
            }

            if (effectiveEyeWanted && faceMpImage != null) {
                ownership.markSubmitted(com.aircontrol.tracking.FrameOwnership.Consumer.FACE)
                try {
                    faceTracker.processFrame(faceMpImage, startMs) {
                        ownership.markCompleted(com.aircontrol.tracking.FrameOwnership.Consumer.FACE)
                        PerfTelemetry.recordFaceFrameCompleted(frameId, SystemClock.elapsedRealtime() - startMs)
                    }
                } catch (e: Throwable) {
                    ownership.markCompleted(com.aircontrol.tracking.FrameOwnership.Consumer.FACE)
                    CrashGuard.report("face frame $frameId", e)
                }
            }
            PerfTelemetry.recordFrameProcessed(startMs)
        } catch (e: Throwable) {
            Timber.e(e, "processImageFrame error")
            PerfTelemetry.recordPipelineException("frame-analyzer", e::class.java.simpleName)
        } finally {
            leased?.let {
                if (!handedOff) {
                    if (releaseOnFailure) frameBitmaps.release(it) else frameBitmaps.discard(it)
                }
            }
            runCatching { imageProxy.close() }
            PerfTelemetry.recordAnalyzerDuration(SystemClock.elapsedRealtime() - startMs)
        }
    }

    /**
     * Draws the proxy's pixels, rotated and (once, deliberately) mirrored, into the leased
     * [targetBitmap], and wraps it as a MediaPipe image that shares — does not own — those pixels.
     */
    private fun convertIntoLeasedBitmap(targetBitmap: Bitmap, imageProxy: ImageProxy): MPImage? {
        if (targetBitmap.isRecycled) return null
        return try {
            // Perf audit P6: with RGBA_8888 output (the default bind path) toBitmap() wraps/copies
            // depending on CameraX buffer alignment; never recycle the returned bitmap because
            // CameraX may own its backing storage.
            val sourceBitmap = imageProxy.toBitmap()
            val rotationDegrees = imageProxy.imageInfo.rotationDegrees
            val srcW = sourceBitmap.width
            val srcH = sourceBitmap.height
            val targetW = conversionTargetWidth
            val targetH = conversionTargetHeight
            if (targetBitmap.width != targetW || targetBitmap.height != targetH) {
                // The stream changed between acquire() and here; drop the frame rather than draw
                // a mis-sized image into a buffer the trackers would read out of bounds.
                return null
            }

            val matrix = synchronized(matrixLock) {
                val existing = cachedMatrix
                if (existing != null &&
                    cachedRotationDegrees == rotationDegrees &&
                    cachedSrcW == srcW &&
                    cachedSrcH == srcH &&
                    cachedTargetW == targetW &&
                    cachedTargetH == targetH
                ) {
                    existing
                } else {
                    android.graphics.Matrix().also { m ->
                        when (rotationDegrees) {
                            90 -> { m.postRotate(90f); m.postTranslate(srcH.toFloat(), 0f) }
                            180 -> { m.postRotate(180f); m.postTranslate(srcW.toFloat(), srcH.toFloat()) }
                            270 -> { m.postRotate(270f); m.postTranslate(0f, srcW.toFloat()) }
                        }
                        // The ONE mirror decision for the analysis stream; shared with the
                        // gaze pipeline through GazeCoordinateContract so the flag the
                        // tracker reports can never drift from the flip actually applied.
                        if (com.aircontrol.tracking.GazeCoordinateContract.ANALYSIS_MIRRORED_HORIZONTALLY) {
                            m.postScale(-1f, 1f, targetW / 2f, targetH / 2f)
                        }
                        cachedMatrix = m
                        cachedRotationDegrees = rotationDegrees
                        cachedSrcW = srcW
                        cachedSrcH = srcH
                        cachedTargetW = targetW
                        cachedTargetH = targetH
                    }
                }
            }
            val canvas = synchronized(canvasLock) {
                if (targetBitmap.isRecycled) return null
                reusableBitmapCanvases.getOrPut(targetBitmap) {
                    android.graphics.Canvas(targetBitmap)
                }
            }
            // Skip bilinear filtering for exact 1:1 rotation/mirror copies (100% of frames),
            // avoiding unnecessary per-pixel interpolation overhead on the CPU.
            val isUnscaled = if (rotationDegrees == 90 || rotationDegrees == 270) {
                srcW == targetH && srcH == targetW
            } else {
                srcW == targetW && srcH == targetH
            }
            // Opaque full-frame camera bitmap overwrites every pixel of targetBitmap;
            // skipping PorterDuff.CLEAR saves a full 640x480 memory fill per frame.
            canvas.drawBitmap(sourceBitmap, matrix, if (isUnscaled) null else bitmapPaint)
            if (targetBitmap.isRecycled) return null
            BitmapImageBuilder(targetBitmap).build()
        } catch (e: Exception) {
            Timber.e(e, "Frame conversion failed")
            null
        }
    }

    // ------------------- Notifications -------------------

    private fun createNotificationChannel() {
        runCatching {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.notification_channel_description)
                setShowBadge(false); enableVibration(false)
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }.onFailure { Timber.e(it, "Notification channel creation failed") }
    }

    private fun buildNotification(
        isPaused: Boolean,
        isThermal: Boolean = false,
        isWaiting: Boolean = false,
    ): Notification {
        val contentIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        // Fix (verified critical #1): a Resume action must be offered while
        // thermally paused too. Tapping it clears the user-pause latch and arms
        // auto-recovery; resumeTrackingLocked() itself waits out the thermal
        // state and rebinds the moment the device cools.
        val pauseResumeAction = if (isPaused) {
            NotificationCompat.Action(null, getString(R.string.notification_action_resume),
                createCommandPendingIntent(COMMAND_RESUME))
        } else {
            NotificationCompat.Action(null, getString(R.string.notification_action_pause),
                createCommandPendingIntent(COMMAND_PAUSE))
        }

        val stopAction = NotificationCompat.Action(null, getString(R.string.notification_action_stop),
            createCommandPendingIntent(COMMAND_STOP))

        val contentText = when {
            isThermal && isPaused -> getString(R.string.notification_text_thermal_critical)
            isWaiting -> getString(R.string.notification_text_waiting)
            isThermal -> getString(R.string.notification_text_thermal)
            isPaused -> getString(R.string.notification_text_paused)
            else -> getString(R.string.notification_text_active)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(contentText)
            .setSmallIcon(R.drawable.ic_tracking_notification)
            .setContentIntent(contentIntent)
            .setOngoing(true).setSilent(true)
            .addAction(pauseResumeAction)
            .addAction(stopAction)
            .build()
    }

    private fun updateNotification(
        isPaused: Boolean,
        isThermal: Boolean = false,
        isWaiting: Boolean = false,
    ) {
        if (isDestroyed) return
        runCatching {
            getSystemService(NotificationManager::class.java)
                ?.notify(NOTIFICATION_ID, buildNotification(isPaused, isThermal, isWaiting))
        }
    }

    private fun updateThermalNotification(isThermal: Boolean) {
        val state = _state.value
        val paused = userPaused || systemPaused || thermalPaused || state.isPaused
        val waiting = !paused && !state.isRunning && state.actualState in setOf(
            TrackingState.WAITING_FOR_CAMERA,
            TrackingState.CAMERA_LOST,
            TrackingState.STARTING,
        )
        updateNotification(isPaused = paused, isThermal = isThermal, isWaiting = waiting)
    }

    private fun createCommandPendingIntent(command: Int): PendingIntent {
        val intent = Intent(this, CameraService::class.java).apply {
            action = when (command) {
                COMMAND_PAUSE -> ACTION_PAUSE
                COMMAND_RESUME -> ACTION_RESUME
                COMMAND_STOP -> ACTION_STOP_AND_DISABLE
                else -> ACTION_START
            }
        }
        return PendingIntent.getService(this, command, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    // ------------------- Watchdog -------------------

    private fun startFrameWatchdog() {
        frameWatchdogJob?.cancel()
        frameWatchdogJob = serviceScope.launchGuarded("frame watchdog", restart = true) {
            while (isActive && !isDestroyed) {
                delay(WATCHDOG_PERIOD_MS)
                if (isDestroyed) break
                // Perf audit P18: one rate-limited summary per ≥30 s window,
                // emitted from this slow loop (never from the frame path) and
                // only while PerfTelemetry.enableLogging (debug builds).
                PerfTelemetry.maybeLogSummary(SystemClock.elapsedRealtime())
                // P0-1: sample both in-flight gates once per watchdog tick. Saturation only means
                // anything as a rate, and reading it here (every 5 s) keeps the cost off the frame
                // path entirely. `faceTracker` is lateinit and injection races a very early
                // watchdog tick, hence runCatching.
                var inferenceStalled = false
                runCatching {
                    val gateNow = SystemClock.elapsedRealtime()
                    val handStats = handTracker.inFlightStats(gateNow)
                    val faceStats =
                        if (faceTracker.isInitialized()) faceTracker.inFlightStats(gateNow) else null
                    inferenceStalled = handStats.stalled || faceStats?.stalled == true
                    PerfTelemetry.recordGateStats(
                        handBusy = handStats.busy,
                        faceBusy = faceStats?.busy ?: false,
                        handRefused = handStats.refused,
                        faceRefused = faceStats?.refused ?: 0L,
                        expiredReservations = handStats.expired + (faceStats?.expired ?: 0L),
                    )
                }
                val s = _state.value
                // The watchdog observes RUNNING; it never turns STARTING,
                // WAITING_FOR_CAMERA, PAUSING, PAUSED, CAMERA_LOST or STOPPING
                // into a restart request. Those states are owned by the lifecycle
                // coordinator and recover through their explicit event.
                if (s.actualState != TrackingState.RUNNING || !s.isRunning || thermalPaused ||
                    userPaused || systemPaused || !desiredTrackingEnabled
                ) continue
                if (isDeviceLockedOrAsleep()) continue
                if (inferenceStalled) {
                    Timber.w("Inference callback exceeded its diagnostic window; rebuilding the graph")
                    restartCamera()
                    continue
                }

                // Fix A-1b: a dead MediaPipe tracker is invisible to the stall
                // detector below, because frames keep reaching the analyzer (and keep
                // lastProcessedFrameMs fresh) even when there is no landmarker to hand
                // them to. On devices where HandLandmarker creation fails once - low
                // RAM, another camera user, a model file that could not be extracted
                // after an OTA - that used to mean "camera on, battery draining,
                // nothing works", forever. The watchdog now notices the missing
                // tracker and rebuilds the pipeline, with a widening backoff so a hard
                // failure cannot spin the CPU.
                if (!handTracker.isInitialized() &&
                    !(eyeTrackingEnabled && faceTracker.isInitialized())
                ) {
                    deadTrackerTicks++
                    if (deadTrackerTicks >= nextTrackerRetryTick) {
                        nextTrackerRetryTick = deadTrackerTicks + TRACKER_RETRY_TICKS
                        Timber.w(
                            "Hand tracker is not running (tick %d) - rebuilding the pipeline",
                            deadTrackerTicks,
                        )
                        restartCamera()
                    }
                    continue
                }
                // Fix (audit #3): eye-only death must not be invisible. The check
                // above restarts the CAMERA only when BOTH modalities are dead —
                // a live hand tracker with a dead face tracker used to leave
                // "Eye Tracking: ON" over a silent black box (hand cursor fine,
                // eye cursor frozen, no error anywhere). Rebuild the face tracker
                // on its own backoff; the camera and hand pipeline are untouched.
                if (eyeTrackingEnabled && ::faceTracker.isInitialized && !faceTracker.isInitialized()) {
                    eyeDeadTicks++
                    if (eyeDeadTicks >= nextEyeRetryTick && faceRebuildJob?.isActive != true) {
                        nextEyeRetryTick = eyeDeadTicks + TRACKER_RETRY_TICKS
                        Timber.w("Face tracker dead while eye tracking enabled (tick %d) — rebuilding it", eyeDeadTicks)
                        faceRebuildJob = serviceScope.launch {
                            faceTrackerMutex.withLock {
                                if (isDestroyed || !desiredTrackingEnabled || !eyeTrackingEnabled ||
                                    userPaused || systemPaused || thermalPaused ||
                                    _state.value.actualState != TrackingState.RUNNING ||
                                    faceTracker.isInitialized()
                                ) {
                                    return@withLock
                                }
                                withContext(Dispatchers.Default) {
                                    runCatching { faceTracker.close() }
                                    runCatching { faceTracker.initialize() }
                                        .onFailure { StageLog.failure(StageLog.Stage.FACE_TRACKER_INIT, STAGE_COMPONENT, "rebuild of dead face tracker", it) }
                                }
                            }
                        }
                    }
                } else {
                    eyeDeadTicks = 0
                    nextEyeRetryTick = TRACKER_RETRY_TICKS
                }
                if (deadTrackerTicks != 0) {
                    Timber.i("Hand tracker recovered after %d watchdog tick(s)", deadTrackerTicks)
                    deadTrackerTicks = 0
                    nextTrackerRetryTick = TRACKER_RETRY_TICKS
                }
                val elapsed = SystemClock.elapsedRealtime() - lastProcessedFrameMs
                // Fix (verified R6): 3 s stall threshold to match the faster
                // watchdog period — genuine wedges recover in ~6-8 s now.
                if (lastProcessedFrameMs > 0L && elapsed > 3000L) {
                    Timber.w("Frame stall %dms — restarting camera", elapsed)
                    restartCamera()
                }
            }
        }
    }

    private suspend fun restartCamera() {
        lifecycleMutex.withLock {
            if (isDestroyed || !desiredTrackingEnabled || userPaused || systemPaused || thermalPaused ||
                _state.value.actualState != TrackingState.RUNNING || bindInProgress
            ) return@withLock
            if (isDeviceLockedOrAsleep()) return@withLock
            val generation = ++lifecycleGeneration
            Timber.w("Watchdog detected a genuine RUNNING stall; rebuilding generation=%d", generation)
            PerfTelemetry.recordWatchdogAction("rebuild-camera", SystemClock.elapsedRealtime())
            acceptingFrames = false
            publishState(_state.value.copy(
                isRunning = false,
                isPaused = false,
                actualState = TrackingState.STARTING,
                generation = generation,
                reason = "pipeline-stall",
            ))
            runCatching {
                withContext(Dispatchers.Main.immediate) {
                    imageAnalysis?.clearAnalyzer()
                    cameraProvider?.unbindAll()
                }
            }.onFailure { Timber.e(it, "unbindAll on watchdog rebuild failed") }
            cameraBound = false
            imageAnalysis = null
            // Closing the graph, rather than reclaiming a timed-out gate, is what
            // proves that no old callback can still read the old frame.
            withContext(Dispatchers.Default) {
                runCatching { handTracker.close() }
                if (::faceTracker.isInitialized && eyeTrackingEnabled) {
                    faceTrackerMutex.withLock {
                        runCatching { faceTracker.close() }
                    }
                }
                if (!isDestroyed && desiredTrackingEnabled && generation == lifecycleGeneration) {
                    runCatching { handTracker.initialize() }
                        .onFailure { StageLog.failure(StageLog.Stage.HAND_TRACKER_INIT, STAGE_COMPONENT, "rebuild after stall", it) }
                }
                if (::faceTracker.isInitialized && eyeTrackingEnabled && !isDestroyed && desiredTrackingEnabled && generation == lifecycleGeneration) {
                    faceTrackerMutex.withLock {
                        if (eyeTrackingEnabled && !isDestroyed && desiredTrackingEnabled && generation == lifecycleGeneration) {
                            runCatching { faceTracker.initialize() }
                                .onFailure { StageLog.failure(StageLog.Stage.FACE_TRACKER_INIT, STAGE_COMPONENT, "rebuild after stall", it) }
                        }
                    }
                }
            }
            if (isDestroyed || !desiredTrackingEnabled || generation != lifecycleGeneration) return@withLock
            frameBitmaps.drain()
            if (handTracker.isInitialized() && attemptCameraBindLocked(generation)) {
                if (isDestroyed || !desiredTrackingEnabled || generation != lifecycleGeneration) return@withLock
                cameraRetryAttempt = 0
                isCameraConflictPaused = false
                acceptingFrames = true
                lastFrameTimestampMs = 0L
                lastProcessedFrameMs = SystemClock.elapsedRealtime()
                consecutiveConversionFailures.set(0)
                publishState(_state.value.copy(
                    isRunning = true,
                    isPaused = false,
                    actualState = TrackingState.RUNNING,
                    generation = generation,
                    desiredTrackingEnabled = true,
                    reason = null,
                ))
                updateNotification(isPaused = false, isThermal = isThermalThrottled())
                PerfTelemetry.recordCameraLifecycle("recovered", SystemClock.elapsedRealtime())
            } else {
                if (isDestroyed || !desiredTrackingEnabled || generation != lifecycleGeneration) return@withLock
                isCameraConflictPaused = true
                publishState(_state.value.copy(
                    isRunning = false,
                    actualState = TrackingState.WAITING_FOR_CAMERA,
                    generation = generation,
                    desiredTrackingEnabled = true,
                    reason = "camera-unavailable-after-stall",
                ))
                updateNotification(isPaused = false, isWaiting = true)
                scheduleCameraRetryLocked(generation)
            }
        }
    }

    // ------------------- Thermal -------------------

    private fun startThermalMonitoring() {
        thermalMonitor.startMonitoring()
        // Fix B-2: guarded like the rest of the pipeline. applyThrottling touches
        // the camera use-case (resolution/fps), which can throw on some OEM HALs
        // while the camera is mid-reconfiguration; losing thermal throttling (or
        // the process) is worse than one skipped update, so retry.
        //
        // Perf audit P5: samples now flow through the ThermalGovernor — the
        // raw 5 s poll used to drive applyThermalThrottling directly, so a
        // single threshold-crossing sample flipped the FPS tier and cancelled
        // the 30 s recovery ramp (30↔10 oscillation). Throttling is applied
        // only on a governor-confirmed transition.
        val governor = thermalGovernor
        thermalMonitoringJob = serviceScope.launchGuarded("thermal", restart = true) {
            thermalMonitor.thermalSamples.collectGuarded("thermal") { raw ->
                if (isDestroyed) return@collectGuarded
                val previous = governor.current()
                val nowMs = SystemClock.elapsedRealtime()
                val effective = governor.onSample(raw, nowMs)
                if (effective != null) {
                    Timber.i("Effective thermal status applied: %s → %s", previous, effective)
                    PerfTelemetry.recordThermalTransition(
                        from = previous.name,
                        to = effective.name,
                        nowMs = nowMs,
                    )
                    _thermalStatus.value = effective
                    applyThermalThrottling(effective)
                }
            }
        }
    }

    private fun stopThermalMonitoring() {
        thermalMonitoringJob?.cancel(); thermalMonitoringJob = null
        if (!::thermalMonitor.isInitialized) return
        thermalMonitor.stopMonitoring(resetStatus = false) // fix #43
        // Perf audit P5: a stopped monitor must not leave pending confirmation
        // counts behind; the next session debounces from a clean NONE.
        thermalGovernor.reset()
        _thermalStatus.value = com.aircontrol.tracking.ThermalStatus.NONE
    }

    // ------------------- Power save (perf audit P9) -------------------

    /**
     * OS power-save mode caps the analysis FPS while active. Registered per
     * session (unregistered on stop and destroy) so a stopped service never
     * keeps a receiver alive. Battery LEVEL and thermal status are handled
     * elsewhere by design — see ResourceGovernor.
     */
    private fun registerPowerSaveReceiver() {
        if (powerSaveReceiver != null || isDestroyed) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (isDestroyed) return
                val pm = getSystemService(POWER_SERVICE) as? PowerManager
                val active = pm?.isPowerSaveMode == true
                PerfTelemetry.recordPowerSaveChanged(active, SystemClock.elapsedRealtime())
                Timber.i("OS power-save mode %s — reapplying the FPS cap", if (active) "ON" else "OFF")
                applyConfiguredFps()
            }
        }
        powerSaveReceiver = receiver
        runCatching {
            ContextCompat.registerReceiver(
                this,
                receiver,
                IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }.onFailure {
            powerSaveReceiver = null
            Timber.e(it, "Could not register the power-save receiver")
        }
    }

    private fun unregisterPowerSaveReceiver() {
        val receiver = powerSaveReceiver ?: return
        powerSaveReceiver = null
        runCatching { unregisterReceiver(receiver) }
    }

    /** Effective configured FPS = mode base rate × OS power-save cap × active thermal cap. */
    private fun applyConfiguredFps() {
        val pm = getSystemService(POWER_SERVICE) as? PowerManager
        val powerCapped = minOf(
            baseConfiguredFps,
            resourceGovernor.fpsCapFor(isPowerSaveMode = pm?.isPowerSaveMode == true),
        )
        configuredFps = powerCapped
        val effective = listOfNotNull(
            powerCapped,
            thermalFpsCap,
            postRecoveryFps.takeIf { it > 0 },
        ).minOrNull() ?: powerCapped
        if (::adaptiveFpsController.isInitialized) {
            adaptiveFpsController.updateConfiguredFps(effective)
        } else {
            PerfTelemetry.recordConfiguredFps(effective)
        }
    }

    private fun beginThermalRecoveryIfPaused(targetCapAfterRamp: Int?) {
        thermalPaused = false
        if (userPaused) {
            thermalRecoveryJob?.cancel(); thermalRecoveryJob = null
            postRecoveryFps = 0
            thermalFpsCap = targetCapAfterRamp
            applyConfiguredFps()
            updateNotification(isPaused = true, isThermal = targetCapAfterRamp != null)
            return
        }
        serviceScope.launch { lifecycleMutex.withLock { if (!isDestroyed) resumeTrackingLocked() } }
        postRecoveryFps = (configuredFps / 2).coerceAtLeast(SEVERE_FPS_CAP)
        thermalFpsCap = targetCapAfterRamp
        applyConfiguredFps()
        updateThermalNotification(isThermal = targetCapAfterRamp != null || postRecoveryFps > 0)
        thermalRecoveryJob?.cancel()
        thermalRecoveryJob = serviceScope.launch {
            delay(30_000)
            if (isDestroyed) return@launch
            postRecoveryFps = 0
            applyConfiguredFps()
            updateThermalNotification(isThermal = isThermalThrottled())
        }
    }

    private fun applyThermalThrottling(status: com.aircontrol.tracking.ThermalStatus) {
        when (status) {
            com.aircontrol.tracking.ThermalStatus.NONE -> {
                if (thermalPaused) {
                    beginThermalRecoveryIfPaused(targetCapAfterRamp = null)
                } else if (postRecoveryFps > 0 || thermalFpsCap != null) {
                    thermalRecoveryJob?.cancel(); thermalRecoveryJob = null
                    postRecoveryFps = 0
                    thermalFpsCap = null
                    applyConfiguredFps()
                    // Fix (audit #14): restore the normal notification text once
                    // thermal pressure is gone.
                    updateThermalNotification(isThermal = false)
                }
            }
            com.aircontrol.tracking.ThermalStatus.LIGHT -> {
                val lightCap = minOf(
                    configuredFps,
                    when {
                        configuredFps >= 30 -> 24
                        configuredFps >= 20 -> 18
                        else -> 15
                    },
                )
                if (thermalPaused) {
                    beginThermalRecoveryIfPaused(targetCapAfterRamp = lightCap)
                } else if (postRecoveryFps <= 0) {
                    thermalFpsCap = lightCap
                    applyConfiguredFps()
                    updateThermalNotification(isThermal = lightCap < configuredFps)
                }
            }
            com.aircontrol.tracking.ThermalStatus.MODERATE -> {
                if (thermalPaused) {
                    updateThermalNotification(isThermal = true)
                    return
                }
                val moderateCap = minOf(
                    configuredFps,
                    when {
                        configuredFps >= 30 -> 15
                        configuredFps >= 15 -> 12
                        else -> SEVERE_FPS_CAP
                    },
                )
                thermalRecoveryJob?.cancel(); thermalRecoveryJob = null
                postRecoveryFps = 0
                thermalFpsCap = moderateCap
                applyConfiguredFps()
                updateThermalNotification(isThermal = true)
            }
            com.aircontrol.tracking.ThermalStatus.SEVERE -> {
                if (thermalPaused) {
                    // Stay paused while thermally severe; only recover at LIGHT/NONE.
                    updateThermalNotification(isThermal = true)
                    return
                }
                thermalRecoveryJob?.cancel(); thermalRecoveryJob = null
                postRecoveryFps = 0
                thermalFpsCap = SEVERE_FPS_CAP
                applyConfiguredFps()
                updateThermalNotification(isThermal = true)
            }
            com.aircontrol.tracking.ThermalStatus.CRITICAL -> {
                thermalPaused = true
                thermalRecoveryJob?.cancel(); thermalRecoveryJob = null
                postRecoveryFps = 0
                thermalFpsCap = SEVERE_FPS_CAP
                if (!_state.value.isPaused) {
                    // Fix (verified critical #1): a thermal CRITICAL pause is a
                    // SYSTEM pause, never a user one. The default
                    // userInitiated=true used to latch userPaused, so after the
                    // device cooled down every auto-recovery path
                    // (`if (!userPaused)`) refused to resume — tracking stayed
                    // dead until the app was force-stopped.
                    serviceScope.launch { lifecycleMutex.withLock { if (!isDestroyed) pauseTrackingLocked(userInitiated = false) } }
                }
                updateNotification(isPaused = true, isThermal = true)
            }
        }
    }

    private fun isThermalThrottled(): Boolean =
        thermalPaused || thermalFpsCap != null || postRecoveryFps > 0
}
