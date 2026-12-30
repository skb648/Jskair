package com.aircontrol.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.os.Build
import android.os.SystemClock
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.aircontrol.BuildConfig
import com.aircontrol.R
import com.aircontrol.camera.CameraService
import com.aircontrol.control.CursorController
import com.aircontrol.data.model.UserPreferences
import com.aircontrol.data.repository.SettingsRepository
import com.aircontrol.gesture.model.GestureEngineState
import com.aircontrol.gesture.model.GestureEvent
import com.aircontrol.gestures.GestureDetector
import com.aircontrol.accessibility.cursor.CursorHitTester
import com.aircontrol.accessibility.cursor.CursorHoverMonitor
import com.aircontrol.accessibility.cursor.CursorIcon
import com.aircontrol.accessibility.cursor.HoverResolvePolicy
import com.aircontrol.tracking.CursorSmoother
import com.aircontrol.runtime.StageLog
import com.aircontrol.util.CrashGuard
import com.aircontrol.util.collectGuarded
import com.aircontrol.util.launchGuarded
import com.aircontrol.tracking.Handedness
import com.aircontrol.tracking.HandFrame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber
import java.util.Collections

/**
 * Accessibility service that provides system-wide gesture control for AirControl.
 */
class GestureControlAccessibilityService : AccessibilityService() {

    private var handTracker: com.aircontrol.tracking.HandTracker? = null
    private var faceTracker: com.aircontrol.tracking.FaceTracker? = null
    private var gestureDetector: GestureDetector? = null
    private var actionDispatcher: ActionDispatcher? = null
    private var settingsRepository: SettingsRepository? = null
    private var cursorController: CursorController? = null
    private var cameraServiceManager: com.aircontrol.service.CameraServiceManager? = null

    // CrashGuard.handler keeps a throwing collector from taking the process down
    // (see util/CrashGuard.kt) — the previous scope had no handler at all, so any
    // OEM hiccup inside a collector killed the whole app.
    private val serviceScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CrashGuard.handler,
    )

    /** Sheds stale hand frames replayed from the transport buffer after a stall. */
    private val handFreshness = com.aircontrol.tracking.FrameFreshnessPolicy()

    /** Camera restart backoff, so a rejected foreground-service start self-heals. */
    @Volatile private var cameraRetryAttempt: Int = 0
    @Volatile private var cameraDeferralLogged: Boolean = false
    private var cameraWatchdogJob: Job? = null
    private var cameraRetryJob: Job? = null
    private var pipelineRestartJob: Job? = null
    private var injectionRetryJob: Job? = null
    @Volatile private var lastGazeActionable: Boolean = false
    @Volatile private var lastSwipeDispatchedAtMs: Long = 0L

    // Perf audit P1/P11: rate-limited watchdog logging — emit when the
    // decision changes, or at most once per repeat window while it is steady.
    private var lastWatchdogLogged: CameraRevivePolicy.Decision? = null
    private var lastWatchdogLogAtMs = 0L

    // Overlays (must only be touched on the main thread).
    private var cursorOverlay: CursorOverlay? = null
    private var statusOverlay: StatusOverlay? = null
    private val hapticChoreographer by lazy(LazyThreadSafetyMode.NONE) {
        HapticChoreographer(this)
    }

    // Native-like cursor hover resolver (main-thread entry, background scan).
    private var hoverMonitor: CursorHoverMonitor? = null

    // Screen metrics (raw display, no inset subtraction — fix #1).
    @Volatile private var screenWidth: Int = 0
    @Volatile private var screenHeight: Int = 0

    // Keyguard state cache — backed by KeyguardManager, updated on SCREEN_ON/OFF/USER_PRESENT.
    @Volatile private var cachedKeyguardLocked: Boolean = false
    private var isReceiverRegistered = false

    // Fix #20: thread-safe list for pipeline jobs.
    private val pipelineJobs: MutableList<Job> =
        Collections.synchronizedList(mutableListOf())

    // Runtime settings cache.
    @Volatile private var currentPreferences = UserPreferences()
    private var lastAppliedSensitivity: Int? = null
    private var lastAppliedCalibrationHandSize: Float? = null
    private var lastAppliedCalibrationPinchDist: Float? = null

    // Cursor freeze during gestures.
    @Volatile private var isCursorFrozen = false
    private var cursorFreezeJob: Job? = null

    // Cursor smoother (predictive One Euro + velocity lead compensation).
    private val cursorSmoother = CursorSmoother(
        minCutoff = DEFAULT_CURSOR_SMOOTHER_MIN_CUTOFF,
        beta = DEFAULT_CURSOR_SMOOTHER_BETA,
        leadMs = com.aircontrol.data.model.CursorResponseProfile.BALANCED.leadMs,
        deadZoneNormalized = com.aircontrol.data.model.CursorResponseProfile.BALANCED.deadZoneNormalized,
    )

    // Gaze smoothing for "eye is mouse" mode (profile-driven, fast velocity breakout).
    private val gazeCursorSmoother = CursorSmoother(
        minCutoff = com.aircontrol.data.model.CursorResponseProfile.BALANCED.gazeMinCutoff,
        beta = com.aircontrol.data.model.CursorResponseProfile.BALANCED.gazeBeta,
        leadMs = com.aircontrol.data.model.CursorResponseProfile.BALANCED.gazeLeadMs,
        deadZoneNormalized = com.aircontrol.data.model.CursorResponseProfile.BALANCED.gazeDeadZoneNormalized,
        dCutoff = GAZE_SMOOTHER_D_CUTOFF,
    )

    // Blink detector for blink-to-click (2-frame closure debounce rejects single-frame EAR glitches).
    private val blinkDetector = com.aircontrol.tracking.BlinkDetector(closureDebounceFrames = 2)

    @Volatile private var gazeCalibration = com.aircontrol.tracking.GazeCalibration.UNAVAILABLE

    @Volatile private var currentCursorBeta: Float = DEFAULT_CURSOR_SMOOTHER_BETA
    @Volatile private var lastAppliedMinCutoffHint: Float? = null
    @Volatile private var baseMinCutoff: Float = DEFAULT_CURSOR_SMOOTHER_MIN_CUTOFF

    // Dwell/hover state.
    @Volatile private var lastCursorX: Float = 0.5f
    @Volatile private var lastCursorY: Float = 0.5f
    @Volatile private var stationarySinceMs: Long = 0L
    @Volatile private var dwellFired: Boolean = false
    @Volatile private var hoverActive: Boolean = false
    @Volatile private var dwellMidHapticFired: Boolean = false

    /**
     * Fix (verified E2): the 11 block reasons defined in [BlockReason] used to
     * never be emitted — most blink/stillness rejections only hit Timber.d and
     * the status pill stayed empty, so actions felt randomly dead. Route them
     * through the same throttled hub as everything else.
     */
    private fun recordBlockReason(reason: BlockReason) {
        actionDispatcher?.blockReasonHub?.record(reason, SystemClock.elapsedRealtime())
    }

    private fun performDwellHaptic(isClick: Boolean) {
        hapticChoreographer.play(
            if (isClick) HapticCue.PINCH_CLICK else HapticCue.HOVER_TICK,
            enabled = currentPreferences.hapticFeedback,
        )
    }

    // Fix A8 (full): dwell intent detection. A dwell click now requires a
    // *deliberate arrival*: the travel accumulated while the cursor was moving
    // must exceed a saccade-sized minimum before the fixation may accumulate a
    // dwell (reading drifts word-to-word in tiny steps and never qualifies),
    // and after a dwell fires the cursor must leave a re-arm radius before
    // another dwell can even start (no machine-gun taps while staring).
    @Volatile private var dwellMovingTravel: Float = 0f
    @Volatile private var fixationDwellAllowed: Boolean = false
    @Volatile private var dwellFireX: Float = 0.5f
    @Volatile private var dwellFireY: Float = 0.5f
    // Fix (verified E5): content signature captured when a dwell begins. If a
    // dialog/feed changes what sits under the stationary cursor before the
    // dwell fires, the tap is cancelled instead of hitting new content the
    // user never selected (Midas-touch).
    @Volatile private var dwellContentStamp: String? = null
    @Volatile private var cachedImeRect: android.graphics.Rect? = null
    @Volatile private var cachedHoverTargetBounds: android.graphics.Rect? = null
    @Volatile private var cachedContentStamp: String? = null
    @Volatile private var cachedStampX: Float = Float.NaN
    @Volatile private var cachedStampY: Float = Float.NaN
    @Volatile private var lastSentDwellProgress = -1f
    @Volatile private var pendingDwellProgress = 0f
    private val dwellProgressRunnable = Runnable {
        cursorOverlay?.setDwellProgress(pendingDwellProgress)
    }
    @Volatile private var pinchLatchedEyeMode = false
    @Volatile private var lastAppliedGazeCalibration: String? = null
    @Volatile private var loadedPersonalizedModel: com.aircontrol.tracking.PersonalizedGazeCalibrationModel? = null
    @Volatile private var lastPersonalizedModelOrientationLandscape: Boolean? = null
    @Volatile private var gazeDwellSpikeFrames: Int = 0
    @Volatile private var dwellAnchorX: Float = Float.NaN
    @Volatile private var dwellAnchorY: Float = Float.NaN
    @Volatile private var dwellRearmRequired: Boolean = false
    @Volatile private var dwellResetCooldownUntilMs: Long = 0L
    @Volatile private var lastGazeSampleTimeMs: Long = 0L
    @Volatile private var pendingGazeTimestampMs: Long = 0L
    @Volatile private var gazeFrameScheduled: Boolean = false
    private val gazeFrameCallback = android.view.Choreographer.FrameCallback {
        gazeFrameScheduled = false
        applyLatestGazeTarget()
    }
    private val scheduleGazeChoreographerRunnable = Runnable {
        if (!gazeFrameScheduled) {
            gazeFrameScheduled = true
            android.view.Choreographer.getInstance().postFrameCallback(gazeFrameCallback)
        }
    }
    private var displayListener: android.hardware.display.DisplayManager.DisplayListener? = null
    private val dwellStateLock = Any()

    /** Fix (audit #10): last main-thread dwell-ring paint (real ~30fps gate). */
    @Volatile private var lastDwellUiUpdateMs: Long = 0L

    // Fix (audit #5): re-acquisition priming frames (overlay hidden while the
    // smoother re-converges, so the cursor reappears IN PLACE, not mid-jump).
    @Volatile private var gazeReacquireFrames: Int = 0

    /**
     * P0-3 (audit): the gaze cursor is now *published*, not pushed. The tracker emits faster than a
     * low-end device can repaint, and awaiting a main-thread hop per sample made the inference
     * coroutine pay for the UI's schedule — and left the UI replaying a queue of positions that
     * were already obsolete. One slot, one frame callback, newest wins.
     */
    private val gazeTransport =
        com.aircontrol.accessibility.LatestWinsTransport<Pair<Float, Float>>(schedule = { scheduleGazeFrame() })
    private val handTransport =
        com.aircontrol.accessibility.LatestWinsTransport<Pair<Float, Float>>(schedule = { scheduleHandFrame() })
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    // Fix (audit #6): last time the smoothed gaze moved meaningfully — the
    // blink-intent gate reads this (natural blinks happen mid-movement).
    @Volatile private var lastGazeMoveMs: Long = 0L
    @Volatile private var prevGazeX: Float = 0.5f
    @Volatile private var prevGazeY: Float = 0.5f

    // Gaze ("eye is mouse") cursor state (Fixes A1/A3/A6/A8).
    /** Latest smoothed gaze cursor position in screen-normalized coordinates. */
    @Volatile private var gazeCursorX: Float = 0.5f
    @Volatile private var gazeCursorY: Float = 0.5f
    /** Consecutive undetected gaze frames (hysteresis before hiding the dot). */
    @Volatile private var gazeMissCount: Int = 0
    /** When the face became continuously visible again (dwell grace, Fix A8). */
    @Volatile private var faceStableSinceMs: Long = 0L
    /** Monotonic timestamp of the last detected face frame (palm hint, Fix A10). */
    @Volatile private var lastFaceDetectedMs: Long = 0L
    /** Last serialized personalized model pushed to the tracker (avoids re-parsing). */
    @Volatile private var lastAppliedPersonalizedCalibration: String? = null

    // F12 gesture hint toast debounce.
    @Volatile private var lastHandDetectedMs: Long = 0L
    @Volatile private var lastHintShownMs: Long = 0L

    // Issue 5: debug-only eye-smoothing telemetry. Recording is allocation-free
    // and cheap, but is strictly gated on BuildConfig.DEBUG so release builds
    // carry zero per-frame cost. Never logged per frame — snapshots are pulled
    // by debug surfaces at a sane rate.
    private val gazeSmoothingMetrics = com.aircontrol.tracking.GazeSmoothingMetrics()
    @Volatile private var gazeWasLost: Boolean = false

    // Issue 5: Fixation Lock state to clamp micro-saccadic involuntary tremor
    @Volatile private var fixationAnchorX: Float = -1f
    @Volatile private var fixationAnchorY: Float = -1f

    // Dynamic Auto-Re-anchoring state: eliminates posture drift (sofa/bed leaning)
    @Volatile private var gazeDriftOffsetX: Float = 0f
    @Volatile private var gazeDriftOffsetY: Float = 0f
    @Volatile private var lastAnchorAdjustMs: Long = 0L

    // Issue 7: fixed-size gaze history ring for pre-blink rollback.
    // This path runs for every gaze frame; CopyOnWriteArrayList previously copied
    // the whole backing array on every add/remove. The ring keeps memory and write
    // cost bounded while preserving the same nearest-timestamp lookup semantics.
    private class GazeHistoryRing(private val capacity: Int) {
        private val xs = FloatArray(capacity)
        private val ys = FloatArray(capacity)
        private val times = LongArray(capacity)
        private var next = 0
        private var size = 0

        @Synchronized
        fun add(x: Float, y: Float, timeMs: Long) {
            xs[next] = x
            ys[next] = y
            times[next] = timeMs
            next = (next + 1) % capacity
            if (size < capacity) size++
        }

        @Synchronized
        fun nearest(referenceTimeMs: Long, lookbackMs: Long, maxAgeMs: Long = MAX_HISTORY_AGE_MS): Pair<Float, Float>? {
            if (size == 0) return null
            val targetTime = referenceTimeMs - lookbackMs
            var bestIndex = -1
            var bestDistance = Long.MAX_VALUE
            for (i in 0 until size) {
                val index = (next - 1 - i + capacity) % capacity
                val ageMs = kotlin.math.abs(referenceTimeMs - times[index])
                if (ageMs > maxAgeMs) continue
                val distance = kotlin.math.abs(times[index] - targetTime)
                if (distance < bestDistance) {
                    bestDistance = distance
                    bestIndex = index
                }
            }
            return if (bestIndex >= 0) xs[bestIndex] to ys[bestIndex] else null
        }

        @Synchronized
        fun clear() {
            size = 0
            next = 0
        }
    }

    private val gazeHistoryBuffer = GazeHistoryRing(capacity = 25)

    private fun recordGazeHistory(x: Float, y: Float, timeMs: Long) {
        gazeHistoryBuffer.add(x, y, timeMs)
    }

    private fun getGazeBefore(referenceTimeMs: Long, lookbackMs: Long): Pair<Float, Float>? =
        gazeHistoryBuffer.nearest(referenceTimeMs, lookbackMs)

    // HID POC (experimental, isolated): Bluetooth HID mouse path. Disabled by
    // default; the adapter no-ops unless the pref is on AND a host is connected.
    private var nativeHidMouseController: com.aircontrol.nativeinput.NativeHidMouseController? = null
    private var nativeHidAdapter: com.aircontrol.nativeinput.NativeHidInputAdapter? = null

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    Timber.i("Screen off — pausing the camera, keeping the session alive")
                    cachedKeyguardLocked = true
                    stopTrackingPipeline()
                    // Fix A-1: pause the *analysis*, not the service. The foreground
                    // service stays running, so coming back after an unlock only has to
                    // resume the analyzer — it does NOT have to start a camera foreground
                    // service from the background, which Android 14+ and Samsung/MIUI
                    // reject. Previously the camera was stopped here and the restart was
                    // gated on "the app is on screen", so every single unlock killed
                    // gestures until the user opened AirControl again.
                    //
                    // Fix (audit #21): this is a SYSTEM pause — revivable on wake. The
                    // notification's Pause button sends a sticky user pause instead.
                    runCatching { cameraServiceManager?.pauseTracking(systemInitiated = true) }
                }
                Intent.ACTION_SCREEN_ON -> {
                    // Re-query keyguard state on SCREEN_ON (fix #25).
                    val km = getSystemService(KEYGUARD_SERVICE) as? android.app.KeyguardManager
                    cachedKeyguardLocked = km?.isKeyguardLocked ?: true
                    Timber.i("Screen on — keyguardLocked=%s", cachedKeyguardLocked)
                    // Some devices never send USER_PRESENT (no secure lock screen).
                    if (!cachedKeyguardLocked) wakeTracking()
                }
                Intent.ACTION_USER_PRESENT -> {
                    Timber.i("User unlocked — fully active")
                    cachedKeyguardLocked = false
                    wakeTracking()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        StageLog.success(StageLog.Stage.SERVICE_CREATE, COMPONENT, "pid=${android.os.Process.myPid()}")
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        // Release-visible boot trail (see StageLog). Everything below used to be
        // Timber.d/i, which is stripped by R8 / filtered by ReleaseTree, so a
        // stuck stage in a signed build produced *no* logcat output at all.
        StageLog.success(StageLog.Stage.SERVICE_CONNECTED, COMPONENT, "onServiceConnected")

        val app = applicationContext as? com.aircontrol.AirControlApp
        if (app == null) {
            // Not a retryable condition: the process is running a different
            // Application class (broken merged manifest / wrong flavour). Say so
            // loudly and stay bound so the failure is diagnosable, never silent.
            StageLog.failure(
                StageLog.Stage.DI_INIT, COMPONENT,
                "applicationContext is ${applicationContext?.javaClass?.name} — not AirControlApp; cannot obtain Hilt entry point",
            )
            publishConnectionState(false)
            return
        }

        try {
            val entryPoint = com.aircontrol.di.AccessibilityServiceEntryPoint.getFromApplication(app)
            handTracker = entryPoint.handTracker()
            faceTracker = entryPoint.faceTracker()
            gestureDetector = entryPoint.gestureDetector()
            actionDispatcher = entryPoint.actionDispatcher()
            settingsRepository = entryPoint.settingsRepository()
            cursorController = entryPoint.cursorController()
            cameraServiceManager = entryPoint.cameraServiceManager()
            nativeHidMouseController = entryPoint.nativeHidMouseController()
            StageLog.success(StageLog.Stage.DI_INIT, COMPONENT)
        } catch (e: Throwable) {
            StageLog.failure(StageLog.Stage.DI_INIT, COMPONENT, "attempt=${injectionRetryCount + 1}", e)
            // Fix C-1 (crash on enabling accessibility): never call disableSelf()
            // here. Hilt's singleton graph is only briefly unavailable while the
            // process is cold-starting by the system; disabling the service made the
            // accessibility toggle snap back off and the user was bounced out of
            // Settings with nothing working. Retry instead.
            publishConnectionState(false)
            scheduleInjectionRetry()
            return
        }

        // ---- Core readiness: the accessibility side must come up on its own. ----
        // Everything the *service itself* needs to perform actions (dispatcher,
        // keyguard cache, screen metrics, settings collectors) is initialized here.
        // Camera/tracker/overlay failures further down degrade gracefully and are
        // reported per stage; they must never make the service look "not started".
        try {
            val km = getSystemService(KEYGUARD_SERVICE) as? android.app.KeyguardManager
            cachedKeyguardLocked = km?.isKeyguardLocked ?: false

            actionDispatcher?.attachService(this)
            actionDispatcher?.onGestureDispatched = dispatched@{ actionName ->
                // Fix (verified C1): DRAG continuations complete ~28 times per
                // second; haptic + ripple on every one of them made the phone
                // buzz continuously and the dot strobe for the whole drag.
                // Drags already get tint/scale feedback; only discrete actions
                // tick and ripple.
                if (actionName == GestureAction.DRAG.name) return@dispatched
                val isRecentSwipeScroll = actionName.startsWith("SCROLL_") &&
                    (SystemClock.elapsedRealtime() - lastSwipeDispatchedAtMs) in 0L..1_500L
                val isClick = actionName.contains("TAP", ignoreCase = true) ||
                    actionName.contains("PINCH", ignoreCase = true) ||
                    actionName.contains("CLICK", ignoreCase = true)
                if (!isRecentSwipeScroll) {
                    performDwellHaptic(isClick)
                }
                val localizedAction = GestureAction.entries
                    .firstOrNull { it.name == actionName }
                    ?.let { getString(it.displayNameRes()) }
                    ?: actionName.replace('_', ' ')
                serviceScope.launch(Dispatchers.Main) {
                    if (!isRecentSwipeScroll) cursorOverlay?.ripple()
                    if (currentPreferences.statusPillEnabled) {
                        statusOverlay?.flashAction(localizedAction)
                    }
                }
                Timber.d("Gesture dispatched: %s — feedback updated", actionName)
            }
            // Issue 10: the dispatcher surfaces WHY an action was blocked
            // (unsupported action, another modality just acted, calibration owns
            // the screen, …) as a throttled change-only reason. Relay effective
            // changes to the status pill — never per frame, never a toast storm.
            actionDispatcher?.blockReasonHub?.onChange = { reason ->
                onBlockReasonChanged(reason)
            }
            updateScreenMetrics()
            StageLog.success(StageLog.Stage.DISPATCHER_ATTACH, COMPONENT, "keyguardLocked=$cachedKeyguardLocked ${screenWidth}x$screenHeight")
        } catch (failure: Throwable) {
            StageLog.failure(StageLog.Stage.DISPATCHER_ATTACH, COMPONENT, error = failure)
            CrashGuard.report("accessibility init", failure)
            publishConnectionState(false)
            runCatching { actionDispatcher?.detachService() }
                .onFailure { StageLog.failure(StageLog.Stage.DISPATCHER_ATTACH, COMPONENT, "detach after failure", it) }
            Toast.makeText(this, R.string.accessibility_start_failed_toast, Toast.LENGTH_LONG).show()
            return
        }

        // The service is now able to receive events and dispatch actions. Publish
        // readiness HERE, before the optional stages, so onboarding / the
        // RuntimeHealthMonitor see "connected" even when the camera cannot start
        // (Activity not visible, keyguard, permission, FGS rejection) — those are
        // reported as their own blocked states below, not as "service not running".
        isInitializedOk = true
        // Camera/overlay are unknown yet → READY_DEGRADED, which still publishes
        // connected; their own stage records below describe what is missing.
        val verdict = ServiceReadinessPolicy.decide(
            dependenciesInjected = true, dispatcherAttached = true, overlayOk = false, cameraOk = false,
        )
        publishConnectionState(ServiceReadinessPolicy.publishesConnected(verdict))
        StageLog.success(StageLog.Stage.SERVICE_READY, COMPONENT, "verdict=$verdict")

        // ---- Optional stage: overlays. Cursor dot / status pill; the service and
        // the gesture pipeline work without them (an OEM WindowManager quirk must
        // not take the accessibility service down).
        try {
            createOverlays()
            StageLog.success(
                StageLog.Stage.OVERLAY_INIT, COMPONENT,
                "cursorOverlay=${cursorOverlay != null} cursorEnabled=${currentPreferences.cursorEnabled}",
            )
        } catch (failure: Throwable) {
            StageLog.failure(StageLog.Stage.OVERLAY_INIT, COMPONENT, error = failure)
            CrashGuard.report("overlay init", failure)
            runCatching { removeOverlays() }
                .onFailure { StageLog.failure(StageLog.Stage.OVERLAY_INIT, COMPONENT, "removeOverlays after failure", it) }
        }

        // A collector that gave up after all of its retries means part of the
        // pipeline is dead. Say so out loud instead of silently doing nothing -
        // that silence is exactly what gets reported as "the app stopped
        // working" - and clear the hook in teardownSession so it can never outlive
        // this service instance (it captures `this`). Register before starting
        // collectors so early fatal failures are surfaced too.
        CrashGuard.onFatalLoop = { collector, error ->
            StageLog.failure(StageLog.Stage.PIPELINE_INIT, COMPONENT, "collector '$collector' gave up", error)
            mainHandler.post {
                runCatching {
                    Toast.makeText(
                        this@GestureControlAccessibilityService,
                        getString(R.string.error_collector_gave_up, collector),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }

        // ---- Optional stage: tracking pipeline + camera. A failure here is a
        // degraded state (no cursor movement), reported with its stage; the
        // watchdog keeps retrying the camera. Never stopSelf/disableSelf.
        try {
            startTrackingPipeline()
            registerScreenStateReceiver()
            registerDisplayListener()
            startCameraWatchdog()
            StageLog.success(
                StageLog.Stage.PIPELINE_INIT, COMPONENT,
                "jobs=${pipelineJobs.size} activityVisible=${MainActivity.isVisible} cameraPermission=${cameraPermissionGranted()}",
            )
        } catch (failure: Throwable) {
            StageLog.failure(StageLog.Stage.PIPELINE_INIT, COMPONENT, error = failure)
            CrashGuard.report("pipeline init", failure)
            runCatching { unregisterDisplayListener() }
            runCatching { unregisterScreenStateReceiver() }
            runCatching { stopTrackingPipeline() }
                .onFailure { StageLog.failure(StageLog.Stage.PIPELINE_INIT, COMPONENT, "stopTrackingPipeline after failure", it) }
            // Bring the pipeline back shortly: a transient failure while installing
            // collectors must not leave the service "on" in Settings yet inert.
            pipelineRestartJob?.cancel()
            pipelineRestartJob = serviceScope.launchGuarded("pipeline restart after init failure") {
                delay(2_000L)
                startTrackingPipeline()
                registerScreenStateReceiver()
                registerDisplayListener()
                startCameraWatchdog()
            }
        }
    }

    @Volatile
    private var isInitializedOk: Boolean = false

    private var injectionRetryCount: Int = 0

    /**
     * Hilt's application graph can be momentarily unavailable when the system
     * starts the accessibility service right after install/enable. Retrying beats
     * disabling the service (which read as "the app crashes and turns itself off").
     */
    private fun scheduleInjectionRetry() {
        if (injectionRetryCount >= INJECTION_MAX_RETRIES) {
            StageLog.failure(StageLog.Stage.DI_INIT, COMPONENT, "gave up after $INJECTION_MAX_RETRIES attempts")
            mainHandler.post {
                runCatching {
                    Toast.makeText(
                        this@GestureControlAccessibilityService,
                        R.string.injection_failed_toast,
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
            return
        }
        injectionRetryCount++
        injectionRetryJob?.cancel()
        injectionRetryJob = serviceScope.launchGuarded("a11y injection retry") {
            delay(INJECTION_RETRY_MS * injectionRetryCount)
            withContext(Dispatchers.Main) {
                if (!isInitializedOk) onServiceConnected()
            }
        }
    }

    /** Called on unlock: rebuild the pipeline and bring the camera back. */
    private fun wakeTracking() {
        startTrackingPipeline()
        cameraRetryAttempt = 0
        if (!currentPreferences.gesturesEnabled) return

        // Unlocking is a background event. If the existing camera foreground
        // service is still alive but paused, resume its already-created FGS here;
        // this does not create a new camera FGS and is safe after unlock. If the
        // service is gone entirely, defer creation of a new camera FGS until the
        // visible Activity owns the foreground-start opportunity.
        //
        // Fix (audit #21): never resume over a USER pause. Waking the screen after
        // the user tapped Pause on the notification used to restart tracking —
        // camera indicator back on, trust gone.
        if (com.aircontrol.camera.CameraService.isUserPaused.value) {
            Timber.i("Unlock: session is user-paused — staying paused")
        } else if (cameraServiceManager?.isTracking() == true) {
            runCatching { cameraServiceManager?.resumeTracking() }
                .onFailure { Timber.e(it, "Failed to resume existing camera service after unlock") }
        } else if (MainActivity.isVisible || cameraPermissionGranted()) {
            // Fix (audit #23): with camera permission granted we attempt the start
            // from here too — the accessibility service keeps the process elevated
            // on most OEMs, and a failed FGS start is caught and retried by the
            // watchdog. The Activity-visible fast path remains the first choice.
            startCameraService()
        } else {
            Timber.v("Unlock: camera service absent; new camera FGS deferred until AirControl is visible")
        }
    }

    private fun cameraPermissionGranted(): Boolean =
        checkSelfPermission(android.Manifest.permission.CAMERA) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Intentionally empty: we don't use accessibility events (fix #47).
    }

    /**
     * Issue 10: effective block-reason changes from [BlockReasonHub] update the
     * floating status pill's hint line. Hops to the main thread (hub callbacks
     * fire on the recording coroutine); pill may be disabled — then nothing shows.
     */
    private fun onBlockReasonChanged(reason: BlockReason?) {
        if (reason == null) return
        val text = StatusOverlay.hintText(this, reason) ?: return
        serviceScope.launch(Dispatchers.Main) {
            if (currentPreferences.statusPillEnabled) {
                statusOverlay?.showHint(text)
            }
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        Timber.i("GestureControlAccessibilityService unbound")
        teardownSession()
        return false
    }

    private fun teardownSession(isDestroy: Boolean = false) {
        CrashGuard.onFatalLoop = null
        isInitializedOk = false
        publishConnectionState(false)
        setGazeTracking(false)
        cameraWatchdogJob?.cancel()
        cameraWatchdogJob = null
        cameraRetryJob?.cancel()
        cameraRetryJob = null
        pipelineRestartJob?.cancel()
        pipelineRestartJob = null
        injectionRetryJob?.cancel()
        injectionRetryJob = null
        lastGazeActionable = false
        cursorFreezeJob?.cancel()
        cursorFreezeJob = null
        isCursorFrozen = false
        pinchLatchedEyeMode = false
        gazeFrameScheduled = false
        runCatching { android.view.Choreographer.getInstance().removeFrameCallback(gazeFrameCallback) }
        mainHandler.removeCallbacksAndMessages(null)
        unregisterDisplayListener()
        unregisterScreenStateReceiver()
        stopTrackingPipeline(isDestroy = isDestroy)
        runCatching { nativeHidMouseController?.stop() }
        nativeHidAdapter?.reset()
        nativeHidAdapter = null
        removeOverlays()
        actionDispatcher?.onGestureDispatched = null // fix #6: clear callback
        actionDispatcher?.blockReasonHub?.onChange = null // Issue 10: no leak
        actionDispatcher?.cancelActiveDrag()
        actionDispatcher?.detachService()
        cursorController?.hide()
        stopCameraService()
    }

    override fun onDestroy() {
        // Tear down BEFORE calling super.onDestroy() (fix #64).
        Timber.i("GestureControlAccessibilityService destroyed")
        teardownSession(isDestroy = true)
        gestureDetector = null
        serviceScope.cancel()
        super.onDestroy()
    }

    /**
     * The system took the screen away mid-gesture (incoming call, user touch,
     * shade swipe). Drop the synthetic-gesture state so the next pinch starts a
     * clean stroke chain instead of throwing on a dead continued stroke (Fix B-6),
     * and release the frozen cursor so the dot is not left stuck.
     */
    override fun onInterrupt() {
        // AccessibilityService.onInterrupt() is abstract, so there is no super
        // implementation to call.
        Timber.w("Accessibility service interrupted - clearing in-flight gesture state")
        runCatching { actionDispatcher?.resetTransientGestureState() }
            .onFailure { CrashGuard.report("interrupt reset", it) }
        cursorFreezeJob?.cancel()
        cursorFreezeJob = null
        isCursorFrozen = false
        pinchLatchedEyeMode = false
        (cursorController as? com.aircontrol.control.CursorControllerImpl)?.let {
            it.releaseClick()
            it.clearPinClick()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        Timber.i("Configuration changed — recomputing coordinate mapping")
        handleDisplayGeometryChanged(force = true)
    }

    private fun handleDisplayGeometryChanged(force: Boolean) {
        val prevW = screenWidth
        val prevH = screenHeight
        updateScreenMetrics()
        if (!force && prevW == screenWidth && prevH == screenHeight) {
            cursorOverlay?.updateScreenSize(screenWidth, screenHeight)
            return
        }
        // Reset both hand and gaze smoothers + history so post-rotation landmarks don't cause a jump (fix #63).
        cursorSmoother.reset()
        gazeCursorSmoother.reset()
        gazeHistoryBuffer.clear()
        fixationAnchorX = -1f
        fixationAnchorY = -1f
        gazeDriftOffsetX = 0f
        gazeDriftOffsetY = 0f
        hoverActive = false
        cachedImeRect = null
        cachedHoverTargetBounds = null
        cachedContentStamp = null
        pinchLatchedEyeMode = false
        lastGazeActionable = false
        resetDwellState()
        syncPersonalizedModelForOrientation()
        (cursorController as? com.aircontrol.control.CursorControllerImpl)?.clearPinClick()
        cursorOverlay?.updateScreenSize(screenWidth, screenHeight)
        statusOverlay?.reposition()
    }

    private fun syncPersonalizedModelForOrientation() {
        val model = loadedPersonalizedModel
        if (model == null) {
            lastPersonalizedModelOrientationLandscape = null
            faceTracker?.updatePersonalizedModel(null)
            return
        }
        val currentLandscape = if (screenWidth > 0 && screenHeight > 0) screenWidth > screenHeight else null
        val modelW = model.screenWidthPx
        val modelH = model.screenHeightPx
        val modelLandscape = if (modelW != null && modelH != null && modelW > 0 && modelH > 0) {
            modelW > modelH
        } else {
            null
        }
        if (currentLandscape != null && modelLandscape != null && currentLandscape != modelLandscape) {
            Timber.i(
                "Personalized gaze model skipped for mismatched orientation (model=%dx%d, screen=%dx%d)",
                model.screenWidthPx,
                model.screenHeightPx,
                screenWidth,
                screenHeight,
            )
            lastPersonalizedModelOrientationLandscape = currentLandscape
            faceTracker?.updatePersonalizedModel(null)
        } else {
            lastPersonalizedModelOrientationLandscape = currentLandscape
            faceTracker?.updatePersonalizedModel(model)
        }
    }

    private fun registerDisplayListener() {
        if (displayListener != null) return
        val dm = getSystemService(DISPLAY_SERVICE) as? android.hardware.display.DisplayManager ?: return
        val listener = object : android.hardware.display.DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                if (displayId == android.view.Display.DEFAULT_DISPLAY) {
                    handleDisplayGeometryChanged(force = false)
                }
            }
        }
        runCatching {
            dm.registerDisplayListener(listener, mainHandler)
            displayListener = listener
        }
    }

    private fun unregisterDisplayListener() {
        val listener = displayListener ?: return
        displayListener = null
        val dm = getSystemService(DISPLAY_SERVICE) as? android.hardware.display.DisplayManager ?: return
        runCatching { dm.unregisterDisplayListener(listener) }
    }

    // ---------- Tracking pipeline ----------

    private fun startTrackingPipeline() {
        synchronized(pipelineJobs) {
            if (pipelineJobs.isNotEmpty()) {
                Timber.d("Tracking pipeline already running")
                return
            }
            startTrackingPipelineLocked()
        }
    }

    private fun startTrackingPipelineLocked() {

        // Collect settings → detector + overlays.
        pipelineJobs.add(serviceScope.launchGuarded("settings collector", restart = true) {
            settingsRepository?.userPreferences?.collectGuarded("settings") { prefs ->
                currentPreferences = prefs
                if (!cachedKeyguardLocked && prefs.gesturesEnabled &&
                    MainActivity.isVisible && cameraServiceManager?.isTracking() != true) startCameraService()
                if (!prefs.gesturesEnabled && cameraServiceManager?.isTracking() == true) stopCameraService()

                if (lastAppliedSensitivity != prefs.sensitivity) {
                    gestureDetector?.updateSensitivity(prefs.sensitivity)
                    lastAppliedSensitivity = prefs.sensitivity
                }
                // Keep the tracker selection aligned with the user's explicit
                // LEFT/RIGHT preference so the wrong visible hand cannot permanently
                // anchor the temporal tracker before the preferred hand appears.
                handTracker?.setPreferredHand(
                    when (prefs.handPreference) {
                        com.aircontrol.data.model.HandPreference.LEFT -> Handedness.LEFT
                        com.aircontrol.data.model.HandPreference.RIGHT -> Handedness.RIGHT
                        com.aircontrol.data.model.HandPreference.ANY -> Handedness.UNKNOWN
                    },
                )
                if (lastAppliedCalibrationHandSize != prefs.calibratedHandSizeMm ||
                    lastAppliedCalibrationPinchDist != prefs.calibratedPinchDistanceMm
                ) {
                    gestureDetector?.updateCalibration(
                        prefs.calibratedHandSizeMm,
                        prefs.calibratedPinchDistanceMm,
                    )
                    lastAppliedCalibrationHandSize = prefs.calibratedHandSizeMm
                    lastAppliedCalibrationPinchDist = prefs.calibratedPinchDistanceMm
                }

                // Fix A-16: the two cursor knobs are now separate and honestly
                // labelled: cursorGain is the pointer speed (this mapping), while the
                // slider stored under the legacy "cursorSpeed" key only drives filter
                // smoothing via applyCursorSmoothing() below. Previously the slider
                // labelled "Cursor speed" changed smoothing and nothing else, so
                // "speed does nothing" was literally true.
                ActionDispatcher.setCursorMapping(prefs.effectiveCursorGain, prefs.sitBackMode)
                ActionDispatcher.setInvertScrollDirection(prefs.invertScrollDirection)
                gestureDetector?.updateSwipeRequiresOpenHand(prefs.swipeRequiresOpenHand)
                gestureDetector?.updatePalmHomeEnabled(prefs.palmHomeEnabled)
                val newGazeCal = com.aircontrol.tracking.GazeCalibration.fromString(prefs.gazeCalibration)
                if (prefs.gazeCalibration != lastAppliedGazeCalibration) {
                    lastAppliedGazeCalibration = prefs.gazeCalibration
                    gazeDriftOffsetX = 0f
                    gazeDriftOffsetY = 0f
                    gazeHistoryBuffer.clear()
                    gazeCursorSmoother.reset()
                }
                gazeCalibration = newGazeCal
                faceTracker?.setAffineCalibrationActive(newGazeCal.isCalibrated)

                // Fix A5: push the persisted personalized gaze model into the
                // tracker. Parsed once per change (not per emission); a stale or
                // signature-mismatched model silently falls back to ratios.
                if (prefs.personalizedGazeCalibration != lastAppliedPersonalizedCalibration) {
                    lastAppliedPersonalizedCalibration = prefs.personalizedGazeCalibration
                    gazeDriftOffsetX = 0f
                    gazeDriftOffsetY = 0f
                    gazeHistoryBuffer.clear()
                    gazeCursorSmoother.reset()
                    val model = if (prefs.personalizedGazeCalibration.isBlank()) null
                    else when (
                        val loaded = com.aircontrol.tracking.PersonalizedGazeCalibrationSerializer.deserialize(
                            prefs.personalizedGazeCalibration,
                            expectedTransformSignature = com.aircontrol.tracking.GazeCalibrationFeatureSchema.TRANSFORM_SIGNATURE,
                        )
                    ) {
                        is com.aircontrol.tracking.CalibrationLoadResult.Loaded -> loaded.model
                        is com.aircontrol.tracking.CalibrationLoadResult.Invalid -> {
                            Timber.w("Personalized gaze model rejected: %s — using fallback", loaded.reason)
                            null
                        }
                    }
                    loadedPersonalizedModel = model
                    syncPersonalizedModelForOrientation()
                }

                if (!prefs.dwellEnabled || !prefs.gesturesEnabled) {
                    resetDwellState()
                }
                if (!prefs.eyeTrackingEnabled && _gazeTracking.value) {
                    setGazeTracking(false)
                    resetDwellState()
                    gazeCursorSmoother.reset()
                    gazeHistoryBuffer.clear()
                    fixationAnchorX = -1f
                    fixationAnchorY = -1f
                }

                // Fix A10: push the user's blink-duration window into the detector.
                blinkDetector.updateConfig(
                    minBlinkMs = prefs.blinkWindowMs.toLong(),
                    maxBlinkMs = prefs.blinkWindowMs.toLong() + 500L,
                )

                withContext(Dispatchers.Main) {
                    // Fix C-1: overlay creation is wrapped. On some OEM ROMs
                    // addView(TYPE_ACCESSIBILITY_OVERLAY) throws while the service is
                    // still being bound; losing the dot must never mean losing
                    // gestures (or killing the process).
                    runCatching {
                        if (prefs.statusPillEnabled && statusOverlay == null) {
                            statusOverlay = StatusOverlay(this@GestureControlAccessibilityService).apply {
                                onTap = {
                                    hapticChoreographer.play(HapticCue.HOVER_TICK, currentPreferences.hapticFeedback)
                                    val svcState = CameraService.serviceState.value
                                    when {
                                        svcState.actualState == com.aircontrol.camera.TrackingState.STOPPED ||
                                            svcState.actualState == com.aircontrol.camera.TrackingState.FAILED -> {
                                            cameraServiceManager?.startTracking()
                                        }
                                        CameraService.isPaused.value -> {
                                            runCatching {
                                                startService(
                                                    android.content.Intent(this@GestureControlAccessibilityService, CameraService::class.java)
                                                        .setAction(CameraService.ACTION_RESUME),
                                                )
                                            }
                                        }
                                        else -> {
                                            runCatching {
                                                startService(
                                                    android.content.Intent(this@GestureControlAccessibilityService, CameraService::class.java)
                                                        .setAction(CameraService.ACTION_PAUSE),
                                                )
                                            }
                                        }
                                    }
                                }
                                onLongPress = {
                                    hapticChoreographer.play(HapticCue.ARMED, currentPreferences.hapticFeedback)
                                    runCatching {
                                        val launch = packageManager.getLaunchIntentForPackage(packageName)
                                            ?.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                        if (launch != null) startActivity(launch)
                                    }
                                }
                                updatePaused(CameraService.isPaused.value)
                                updateGazeTracking(_gazeTracking.value)
                                updateState(gestureDetector?.engineState?.value ?: GestureEngineState.DISARMED)
                            }
                        } else if (!prefs.statusPillEnabled && statusOverlay != null) {
                            statusOverlay?.remove()
                            statusOverlay = null
                        }
                    }.onFailure { CrashGuard.report("status overlay", it) }
                    runCatching {
                        if (prefs.cursorEnabled && cursorOverlay == null) {
                            cursorOverlay = CursorOverlay(
                                this@GestureControlAccessibilityService,
                                screenWidth, screenHeight,
                            )
                            attachHoverMonitor()
                        } else if (!prefs.cursorEnabled && cursorOverlay != null) {
                            detachHoverMonitor()
                            cursorOverlay?.remove()
                            cursorOverlay = null
                            cursorController?.hide()
                        }
                    }.onFailure { CrashGuard.report("cursor overlay", it) }
                    val eyeModeActive = prefs.eyeTrackingEnabled && (prefs.cursorEnabled || prefs.blinkClickEnabled)
                    applyCursorSmoothing(prefs.cursorSmoothing, prefs.cursorResponseProfile)
                    cursorOverlay?.setEyeMode(eyeModeActive)
                    cursorOverlay?.setDirectVsyncSnap(
                        if (eyeModeActive) {
                            prefs.cursorResponseProfile.gazeDirectVsyncSnap
                        } else {
                            prefs.cursorResponseProfile.directVsyncSnap
                        },
                    )
                    cursorOverlay?.setReducedMotion(prefs.reducedMotion)
                    statusOverlay?.setReducedMotion(prefs.reducedMotion)
                    // Fix B-1: the armed ring on the cursor dot was never driven,
                    // so there was no way to tell whether the app was listening.
                    val armedNow = gestureDetector?.engineState?.value.let {
                        it == GestureEngineState.ARMED || it == GestureEngineState.EXECUTING ||
                            it == GestureEngineState.COOLDOWN
                    }
                    cursorOverlay?.setArmed(armedNow)
                }
            }
        })

        // Feed hand frames → gesture detector (with hand preference filtering).
        // Fix #19: when the detected hand doesn't match preference, feed EMPTY
        // rather than a frame with the wrong hand, but don't thrash on every
        // frame — use hysteresis via a "last hand seen" tracker.
        pipelineJobs.add(serviceScope.launchGuarded("hand frames", restart = true) {
            handFreshness.reset()
            handTracker?.handFrames?.collectGuarded("hand frames") { frame ->
                val nowMs = SystemClock.elapsedRealtime()
                // Stale-buffer guard (see FrameFreshnessPolicy): after a collector
                // stall the 64-deep transport replays old frames; feeding them to
                // the engine as live input rewinds the cursor and corrupts swipe
                // velocity. Detected frames past the bound are shed; the "hand
                // lost" frame is always delivered so the engine disarms cleanly.
                if (!handFreshness.accept(frame.timestampMs, frame.isDetected, nowMs)) {
                    com.aircontrol.runtime.PerfTelemetry.recordHandFrameShed(nowMs)
                    return@collectGuarded
                }
                // Fix A-20: record hand presence from every detected frame, on the
                // same monotonic clock the rest of the pipeline uses. Previously the
                // hint timestamp was only written from ARMED "cursor moved" events
                // and was then compared against System.currentTimeMillis(), so the
                // "show your open palm" guidance could never appear for a new user.
                if (frame.isDetected) lastHandDetectedMs = nowMs

                if (com.aircontrol.ui.Suppression.isSuppressed()) {
                    return@collectGuarded
                }
                val preference = currentPreferences.handPreference
                val matchingHands = if (preference == com.aircontrol.data.model.HandPreference.ANY) {
                    frame.validHands
                } else {
                    val targetHandedness = if (preference == com.aircontrol.data.model.HandPreference.LEFT) {
                        Handedness.LEFT
                    } else {
                        Handedness.RIGHT
                    }
                    val filtered = frame.validHands.filter {
                        it.handedness == targetHandedness || it.handedness == Handedness.UNKNOWN
                    }
                    // Honor MultiHandAssociator continuity fallback when the sole tracked primary hand
                    // briefly flips its handedness label mid-pinch/mid-drag.
                    if (filtered.isEmpty() && frame.validHands.size == 1 &&
                        frame.primaryTrackId != null && frame.validHands[0].trackId == frame.primaryTrackId
                    ) {
                        frame.validHands
                    } else {
                        filtered
                    }
                }
                if (matchingHands.isNotEmpty()) {
                    val filteredFrame = if (matchingHands.size == frame.hands.size) {
                        frame
                    } else {
                        HandFrame.fromTrackedHands(
                            hands = matchingHands,
                            primaryHand = matchingHands.firstOrNull { it.trackId == frame.primaryTrackId }
                                ?: matchingHands.first(),
                            timestampMs = frame.timestampMs,
                            frameAspectRatio = frame.frameAspectRatio,
                        )
                    }
                    gestureDetector?.processHandFrameSuspending(filteredFrame)
                } else {
                    // Feed EMPTY so the engine can disarm cleanly when no matching hand is visible.
                    gestureDetector?.processHandFrameSuspending(
                        HandFrame.EMPTY.copy(timestampMs = frame.timestampMs),
                    )
                }
            }
        })

        // Custom gesture templates.
        pipelineJobs.add(serviceScope.launchGuarded("custom gestures", restart = true) {
            settingsRepository?.customGestures?.collectGuarded("custom gestures") { gestures ->
                try {
                    val templates = gestures
                        .filter { it.isEnabled }
                        .mapNotNull { g ->
                            val trigger = g.triggerPose
                            if (trigger is com.aircontrol.data.model.CustomGestureTrigger.LandmarkTemplateTrigger)
                                trigger.template else null
                        }
                    gestureDetector?.updateCustomTemplates(templates)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e, "Error updating custom gesture templates")
                }
            }
        })

        // HID POC (Phase 1, isolated): experimental Native HID Mouse. When the
        // pref is OFF this block does nothing at all (hand frames are ignored,
        // controller stays down) — the existing accessibility path is untouched.
        pipelineJobs.add(serviceScope.launchGuarded("native hid mouse", restart = true) {
            val controller = nativeHidMouseController ?: return@launchGuarded
            val hidFreshness = com.aircontrol.tracking.FrameFreshnessPolicy()
            val adapter = com.aircontrol.nativeinput.NativeHidInputAdapter(
                controller,
                debug = { Timber.d("NativeHidAdapter: %s", it) },
            )
            nativeHidAdapter = adapter
            val hidEnabled = java.util.concurrent.atomic.AtomicBoolean(false)
            launch {
                var lastEnabled: Boolean? = null
                settingsRepository?.userPreferences?.collectGuarded("native hid prefs") { prefs ->
                    val enabled = prefs.nativeHidMouseEnabled
                    if (enabled == lastEnabled) return@collectGuarded
                    lastEnabled = enabled
                    hidEnabled.set(enabled)
                    if (enabled) {
                        controller.start()
                    } else {
                        adapter.reset()
                        hidFreshness.reset()
                        controller.stop()
                    }
                }
            }
            handTracker?.handFrames?.collectGuarded("native hid hand") { frame ->
                if (!hidEnabled.get() || com.aircontrol.ui.Suppression.isSuppressed()) return@collectGuarded
                val nowMs = SystemClock.elapsedRealtime()
                if (!hidFreshness.accept(frame.timestampMs, frame.isDetected, nowMs)) return@collectGuarded
                val preference = currentPreferences.handPreference
                val matchingHands = if (preference == com.aircontrol.data.model.HandPreference.ANY) {
                    frame.validHands
                } else {
                    val targetHandedness = if (preference == com.aircontrol.data.model.HandPreference.LEFT) {
                        Handedness.LEFT
                    } else {
                        Handedness.RIGHT
                    }
                    frame.validHands.filter {
                        it.handedness == targetHandedness || it.handedness == Handedness.UNKNOWN
                    }
                }
                val hidFrame = when {
                    matchingHands.isEmpty() -> HandFrame.EMPTY.copy(timestampMs = frame.timestampMs)
                    matchingHands.size == frame.hands.size -> frame
                    else -> HandFrame.fromTrackedHands(
                        hands = matchingHands,
                        primaryHand = matchingHands.firstOrNull { it.trackId == frame.primaryTrackId }
                            ?: matchingHands.first(),
                        timestampMs = frame.timestampMs,
                        frameAspectRatio = frame.frameAspectRatio,
                    )
                }
                adapter.onHandFrame(hidFrame)
            }
        })

        // SINGLE collector on gestureEvents fans out to both dispatch and cursor
        // updates. This preserves ordering between "cursor moved" and "action
        // dispatched" (fix #61).
        // Semantic events are lossless/bounded; cursor positions use a separate
        // latest-wins transport so a slow action consumer can never evict PINCH_END,
        // SWIPE or POSE events with high-rate cursor updates.
        pipelineJobs.add(serviceScope.launchGuarded("gesture events", restart = true) {
            gestureDetector?.gestureEvents?.collectGuarded("gesture events") { event ->
                handleGestureEvent(event)
            }
        })
        pipelineJobs.add(serviceScope.launchGuarded("gesture cursor", restart = true) {
            gestureDetector?.cursorEvents?.collectGuarded("gesture cursor") { event ->
                handleCursorEvent(event)
            }
        })

        // Engine state → overlays.
        pipelineJobs.add(serviceScope.launchGuarded("engine state", restart = true) {
            gestureDetector?.engineState?.collectGuarded("engine state") { state ->
                try {
                    withContext(Dispatchers.Main) {
                        if (currentPreferences.statusPillEnabled) {
                            statusOverlay?.updateState(state)
                        }
                        when (state) {
                            GestureEngineState.ARMED,
                            GestureEngineState.EXECUTING,
                            GestureEngineState.COOLDOWN -> {
                                if (currentPreferences.cursorEnabled) {
                                    cursorOverlay?.show()
                                    // Fix B-1: the ring that says "I am listening".
                                    cursorOverlay?.setArmed(true)
                                    cursorController?.show()
                                }
                            }
                            GestureEngineState.DISARMED -> {
                                // Fix (verified E3): the hand engine and the
                                // gaze pipeline share ONE overlay. A hand
                                // leaving the frame (DISARMED) used to hide the
                                // dot while eye mode kept publishing positions,
                                // causing show/hide flicker every frame. While
                                // the eyes own the cursor, hand disarm only
                                // updates the arming ring.
                                if (currentPreferences.eyeTrackingEnabled && _gazeTracking.value) {
                                    cursorOverlay?.setArmed(false)
                                } else {
                                    cursorOverlay?.hide()
                                    cursorOverlay?.setArmed(false)
                                    cursorController?.hide()
                                    cursorSmoother.reset()
                                    resetDwellState()
                                }
                            }
                            GestureEngineState.ARMING -> {
                                // Only mark disarmed; handleCursorEvent moves the cursor to the real
                                // hand position and shows it, avoiding a stale ring at (0, 0).
                                if (currentPreferences.cursorEnabled) {
                                    cursorOverlay?.setArmed(false)
                                }
                            }
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    CrashGuard.report("overlay state", e)
                }
            }
        })

        // Fix (verified G6): low-confidence tracking used to mute
        // poses/pinches/custom gestures with zero indication — a dim-light
        // session looked random. Surface it in the (now default-on) pill.
        pipelineJobs.add(serviceScope.launchGuarded("low confidence", restart = true) {
            var lastLow = false
            gestureDetector?.lowConfidence?.collectGuarded("low confidence") { low ->
                if (low && !lastLow) recordBlockReason(BlockReason.HAND_NOT_CONFIDENT)
                lastLow = low
            }
        })

        // Live pinch tension gauge → HUD cursor reticle contraction.
        pipelineJobs.add(serviceScope.launchGuarded("pinch proximity", restart = true) {
            gestureDetector?.pinchProximity?.collectGuarded("pinch proximity") { proximity ->
                withContext(Dispatchers.Main) {
                    cursorOverlay?.setPinchProximity(proximity)
                }
            }
        })

        // Live arming progress → golden arming arc around cursor reticle.
        pipelineJobs.add(serviceScope.launchGuarded("arming progress", restart = true) {
            gestureDetector?.armingProgress?.collectGuarded("arming progress") { progress ->
                withContext(Dispatchers.Main) {
                    cursorOverlay?.setArmingProgress(progress)
                }
            }
        })

        // CameraService pause state → PAUSED status pill readout + hide active cursor.
        pipelineJobs.add(serviceScope.launchGuarded("camera paused", restart = true) {
            CameraService.isPaused.collectGuarded("camera paused") { paused ->
                if (paused) {
                    cancelPendingHandMove()
                    cancelPendingGazeMove()
                    cursorController?.hide()
                    resetDwellState()
                    lastGazeActionable = false
                }
                withContext(Dispatchers.Main) {
                    if (paused) {
                        cursorOverlay?.setArmed(false)
                        cursorOverlay?.hide()
                    }
                    if (currentPreferences.statusPillEnabled) {
                        statusOverlay?.updatePaused(paused)
                    }
                }
            }
        })

        // Live pose readout → tactical HUD status pill.
        pipelineJobs.add(serviceScope.launchGuarded("current pose", restart = true) {
            gestureDetector?.currentPose?.collectGuarded("current pose") { pose ->
                withContext(Dispatchers.Main) {
                    if (currentPreferences.statusPillEnabled) {
                        statusOverlay?.updatePose(pose)
                    }
                }
            }
        })

        // Live eye-gaze tracking state → tactical HUD status pill (eye-only mode).
        pipelineJobs.add(serviceScope.launchGuarded("gaze tracking pill", restart = true) {
            gazeTracking.collectGuarded("gaze tracking pill") { tracking ->
                withContext(Dispatchers.Main) {
                    if (currentPreferences.statusPillEnabled) {
                        statusOverlay?.updateGazeTracking(tracking)
                    }
                }
            }
        })

        // Gaze "eye is mouse" collector.
        pipelineJobs.add(serviceScope.launchGuarded("gaze", restart = true) {
            faceTracker?.gazePoints?.collectGuarded("gaze") gaze@{ gaze ->
                try {
                    // Fix (audit #11): the gaze pipeline must ALSO run when Blink Click
                    // is enabled with the cursor overlay OFF — blink taps then land at
                    // the (invisible) gaze point. Only cursor *visuals* below are gated
                    // on cursorEnabled.
                    if (!currentPreferences.gesturesEnabled || !currentPreferences.eyeTrackingEnabled ||
                        (!currentPreferences.cursorEnabled && !currentPreferences.blinkClickEnabled)
                    ) {
                        cancelPendingGazeMove()
                        lastGazeActionable = false
                        setGazeTracking(false)
                        return@gaze
                    }
                    if (!gaze.eligibility.updatesCursor) {
                        // Fix A6: hysteresis. A single borderline frame (face
                        // slightly small, one eye occluded) used to hide the dot
                        // outright, and the 200 ms fade-in/out then fought the
                        // next detection — visible as constant flicker at normal
                        // holding distances. Hide only after a few consecutive
                        // misses; a single re-detection restores immediately.
                        gazeMissCount++
                        if (gazeMissCount >= GAZE_HIDE_MISS_FRAMES) {
                            // Definitive tracking-LOST transition (Issue 4):
                            // consecutive misses crossed the hysteresis bound.
                            gazeMissCount = 0
                            faceStableSinceMs = 0L
                            lastGazeActionable = false
                            lastGazeSampleTimeMs = 0L
                            recordBlockReason(BlockReason.FACE_LOST) // Fix (verified E2)
                            // P0-3: a queued gaze move must die with the transition, or the frame
                            // callback would re-show the cursor the frame after it was hidden.
                            cancelPendingGazeMove()
                            resetDwellState()
                            setGazeTracking(false)
                            withContext(Dispatchers.Main) { cursorOverlay?.hide() }
                            cursorController?.hide()
                            gazeCursorSmoother.reset()
                            fixationAnchorX = -1f
                            fixationAnchorY = -1f
                            gazeHistoryBuffer.clear()
                            // Issue 4: abort (never complete into a click) any blink
                            // that was in progress when tracking was lost — a closure
                            // interrupted by a tracking gap is not a continuous
                            // blink, and re-acquisition must not fire a stale click.
                            blinkDetector.abortInProgressBlink()
                            gazeWasLost = true
                            if (BuildConfig.DEBUG) {
                                gazeSmoothingMetrics.onTrackingLost(gazeCursorX, gazeCursorY)
                            }
                            // Fix (audit #5): on re-acquisition the cursor must
                            // REAPPEAR where the face is now — not teleport there.
                            gazeReacquireFrames = GAZE_REACQUIRE_PRIME_FRAMES
                        }
                        return@gaze
                    }
                    gazeMissCount = 0
                    val sampleTimeMs = if (gaze.timestampMs > 0L) gaze.timestampMs else SystemClock.elapsedRealtime()
                    val prevSampleMs = lastGazeSampleTimeMs
                    if (prevSampleMs > 0L && sampleTimeMs > prevSampleMs) {
                        val observedDt = sampleTimeMs - prevSampleMs
                        if (observedDt in 16L..350L) {
                            gazeCursorSmoother.updateExpectedFrameIntervalMs(observedDt)
                        }
                    }
                    lastGazeSampleTimeMs = sampleTimeMs
                    lastFaceDetectedMs = SystemClock.elapsedRealtime()
                    val showsCursor = gaze.eligibility.showsCursor
                    if (showsCursor) {
                        setGazeTracking(true)
                    }
                    // Issue 5: note the re-acquisition for debug telemetry.
                    if (gazeWasLost && showsCursor) {
                        gazeWasLost = false
                        if (BuildConfig.DEBUG) gazeSmoothingMetrics.onReacquired()
                    }

                    // Phase 5: displaying the dot and TAPPING with it are different
                    // risk levels, so they are gated separately. UPDATE_ONLY keeps
                    // the smoother warm silently without triggering blink/dwell or
                    // hiding flicker.
                    val gazeActionable = gaze.isActionable
                    if (!showsCursor || !currentPreferences.blinkClickEnabled) {
                        if (!currentPreferences.blinkClickEnabled) lastGazeActionable = false
                    } else {
                        val wasClosedBefore = blinkDetector.isClosed()
                        // Fix A7 + downward gaze droop compensation.
                        val blinkResult = blinkDetector.update(gaze.ear, sampleTimeMs, gazeCursorY)
                        if (!wasClosedBefore && !blinkDetector.isClosed()) {
                            lastGazeActionable = gazeActionable
                        }
                        if (blinkResult == com.aircontrol.tracking.BlinkResult.CLICK && !gazeActionable && !lastGazeActionable) {
                            Timber.d("Blink click suppressed: gaze not actionable before or after blink")
                            recordBlockReason(BlockReason.EYE_NOT_STABLE)
                            resetDwellState()
                            return@gaze
                        } else if (blinkResult == com.aircontrol.tracking.BlinkResult.CLICK) {
                            val closureStart = blinkDetector.lastBlinkClosureStartMs
                            if (closureStart > 0L && lastGazeMoveMs > 0L &&
                                closureStart - lastGazeMoveMs in -250L until BLINK_INTENT_STILLNESS_MS
                            ) {
                                Timber.d("Blink during eye movement ignored (not intentional)")
                                recordBlockReason(BlockReason.BLINK_DURING_MOVEMENT)
                                resetDwellState()
                                return@gaze
                            }
                            val tapTarget = if (closureStart > 0L) {
                                getGazeBefore(closureStart, PRE_BLINK_LOOKBACK_MS) ?: (gazeCursorX to gazeCursorY)
                            } else {
                                gazeCursorX to gazeCursorY
                            }
                            val tapPxX = tapTarget.first * screenWidth
                            val tapPxY = tapTarget.second * screenHeight
                            if (isCursorOverCachedKeyboardPixels(tapPxX, tapPxY)) {
                                Timber.d("Blink click suppressed over soft keyboard")
                                resetDwellState()
                                return@gaze
                            }
                            val tapped = actionDispatcher?.dispatchBlinkTap(tapTarget.first, tapTarget.second, screenWidth, screenHeight) == true
                            if (tapped) {
                                maybeNudgeDriftTowardHoverTarget(tapTarget.first, tapTarget.second)
                            }
                            resetDwellState()
                            return@gaze
                        } else if (blinkResult == com.aircontrol.tracking.BlinkResult.TOO_SHORT) {
                            Timber.d("Natural short blink ignored without resetting dwell")
                        } else if (blinkResult == com.aircontrol.tracking.BlinkResult.TOO_LONG) {
                            recordBlockReason(BlockReason.BLINK_TOO_LONG)
                            resetDwellState()
                            return@gaze
                        }
                    }
                    if (showsCursor && currentPreferences.blinkClickEnabled && blinkDetector.isClosed()) {
                        return@gaze
                    }

                    // Fix A5: personalized predictions are already screen-space (with gentle
                    // progressive corner-reach ramp); affine-calibrated coords skip legacy parallax;
                    // uncalibrated ratios run through continuous parallax + soft edge assist.
                    val (nx, ny) = when {
                        gaze.personalized -> expandPersonalizedCorners(
                            gaze.x.coerceIn(0f, 1f),
                            gaze.y.coerceIn(0f, 1f),
                        )
                        gazeCalibration.isCalibrated -> mapGazeToDisplay(gaze.x, gaze.y)
                        else -> {
                            val (rawNx, rawNy) = mapGazeToDisplay(gaze.x, gaze.y)
                            applyGazeParallaxCorrection(rawNx, rawNy)
                        }
                    }
                    // Velocity-adaptive One Euro smoothing weighted by tracking confidence.
                    val (smoothX, smoothY) = gazeCursorSmoother.filter(nx, ny, sampleTimeMs, gaze.confidence)

                    // Subtle magnetic target gravity toward nearby enabled clickable node center
                    // without disturbing the smoother's internal filter state.
                    val (finalGazeX, finalGazeY) = applyTargetGravity(smoothX, smoothY)
                    fixationAnchorX = smoothX
                    fixationAnchorY = smoothY

                    gazeCursorX = finalGazeX
                    gazeCursorY = finalGazeY
                    recordGazeHistory(finalGazeX, finalGazeY, sampleTimeMs)

                    if (BuildConfig.DEBUG) {
                        gazeSmoothingMetrics.onSample(nx, ny, smoothX, smoothY, sampleTimeMs)
                        val heldByDeadZone = (smoothX == prevGazeX && smoothY == prevGazeY) &&
                            (nx != prevGazeX || ny != prevGazeY)
                        faceTracker?.diagnostics?.completeCursorSample(
                            timestampMs = sampleTimeMs,
                            smoothingInputX = nx,
                            smoothingInputY = ny,
                            smoothingOutputX = smoothX,
                            smoothingOutputY = smoothY,
                            reason = when {
                                !showsCursor -> com.aircontrol.tracking.GazeDiagnostics.RejectionReason.CONFIDENCE_REJECTED
                                gazeReacquireFrames > 0 -> com.aircontrol.tracking.GazeDiagnostics.RejectionReason.CURSOR_REACQUIRING
                                heldByDeadZone -> com.aircontrol.tracking.GazeDiagnostics.RejectionReason.SMOOTHING_HELD
                                else -> com.aircontrol.tracking.GazeDiagnostics.RejectionReason.CURSOR_UPDATED
                            },
                        )
                        gazeDiagnosticsSnapshot()?.let { Timber.d(it) }
                    }

                    // Track meaningful eye motion while ignoring tiny downward-only eyelid droop.
                    val moveDx = smoothX - prevGazeX
                    val moveDy = smoothY - prevGazeY
                    val gazeMoveDist = kotlin.math.sqrt(moveDx * moveDx + moveDy * moveDy)
                    val likelyEyelidDroop = moveDy > 0f &&
                        kotlin.math.abs(moveDx) < moveDy * 0.5f &&
                        gazeMoveDist < 0.025f
                    if (gazeMoveDist > GAZE_MOVE_EPSILON && !likelyEyelidDroop) {
                        lastGazeMoveMs = sampleTimeMs
                    }
                    prevGazeX = smoothX
                    prevGazeY = smoothY

                    if (!showsCursor) {
                        resetDwellState()
                        return@gaze
                    }

                    // Freeze visual gaze dot while PinchPhase.START is pinning a click target.
                    if (gazeReacquireFrames > 0) {
                        gazeReacquireFrames--
                    } else if (currentPreferences.cursorEnabled && !isCursorFrozen) {
                        pendingGazeTimestampMs = gaze.timestampMs
                        gazeTransport.publish(finalGazeX to finalGazeY)
                    }
                    // Fix A1: keep the shared cursor state truthful for this path.
                    cursorController?.updatePosition(finalGazeX, finalGazeY)

                    if (faceStableSinceMs == 0L) faceStableSinceMs = sampleTimeMs
                    if (currentPreferences.cursorEnabled &&
                        sampleTimeMs - faceStableSinceMs >= GAZE_DWELL_STABLE_MS
                    ) {
                        if (gazeActionable) {
                            handleCursorStillness(finalGazeX, finalGazeY, sampleTimeMs, isGaze = true)
                        } else {
                            resetDwellState()
                        }
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e, "Error updating gaze cursor — skipping")
                }
            }
        })

        // F12: one-time toast hint when hand is visible but engine stays DISARMED (fix #71).
        pipelineJobs.add(serviceScope.launchGuarded("palm hint", restart = true) {
            while (isActive) {
                delay(4000L)
                val now = SystemClock.elapsedRealtime()
                val armed = gestureDetector?.engineState?.value.let {
                    it == GestureEngineState.ARMED || it == GestureEngineState.EXECUTING ||
                        it == GestureEngineState.COOLDOWN
                }
                if (armed) { /* no hint needed */ }
                else if (now - lastHandDetectedMs in 0L..6000L && now - lastHintShownMs > 30_000L) {
                    lastHintShownMs = now
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            this@GestureControlAccessibilityService,
                            R.string.show_open_palm_hint,
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
                // Fix A10: in eye mode, pinch clicks still need the hand engine
                // to be ARMED (show an open palm first). With blink and dwell
                // off, a user whose face is tracked but who never shows a palm
                // got zero clicks and zero explanation — surface the same hint.
                else if (
                    currentPreferences.eyeTrackingEnabled &&
                    !currentPreferences.blinkClickEnabled &&
                    !currentPreferences.dwellEnabled &&
                    now - lastFaceDetectedMs in 0L..6000L &&
                    now - lastHintShownMs > 30_000L
                ) {
                    lastHintShownMs = now
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            this@GestureControlAccessibilityService,
                            R.string.show_open_palm_hint,
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }
            }
        })
    }

    private fun stopTrackingPipeline(isDestroy: Boolean = false) {
        // P0-3: dropping the transport here also covers pause/trim/screen-off, because no
        // collector survives this call to publish a new target.
        cancelPendingGazeMove()
        cancelPendingHandMove()
        lastGazeActionable = false
        synchronized(pipelineJobs) {
            pipelineJobs.forEach { it.cancel() }
            pipelineJobs.clear()
        }
        val detector = gestureDetector ?: return
        if (isDestroy) {
            java.util.concurrent.CompletableFuture.runAsync {
                runCatching { detector.reset() }
            }
        } else {
            serviceScope.launch(Dispatchers.Default) {
                runCatching { detector.resetSuspending() }
            }
        }
    }

    /**
     * Single pipeline entry for gesture events. Runs on Dispatchers.Default so
     * we don't choke the main thread, then hops to Main only for the actual
     * dispatchGesture call (which Android requires to be on main).
     */
    private suspend fun handleCursorEvent(event: GestureEvent.CursorMoved) {
        if (!currentPreferences.cursorEnabled ||
            currentPreferences.eyeTrackingEnabled ||
            isCursorFrozen
        ) return

        if (event.minCutoffHint != lastAppliedMinCutoffHint) {
            val newMinCutoff = event.minCutoffHint ?: baseMinCutoff
            val profile = currentPreferences.cursorResponseProfile
            cursorSmoother.updateParams(
                minCutoff = newMinCutoff,
                beta = currentCursorBeta,
                leadMs = profile.leadMs,
                deadZoneNormalized = profile.deadZoneNormalized,
            )
            lastAppliedMinCutoffHint = event.minCutoffHint
        }

        val (smoothX, smoothY) = cursorSmoother.filter(
            event.x, event.y, event.timestampMs,
        )
        // Move the overlay visually during ARMING so the golden arc tracks the hand
        // instead of appearing frozen at (0, 0), while suppressing dwell/hover/click side effects.
        handTransport.publish(smoothX to smoothY)
        cursorController?.updatePosition(smoothX, smoothY)
        if (event.isSilent) return

        handleCursorStillness(smoothX, smoothY, event.timestampMs)
        com.aircontrol.runtime.PerfTelemetry.recordCursorDispatched(
            event.timestampMs,
            SystemClock.elapsedRealtime(),
        )
    }

    private suspend fun handleGestureEvent(event: GestureEvent) {
        // Dispatch on Default, except the actual dispatchGesture call which is
        // on Main (Android requirement).
        val cursorState = cursorController?.cursorState?.value
        val cursorX: Float
        val cursorY: Float

        when (event) {
            is GestureEvent.Pinch -> {
                // Fix A-9: the tap used to use the RAW anchored index tip from the
                // engine while the user aims at the *smoothed* dot. Whenever the
                // hand was moving, the dot lagged behind the hand, so the click
                // landed ahead of the dot: "I clicked the button under the dot and
                // it hit the thing next to it". The click now uses the exact
                // position the dot is drawn at (captured at pinch START so it does
                // not drift while the fingers close).
                //
                // Fix A3: in eye mode the *gaze* dot is what the user aims with.
                // Pinch START pins the current gaze position, MOVE drags along the
                // live gaze cursor, and END taps the pinned position — so the click
                // lands where the user is looking instead of where the hand hangs
                // in the camera frame.
                // Fix (verified E7): pinch-in-eye-mode must pin to the gaze
                // position whenever eye tracking is the active modality —
                // including the "cursor overlay OFF, blink click ON" config.
                // The old extra cursorEnabled gate dropped that config onto
                // the hand-coordinate path while dispatch still mapped with
                // normalizeDirect, landing clicks 10-15% off (and off-screen).
                val eyeMode = when (event.phase) {
                    com.aircontrol.gesture.model.PinchPhase.START -> {
                        val active = currentPreferences.eyeTrackingEnabled &&
                            (currentPreferences.cursorEnabled || currentPreferences.blinkClickEnabled)
                        pinchLatchedEyeMode = active
                        active
                    }
                    else -> pinchLatchedEyeMode
                }
                if (eyeMode) {
                    when (event.phase) {
                        com.aircontrol.gesture.model.PinchPhase.START -> {
                            (cursorController as? com.aircontrol.control.CursorControllerImpl)
                                ?.pinClickPosition(gazeCursorX, gazeCursorY)
                            cursorX = gazeCursorX
                            cursorY = gazeCursorY
                        }
                        com.aircontrol.gesture.model.PinchPhase.MOVE -> {
                            cursorX = gazeCursorX
                            cursorY = gazeCursorY
                        }
                        else -> {
                            val pinned = (cursorController as? com.aircontrol.control.CursorControllerImpl)
                                ?.pinnedClickPosition()
                            cursorX = pinned?.first ?: gazeCursorX
                            cursorY = pinned?.second ?: gazeCursorY
                        }
                    }
                } else if (event.phase == com.aircontrol.gesture.model.PinchPhase.MOVE) {
                    cursorX = event.x
                    cursorY = event.y
                } else if (event.phase == com.aircontrol.gesture.model.PinchPhase.END &&
                    (actionDispatcher?.isDragActive == true)
                ) {
                    cursorX = event.x
                    cursorY = event.y
                } else {
                    val pinned = (cursorController as? com.aircontrol.control.CursorControllerImpl)
                        ?.pinnedClickPosition()
                    if (pinned != null) {
                        cursorX = pinned.first
                        cursorY = pinned.second
                    } else {
                        val smoothed = cursorSmoother.lastPosition
                        cursorX = smoothed?.first ?: event.anchoredX
                        cursorY = smoothed?.second ?: event.anchoredY
                        if (event.phase == com.aircontrol.gesture.model.PinchPhase.START) {
                            (cursorController as? com.aircontrol.control.CursorControllerImpl)
                                ?.pinClickPosition(cursorX, cursorY)
                        }
                    }
                }

                when (event.phase) {
                    com.aircontrol.gesture.model.PinchPhase.START -> {
                        freezeCursorBriefly(CURSOR_FREEZE_MS_PINCH)
                    }
                    com.aircontrol.gesture.model.PinchPhase.MOVE -> {
                        if (actionDispatcher?.isDragActive == true) {
                            unfreezeCursor()
                        }
                    }
                    com.aircontrol.gesture.model.PinchPhase.END -> {
                        unfreezeCursor()
                        (cursorController as? com.aircontrol.control.CursorControllerImpl)?.releaseClick()
                        (cursorController as? com.aircontrol.control.CursorControllerImpl)?.clearPinClick()
                        serviceScope.launch(Dispatchers.Main) { cursorOverlay?.setDragging(false) }
                    }
                }
            }
            is GestureEvent.Swipe -> {
                freezeCursorBriefly(CURSOR_FREEZE_MS_GESTURE)
                cursorX = cursorState?.x ?: 0f
                cursorY = cursorState?.y ?: 0f
            }
            is GestureEvent.PoseTriggered,
            is GestureEvent.CustomGestureTriggered,
            is GestureEvent.PalmHome -> {
                // Reduced freeze for discrete gestures (fix #30: 300ms → 80ms).
                freezeCursorBriefly(CURSOR_FREEZE_MS_GESTURE)
                cursorX = cursorState?.x ?: 0f
                cursorY = cursorState?.y ?: 0f
            }
            is GestureEvent.Armed -> {
                hapticChoreographer.play(HapticCue.ARMED, currentPreferences.hapticFeedback)
                cursorX = 0f; cursorY = 0f
            }
            is GestureEvent.Disarmed -> {
                hapticChoreographer.play(HapticCue.DISARMED, currentPreferences.hapticFeedback)
                cursorX = 0f; cursorY = 0f
            }
            is GestureEvent.CursorMoved -> return
        }

        // All synthetic actions (except NONE) are suppressed during calibration/setup flows
        // by ActionDispatcher.actionAllowed() so stray gestures cannot disrupt setup UI.
        val engineState = gestureDetector?.engineState?.value ?: return

        // Dispatch action. Path construction/geometry is done on Default; the
        // actual service.dispatchGesture() call runs on Main inside the dispatcher.
        val dispatcher = actionDispatcher ?: return
        // Fix A3 + C9: gaze-originated events map straight to screen pixels.
        // Pinch uses the modality latched at PinchPhase.START; other events read
        // cursorController's gaze coordinates whenever eye mode is active.
        val dispatchedWithGaze = when (event) {
            is GestureEvent.Pinch -> pinchLatchedEyeMode
            is GestureEvent.Swipe,
            is GestureEvent.PoseTriggered,
            is GestureEvent.CustomGestureTriggered,
            is GestureEvent.PalmHome ->
                currentPreferences.eyeTrackingEnabled &&
                    (currentPreferences.cursorEnabled || currentPreferences.blinkClickEnabled) &&
                    gazeTracking.value
            else -> false
        }
        if (event is GestureEvent.Pinch && event.phase == com.aircontrol.gesture.model.PinchPhase.END) {
            pinchLatchedEyeMode = false
        }
        if (event is GestureEvent.Swipe) {
            lastSwipeDispatchedAtMs = SystemClock.elapsedRealtime()
        }
        val dispatched = withContext(Dispatchers.Main) {
            dispatcher.dispatch(
                event, engineState, cursorX, cursorY, screenWidth, screenHeight,
                fromGaze = dispatchedWithGaze,
            )
        }

        // Update controller pressed state and feedback only for actions that actually dispatched.
        if (dispatched) {
            when (event) {
                is GestureEvent.Pinch -> when (event.phase) {
                    com.aircontrol.gesture.model.PinchPhase.START -> cursorController?.performClick()
                    com.aircontrol.gesture.model.PinchPhase.MOVE -> if (dispatcher.isDragActive) {
                        unfreezeCursor()
                        withContext(Dispatchers.Main) { cursorOverlay?.setDragging(true) }
                    }
                    com.aircontrol.gesture.model.PinchPhase.END -> cursorController?.show()
                }
                is GestureEvent.Swipe -> {
                    hapticChoreographer.play(HapticCue.SWIPE_THUD, currentPreferences.hapticFeedback)
                    withContext(Dispatchers.Main) { cursorOverlay?.flashSwipe(event.direction) }
                }
                else -> Unit
            }
        }
    }

    private fun freezeCursorBriefly(durationMs: Long) {
        isCursorFrozen = true
        cursorFreezeJob?.cancel()
        cursorFreezeJob = serviceScope.launch {
            delay(durationMs)
            isCursorFrozen = false
        }
    }

    private fun unfreezeCursor() {
        if (!isCursorFrozen) return
        cursorFreezeJob?.cancel()
        cursorFreezeJob = null
        isCursorFrozen = false
    }

    // ---------- Camera service helpers ----------

    /**
     * Ensures the tracking session is alive.
     *
     * Fix A-1 / A-2: this used to bail out whenever the AirControl activity was
     * not on screen ("camera start deferred until visible"), which meant that
     * after a lock/unlock — or after the system killed the camera service under
     * memory pressure — gestures stayed dead until the user manually opened the
     * app again. The camera service is now kept *running* and merely paused around
     * the screen state, so this path normally only has to resume the analyzer
     * (always allowed). A real background start is still attempted — needed after
     * a process kill — and retried with backoff if a strict OEM rejects it;
     * MainActivity.onResume remains the fast path while the app is visible.
     */
    private fun startCameraService(allowBackgroundStart: Boolean = false) {
        if (!currentPreferences.gesturesEnabled) return
        if (!cameraPermissionGranted() || keyguardLocked()) return
        if (cameraServiceManager?.isTracking() == true) {
            runCatching { cameraServiceManager?.resumeTracking() }
            cameraRetryAttempt = 0
            return
        }
        // On Android 14+ (API 34+), cold-starting a brand-new FOREGROUND_SERVICE_TYPE_CAMERA
        // while no Activity of this app is visible (e.g., while the user is in Android
        // Settings enabling the Accessibility Service) is rejected by the OS with a
        // SecurityException / ForegroundServiceStartNotAllowedException. Defer the cold
        // FGS creation until MainActivity is visible; resuming an already-running FGS
        // above remains allowed in the background.
        val requiresVisibleActivityForColdStart =
            android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
                com.aircontrol.camera.CameraService.serviceState.value.reason == "foreground-start-failed"
        if (!MainActivity.isVisible && (!allowBackgroundStart || requiresVisibleActivityForColdStart)) {
            if (!cameraDeferralLogged) {
                cameraDeferralLogged = true
                StageLog.failure(
                    StageLog.Stage.CAMERA_INIT_DEFERRED, COMPONENT,
                    "Activity not visible; camera FGS start deferred until Activity is visible (service itself is connected)",
                )
            }
            if (!requiresVisibleActivityForColdStart) {
                scheduleCameraRetry()
            }
            return
        }
        runCatching {
            cameraServiceManager?.startTracking()
            cameraRetryAttempt = 0
            cameraDeferralLogged = false
            Timber.i("Camera service start requested from accessibility service")
        }.onFailure { error ->
            StageLog.failure(StageLog.Stage.CAMERA_INIT_FOREGROUND, COMPONENT, "startTracking() rejected; retry scheduled", error)
            CrashGuard.report("camera start", error)
            scheduleCameraRetry()
        }
    }

    /** Retries a rejected camera start with backoff, a bounded number of times. */
    private fun scheduleCameraRetry() {
        if (cameraRetryAttempt >= CAMERA_MAX_RETRIES) return
        cameraRetryAttempt++
        val shift = (cameraRetryAttempt - 1).coerceAtMost(4)
        val retryDelayMs = CAMERA_RETRY_BASE_MS shl shift
        cameraRetryJob?.cancel()
        cameraRetryJob = serviceScope.launchGuarded("camera retry") {
            delay(retryDelayMs)
            if (currentPreferences.gesturesEnabled && cameraPermissionGranted() &&
                cameraServiceManager?.isTracking() != true) {
                startCameraService(allowBackgroundStart = true)
            }
        }
    }

    /**
     * Self-healing watchdog (Fix A-2). When Android stops the camera service — low
     * memory, OEM battery optimization, a native MediaPipe failure — nothing used
     * to bring it back, so the app looked "on" in Settings while doing nothing.
     * Every few seconds we compare the user's master switch with reality and
     * re-arm the session when they disagree.
     */
    private fun startCameraWatchdog() {
        if (cameraWatchdogJob != null) return
        cameraWatchdogJob = serviceScope.launchGuarded("camera watchdog", restart = true) {
            while (isActive) {
                delay(CAMERA_WATCHDOG_MS)
                // Perf audit P1/P11: one pure decision function replaces the
                // ad-hoc when-chain that attempted a revival on EVERY 5 s tick
                // while the Activity was invisible (startCameraService() then
                // no-oped) and logged a WARN each time — 30 attempt+defer pairs
                // per window in the 2026-09-07 logcat. The preconditions the
                // start path checks anyway (keyguard, exclusive user,
                // permission, visibility) are now evaluated BEFORE the attempt.
                val coldStartRequiresVisible =
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
                        com.aircontrol.camera.CameraService.serviceState.value.reason == "foreground-start-failed"
                val decision = CameraRevivePolicy.decide(
                    gesturesEnabled = currentPreferences.gesturesEnabled,
                    isTracking = cameraServiceManager?.isTracking() == true,
                    keyguardLocked = keyguardLocked(),
                    exclusiveCameraUser = cameraServiceManager?.autoReviveEnabled == false,
                    permissionGranted = cameraPermissionGranted(),
                    activityVisible = MainActivity.isVisible,
                    coldStartRequiresVisible = coldStartRequiresVisible,
                )
                when (decision) {
                    CameraRevivePolicy.Decision.REVIVE -> {
                        logWatchdogDecision(decision)
                        com.aircontrol.runtime.PerfTelemetry.recordWatchdogAction(
                            "revive", android.os.SystemClock.elapsedRealtime(),
                        )
                        startCameraService()
                    }
                    // Fix (verified critical #4): revive even with AirControl in
                    // the background (user in another app is when gestures are
                    // needed). The FGS start is attempted; a platform rejection
                    // is caught and retried with backoff.
                    CameraRevivePolicy.Decision.REVIVE_BACKGROUND -> {
                        logWatchdogDecision(decision)
                        com.aircontrol.runtime.PerfTelemetry.recordWatchdogAction(
                            "revive-background", android.os.SystemClock.elapsedRealtime(),
                        )
                        startCameraService(allowBackgroundStart = true)
                    }
                    CameraRevivePolicy.Decision.STOP_SERVICE -> stopCameraService()
                    else -> logWatchdogDecision(decision)
                }
            }
        }
    }

    /**
     * Rate-limited watchdog logging: emits when the decision changes or at
     * most once per [WATCHDOG_LOG_REPEAT_MS] while the same decision persists.
     * The old code logged a W+V pair every 5 s tick forever (WARN survives the
     * release log filter), which the perf audit proved to be the single
     * largest steady-state log source.
     */
    private fun logWatchdogDecision(decision: CameraRevivePolicy.Decision) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (decision == lastWatchdogLogged && now - lastWatchdogLogAtMs < WATCHDOG_LOG_REPEAT_MS) {
            return
        }
        lastWatchdogLogged = decision
        lastWatchdogLogAtMs = now
        when (decision) {
            CameraRevivePolicy.Decision.ALREADY_CONSISTENT -> Unit // steady state: never log
            CameraRevivePolicy.Decision.STOP_SERVICE ->
                Timber.i("Watchdog: gestures disabled while tracking — stopping the camera service")
            CameraRevivePolicy.Decision.REVIVE ->
                Timber.w("Watchdog: gestures enabled — reviving camera")
            CameraRevivePolicy.Decision.REVIVE_BACKGROUND ->
                Timber.w("Watchdog: gestures enabled while app is backgrounded — reviving camera")
            CameraRevivePolicy.Decision.DEFER_KEYGUARD ->
                Timber.v("Watchdog: camera start deferred (keyguard locked)")
            CameraRevivePolicy.Decision.SUPPRESS_EXCLUSIVE_USER ->
                Timber.v("Watchdog: camera revive suppressed (exclusive camera user)")
            CameraRevivePolicy.Decision.DEFER_PERMISSION ->
                Timber.v("Watchdog: camera restart deferred until permission is granted")
            CameraRevivePolicy.Decision.DEFER_NOT_VISIBLE ->
                Timber.v("Watchdog: camera start deferred (AirControl Activity not visible)")
        }
    }

    private fun keyguardLocked(): Boolean =
        cachedKeyguardLocked ||
            (getSystemService(KEYGUARD_SERVICE) as? android.app.KeyguardManager)?.isKeyguardLocked == true

    private fun stopCameraService() {
        runCatching {
            cameraServiceManager?.stopTracking()
            Timber.i("Camera service stop requested from accessibility service")
        }.onFailure { Timber.e(it, "Failed to stop camera service") }
    }

    // ---------- Overlays ----------

    private fun createOverlays() {
        val prefs = currentPreferences
        if (prefs.cursorEnabled) {
            cursorOverlay = CursorOverlay(this, screenWidth, screenHeight)
            attachHoverMonitor()
        }
        // Status pill defaults to OFF (fix #32). The overlay is only created when
        // the user enables it in settings.
        applyCursorSmoothing(prefs.cursorSmoothing)
    }

    private fun removeOverlays() {
        detachHoverMonitor()
        cursorOverlay?.remove()
        cursorOverlay = null
        statusOverlay?.remove()
        statusOverlay = null
    }

    /**
     * Native-like cursor (spec: CursorHoverMonitor wiring): every APPLIED
     * overlay position (≤60 Hz, main thread) feeds the rate-limited policy;
     * actual accessibility hit-tests run off-main, single-flight, and only
     * while the cursor is moving. Icon changes hop back to main and switch
     * the glyph without moving the hotspot. Must be called on the main thread
     * right after the overlay exists; paired with [detachHoverMonitor].
     */
    private fun attachHoverMonitor() {
        if (hoverMonitor != null || cursorOverlay == null) return
        val density = resources.displayMetrics.density
        hoverMonitor = CursorHoverMonitor(
            scope = serviceScope,
            policy = HoverResolvePolicy(
                moveThresholdPx = 4f * density,
                resolveIntervalMs = 65L,
            ),
            snapshotProvider = { x, y ->
                // Runs on Dispatchers.Default (binder calls are safe off-main).
                val windowList = windows ?: emptyList()
                cachedImeRect = findImeBounds(windowList)
                val snapshot = CursorHitTester.hitTest(windowList, x, y, packageName)
                cachedHoverTargetBounds = if (snapshot != null && snapshot.isEnabled &&
                    (snapshot.isClickable || snapshot.hasClickAction || snapshot.isEditable) &&
                    snapshot.hasValidBounds
                ) {
                    android.graphics.Rect(
                        snapshot.boundsLeft,
                        snapshot.boundsTop,
                        snapshot.boundsRight,
                        snapshot.boundsBottom,
                    )
                } else {
                    null
                }
                val stamp = buildContentStampFromWindows(windowList, x, y, snapshot)
                if (stamp != null) {
                    cachedContentStamp = stamp
                    cachedStampX = x
                    cachedStampY = y
                }
                snapshot
            },
            onIcon = { icon: CursorIcon ->
                cursorOverlay?.setCursorIcon(icon)
            },
            clockMs = { SystemClock.elapsedRealtime() },
            arrowHysteresisMs = 100L,
        )
        cursorOverlay?.onPositionApplied = { x, y ->
            hoverMonitor?.onCursorPosition(x, y, android.os.SystemClock.elapsedRealtime())
        }
    }

    private fun detachHoverMonitor() {
        cursorOverlay?.onPositionApplied = null
        hoverMonitor?.cancel()
        hoverMonitor = null
        cachedImeRect = null
        cachedHoverTargetBounds = null
        cachedContentStamp = null
    }

    /**
     * Combines the user's [com.aircontrol.data.model.CursorResponseProfile] (`INSTANT`, `BALANCED`,
     * `PRECISION`) with the fine "Cursor smoothing" slider.
     */
    private fun applyCursorSmoothing(
        smoothing: Int,
        profile: com.aircontrol.data.model.CursorResponseProfile = currentPreferences.cursorResponseProfile,
    ) {
        val s = smoothing.coerceIn(1, 100)
        // Slider scales around the selected response profile's baseline cutoff
        val sliderFactor = 1.45f - (s / 100f) * 0.85f
        baseMinCutoff = (profile.minCutoff * sliderFactor).coerceIn(MIN_SMOOTHING_CUTOFF, MAX_SMOOTHING_CUTOFF)
        currentCursorBeta = profile.beta
        val effectiveMinCutoff = lastAppliedMinCutoffHint ?: baseMinCutoff
        cursorSmoother.updateParams(
            minCutoff = effectiveMinCutoff,
            beta = currentCursorBeta,
            leadMs = profile.leadMs,
            deadZoneNormalized = profile.deadZoneNormalized,
        )
        // Eye mode uses its own profile-tuned One Euro parameters with faster derivative breakout.
        gazeCursorSmoother.updateParams(
            minCutoff = (profile.gazeMinCutoff * sliderFactor).coerceIn(0.45f, 2.8f),
            beta = profile.gazeBeta,
            leadMs = profile.gazeLeadMs,
            deadZoneNormalized = profile.gazeDeadZoneNormalized,
            dCutoff = GAZE_SMOOTHER_D_CUTOFF,
        )
    }

    /**
     * Requests one VSYNC-aligned application of the latest gaze target via Choreographer.
     * Called from the tracker coroutine, so it only schedules on main and never blocks.
     */
    private fun scheduleGazeFrame() {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            scheduleGazeChoreographerRunnable.run()
        } else {
            mainHandler.post(scheduleGazeChoreographerRunnable)
        }
    }

    /** Runs on the UI thread, once per VSYNC frame at most. */
    private fun applyLatestGazeTarget() {
        if (!currentPreferences.cursorEnabled) {
            gazeTransport.reset()
            return
        }
        val target = gazeTransport.consume() ?: return
        feedSmoothTarget(gazeSmootherState, target.first, target.second, directMapping = true)
        val ts = pendingGazeTimestampMs
        if (ts > 0L) {
            com.aircontrol.runtime.PerfTelemetry.recordCursorDispatched(ts, SystemClock.elapsedRealtime())
        }
    }

    /**
     * Requests one UI-frame application of the latest hand cursor target.
     */
    private fun scheduleHandFrame() {
        mainHandler.post {
            applyLatestHandTarget()
        }
    }

    /** Runs on the UI thread, once per frame at most. */
    private fun applyLatestHandTarget() {
        if (!currentPreferences.cursorEnabled) {
            handTransport.reset()
            return
        }
        val target = handTransport.consume() ?: return
        feedSmoothTarget(handSmootherState, target.first, target.second, directMapping = false)
    }

    /** Per-modality state for zero-latency VSYNC cursor dispatch. */
    private class SmoothOverlayState {
        @Volatile var targetX = 0.5f
        @Volatile var targetY = 0.5f
        var shownX = Float.NaN
        var shownY = Float.NaN
    }
    private val handSmootherState = SmoothOverlayState()
    private val gazeSmootherState = SmoothOverlayState()

    /**
     * Zero-Latency Direct Dispatch: pushes the target straight to [CursorOverlay.updatePosition],
     * which initializes translation BEFORE calling show() so the cursor never flashes at (0, 0).
     */
    private fun feedSmoothTarget(state: SmoothOverlayState, x: Float, y: Float, directMapping: Boolean) {
        state.targetX = x
        state.targetY = y
        state.shownX = x
        state.shownY = y
        val overlay = cursorOverlay ?: return
        if (!currentPreferences.cursorEnabled) return
        overlay.updatePosition(x, y, screenWidth, screenHeight, directMapping)
    }

    /**
     * Drops a queued gaze move when the cursor must stop moving (tracking lost, pause, overlay
     * hidden, pipeline stopped). Removes any pending Choreographer callback as well.
     */
    private fun cancelPendingGazeMove() {
        gazeTransport.reset()
        gazeFrameScheduled = false
        mainHandler.removeCallbacks(scheduleGazeChoreographerRunnable)
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            runCatching { android.view.Choreographer.getInstance().removeFrameCallback(gazeFrameCallback) }
        } else {
            mainHandler.post {
                runCatching { android.view.Choreographer.getInstance().removeFrameCallback(gazeFrameCallback) }
            }
        }
        gazeSmootherState.shownX = Float.NaN
        gazeSmootherState.shownY = Float.NaN
    }

    private fun cancelPendingHandMove() {
        handTransport.reset()
        handSmootherState.shownX = Float.NaN
        handSmootherState.shownY = Float.NaN
    }

    private fun gazeDiagnosticsSnapshot(): String? =
        if (BuildConfig.DEBUG) {
            faceTracker?.diagnostics?.maybeSnapshot(SystemClock.elapsedRealtime())
        } else {
            null
        }

    /** Debug surface for the gaze ring buffer (see [GazeDiagnostics]). */
    internal fun debugGazeSamples(): List<com.aircontrol.tracking.GazeDiagnostics.Sample> =
        faceTracker?.diagnostics?.recent() ?: emptyList()

    /**
     * Raw camera gaze ([GazePointSpace.CAMERA_RAW]) → screen-normalized.
     */
    private fun mapGazeToDisplay(gx: Float, gy: Float): Pair<Float, Float> {
        if (gazeCalibration.isCalibrated) return gazeCalibration.map(gx, gy)
        val gain = 1.2f + (currentPreferences.gazeSensitivity / 100f) * 1.3f
        var screenX = 0.5f + (gx - 0.5f) * gain
        if (currentPreferences.gazeInvertX) screenX = 1f - screenX
        val screenY = 0.5f + (gy - 0.5f) * gain
        return screenX.coerceIn(0f, 1f) to screenY.coerceIn(0f, 1f)
    }

    /**
     * Smooth C1-continuous outer-edge expansion: leaves the central 30% completely
     * linear while gently boosting reach near the edges/corners.
     */
    private fun expandAxisSmooth(v: Float, boost: Float, deadRadius: Float = 0.15f): Float {
        val d = v - 0.5f
        val span = (0.5f - deadRadius).coerceAtLeast(0.1f)
        val t = ((kotlin.math.abs(d) - deadRadius) / span).coerceIn(0f, 1f)
        return (0.5f + d * (1f + boost * t * t)).coerceIn(0f, 1f)
    }

    /**
     * Personalized models are trained on inner [0.1..0.9] targets; a gentle outer
     * ramp makes true screen corners reachable without head strain.
     */
    private fun expandPersonalizedCorners(x: Float, y: Float): Pair<Float, Float> =
        expandAxisSmooth(x, boost = 0.08f) to expandAxisSmooth(y, boost = 0.08f)

    /**
     * Subtle magnetic pull toward compact enabled clickable targets cached by
     * [CursorHoverMonitor] (zero extra Binder IPC). Only engages within 18dp of the
     * target bounds and never locks the user in place.
     */
    private fun applyTargetGravity(normX: Float, normY: Float): Pair<Float, Float> {
        val rect = cachedHoverTargetBounds ?: return normX to normY
        if (screenWidth <= 0 || screenHeight <= 0) return normX to normY
        val density = resources.displayMetrics.density
        val maxW = 220f * density
        val maxH = 120f * density
        if (rect.width() > maxW || rect.height() > maxH) return normX to normY
        val px = normX * screenWidth
        val py = normY * screenHeight
        val pad = 18f * density
        if (px < rect.left - pad || px > rect.right + pad || py < rect.top - pad || py > rect.bottom + pad) {
            return normX to normY
        }
        val cx = rect.exactCenterX()
        val cy = rect.exactCenterY()
        val dx = cx - px
        val dy = cy - py
        val maxPullDist = kotlin.math.max(rect.width(), rect.height()) * 0.5f + pad
        if (maxPullDist <= 1f) return normX to normY
        val dist = kotlin.math.hypot(dx, dy)
        val weight = (1f - (dist / maxPullDist)).coerceIn(0f, 1f)
        val pull = TARGET_GRAVITY_STRENGTH * weight
        val outX = ((px + dx * pull) / screenWidth).coerceIn(0f, 1f)
        val outY = ((py + dy * pull) / screenHeight).coerceIn(0f, 1f)
        return outX to outY
    }

    private fun maybeNudgeDriftTowardHoverTarget(tapNormX: Float, tapNormY: Float) {
        val rect = cachedHoverTargetBounds ?: return
        if (screenWidth <= 0 || screenHeight <= 0) return
        val density = resources.displayMetrics.density
        if (rect.width() > 160f * density || rect.height() > 96f * density) return
        val px = tapNormX * screenWidth
        val py = tapNormY * screenHeight
        if (!rect.contains(px.toInt(), py.toInt())) return
        val cx = (rect.exactCenterX() / screenWidth).coerceIn(0f, 1f)
        val cy = (rect.exactCenterY() / screenHeight).coerceIn(0f, 1f)
        adjustGazeDrift(cx, cy, tapNormX, tapNormY)
    }

    /**
     * Dynamic Auto-Re-anchoring: gently adapts posture drift offset on confirmed taps.
     */
    private fun adjustGazeDrift(targetX: Float, targetY: Float, currentX: Float, currentY: Float) {
        if (!targetX.isFinite() || !targetY.isFinite() || !currentX.isFinite() || !currentY.isFinite()) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastAnchorAdjustMs < 600L) return
        lastAnchorAdjustMs = now
        val deltaX = (targetX - currentX).coerceIn(-0.04f, 0.04f)
        val deltaY = (targetY - currentY).coerceIn(-0.04f, 0.04f)
        gazeDriftOffsetX = (gazeDriftOffsetX * 0.90f + deltaX * 0.10f).coerceIn(-0.06f, 0.06f)
        gazeDriftOffsetY = (gazeDriftOffsetY * 0.90f + deltaY * 0.10f).coerceIn(-0.06f, 0.06f)
    }

    /**
     * C1-continuous parallax compensation + soft edge reach assist for uncalibrated ratios.
     * Skipped automatically whenever affine or personalized calibration is active.
     */
    private fun applyGazeParallaxCorrection(x: Float, y: Float): Pair<Float, Float> {
        val expandedX = expandAxisSmooth(x, boost = 0.12f, deadRadius = 0f)

        val correctedY = when {
            y > 0.45f -> {
                val t = ((y - 0.45f) / 0.55f).coerceIn(0f, 1f)
                0.45f + (y - 0.45f) * (1.0f + 0.28f * t * t)
            }
            y < 0.20f -> {
                val t = ((0.20f - y) / 0.20f).coerceIn(0f, 1f)
                0.20f - (0.20f - y) * (1.0f + 0.12f * t * t)
            }
            else -> y
        }.coerceIn(0f, 1f)

        // Gentle edge assist (3% margin, 0.35 min slope) helps reach edges without sticking.
        val edgeMargin = 0.03f
        val magX = softEdgeAssist(expandedX, edgeMargin)
        val magY = softEdgeAssist(correctedY, edgeMargin)

        val driftedX = (magX + gazeDriftOffsetX).coerceIn(0f, 1f)
        val driftedY = (magY + gazeDriftOffsetY).coerceIn(0f, 1f)
        return driftedX to driftedY
    }

    private fun softEdgeAssist(value: Float, margin: Float): Float = when {
        value < margin -> {
            val ratio = (value / margin).coerceIn(0f, 1f)
            value * (ratio * 0.65f + 0.35f)
        }
        value > 1f - margin -> {
            val fromEdge = (1f - value).coerceAtLeast(0f)
            val ratio = (fromEdge / margin).coerceIn(0f, 1f)
            1f - fromEdge * (ratio * 0.65f + 0.35f)
        }
        else -> value
    }

    private fun postDwellProgress(progress: Float) {
        val clamped = progress.coerceIn(0f, 1f)
        if (clamped == 0f && lastSentDwellProgress == 0f) return
        lastSentDwellProgress = clamped
        pendingDwellProgress = clamped
        mainHandler.removeCallbacks(dwellProgressRunnable)
        mainHandler.post(dwellProgressRunnable)
    }

    /**
     * Fix #59: resetDwellState must set dwellFired to FALSE so future dwells can
     * fire; also resets anchor/spike state and sets a short cooldown before gaze
     * dwell may auto-rearm.
     */
    private fun resetDwellState() {
        synchronized(dwellStateLock) {
            dwellFired = false
            dwellRearmRequired = false
            dwellMidHapticFired = false
            stationarySinceMs = 0L
            dwellMovingTravel = 0f
            fixationDwellAllowed = false
            dwellContentStamp = null
            dwellAnchorX = Float.NaN
            dwellAnchorY = Float.NaN
            gazeDwellSpikeFrames = 0
            dwellResetCooldownUntilMs = SystemClock.elapsedRealtime() + DWELL_RESET_COOLDOWN_MS
        }
        postDwellProgress(0f)
    }

    /**
     * Anchor-based dwell/stillness tracker with dp-scaled circular radius, 2-frame
     * gaze spike grace, cached IME checks (zero per-frame Binder IPC), and clean
     * auto-rearm after cancellations.
     */
    private fun handleCursorStillness(x: Float, y: Float, timestampMs: Long, isGaze: Boolean = false) {
        if (!x.isFinite() || !y.isFinite() || screenWidth <= 0 || screenHeight <= 0) return
        val density = resources.displayMetrics.density
        val dist: Float
        val anchorDistPx: Float
        val effectiveThresholdPx: Float
        val becameMoving: Boolean
        val shouldResetHover: Boolean
        synchronized(dwellStateLock) {
            val prevX = lastCursorX
            val prevY = lastCursorY
            dist = kotlin.math.hypot(x - prevX, y - prevY)
            lastCursorX = x
            lastCursorY = y

            if (dwellAnchorX.isNaN() || dwellAnchorY.isNaN()) {
                dwellAnchorX = x
                dwellAnchorY = y
            }
            anchorDistPx = kotlin.math.hypot((x - dwellAnchorX) * screenWidth, (y - dwellAnchorY) * screenHeight)
            effectiveThresholdPx = if (isGaze) {
                val isUnderway = stationarySinceMs > 0L && (timestampMs - stationarySinceMs) > 150L
                val radiusDp = if (isUnderway) 26f else 22f
                radiusDp * density
            } else {
                STATIONARY_THRESHOLD * ((screenHeight + screenWidth) / 2f)
            }

            if (anchorDistPx > effectiveThresholdPx) {
                if (isGaze && stationarySinceMs > 0L && gazeDwellSpikeFrames < GAZE_DWELL_SPIKE_GRACE_FRAMES) {
                    // Allow up to 2 transient jitter frames without wiping dwell progress.
                    gazeDwellSpikeFrames++
                    return
                }
                gazeDwellSpikeFrames = 0
                shouldResetHover = hoverActive
                if (hoverActive) hoverActive = false
                dwellAnchorX = x
                dwellAnchorY = y
                stationarySinceMs = timestampMs
                dwellMidHapticFired = false
                dwellMovingTravel += dist
                if (dwellFired || dwellRearmRequired) {
                    val fireDist = kotlin.math.hypot(x - dwellFireX, y - dwellFireY)
                    if (fireDist >= DWELL_REARM_RADIUS) {
                        dwellFired = false
                        dwellRearmRequired = false
                    }
                }
                becameMoving = true
            } else {
                gazeDwellSpikeFrames = 0
                shouldResetHover = false
                becameMoving = false
            }
        }

        if (becameMoving) {
            if (shouldResetHover) {
                mainHandler.post { cursorOverlay?.resetHover() }
            }
            postDwellProgress(0f)
            return
        }

        val needsContentStamp: Boolean
        synchronized(dwellStateLock) {
            needsContentStamp = stationarySinceMs == 0L
            if (needsContentStamp) {
                stationarySinceMs = timestampMs
                dwellAnchorX = x
                dwellAnchorY = y
                dwellMidHapticFired = false
            }
            val nowMs = SystemClock.elapsedRealtime()
            if (dwellMovingTravel > 0f) {
                val movedEnough = !isGaze || dwellMovingTravel >= GAZE_DELIBERATE_SACCADE_MIN
                if (movedEnough) {
                    fixationDwellAllowed = true
                }
                dwellMovingTravel = 0f
            } else if (!fixationDwellAllowed && !dwellRearmRequired && nowMs >= dwellResetCooldownUntilMs) {
                // Auto-rearm cleanly after cancel/blink/IME resets once cooldown has elapsed.
                fixationDwellAllowed = true
            }
        }
        val pxNow = if (isGaze) (x * screenWidth) else ActionDispatcher.normalizeToScreenX(x, screenWidth)
        val pyNow = if (isGaze) (y * screenHeight) else ActionDispatcher.normalizeToScreenY(y, screenHeight, screenWidth)
        if (needsContentStamp && currentPreferences.dwellEnabled) {
            val stamp = cachedStampNear(pxNow, pyNow) ?: contentStampAt(x, y, isGaze)
            synchronized(dwellStateLock) {
                dwellContentStamp = stamp
            }
        }

        val stillMs = synchronized(dwellStateLock) { timestampMs - stationarySinceMs }

        if (isCursorOverCachedKeyboardPixels(pxNow, pyNow)) {
            val resetHoverNow = synchronized(dwellStateLock) {
                val wasHover = hoverActive
                hoverActive = false
                wasHover
            }
            if (resetHoverNow) {
                mainHandler.post { cursorOverlay?.resetHover() }
            }
            resetDwellState()
            postDwellProgress(0f)
            return
        }

        // Fix (verified E5): content moved under the stationary cursor during the dwell.
        val (initialStamp, alreadyFired, dwellAllowed) = synchronized(dwellStateLock) {
            Triple(dwellContentStamp, dwellFired, fixationDwellAllowed)
        }
        if (currentPreferences.gesturesEnabled && currentPreferences.dwellEnabled &&
            !alreadyFired && dwellAllowed &&
            stationarySinceMs > 0L && stillMs >= currentPreferences.dwellDurationMs - 50L
        ) {
            val currentStamp = contentStampAt(x, y, isGaze)
            if (currentStamp != null && initialStamp != null && currentStamp != initialStamp) {
                Timber.d("Dwell cancelled: content changed under the cursor")
                recordBlockReason(BlockReason.DWELL_CONTENT_CHANGED)
                resetDwellState()
                return
            }
        }

        val shouldNotifyHover = synchronized(dwellStateLock) {
            if (!hoverActive && stillMs >= HOVER_AFTER_MS) {
                hoverActive = true
                true
            } else {
                false
            }
        }
        if (shouldNotifyHover) {
            mainHandler.post { cursorOverlay?.notifyHover() }
        }

        val fireNow: Boolean
        val progressToShow: Float?
        val playMidHaptic: Boolean
        synchronized(dwellStateLock) {
            if (currentPreferences.gesturesEnabled && currentPreferences.dwellEnabled && !dwellFired &&
                fixationDwellAllowed && stillMs >= currentPreferences.dwellDurationMs
            ) {
                dwellFired = true
                dwellRearmRequired = true
                dwellFireX = x
                dwellFireY = y
                dwellMidHapticFired = false
                fireNow = true
                progressToShow = null
                playMidHaptic = false
            } else if (currentPreferences.gesturesEnabled && currentPreferences.dwellEnabled && !dwellFired &&
                fixationDwellAllowed
            ) {
                val progress = (stillMs.toFloat() / currentPreferences.dwellDurationMs).coerceIn(0f, 1f)
                fireNow = false
                playMidHaptic = progress >= 0.5f && !dwellMidHapticFired
                if (playMidHaptic) dwellMidHapticFired = true
                progressToShow = progress
            } else {
                fireNow = false
                playMidHaptic = false
                progressToShow = null
            }
        }

        if (fireNow) {
            actionDispatcher?.dispatchDwellTap(x, y, screenWidth, screenHeight, fromGaze = isGaze)
            postDwellProgress(0f)
        } else if (progressToShow != null) {
            if (playMidHaptic) performDwellHaptic(isClick = false)
            val uiNow = SystemClock.elapsedRealtime()
            if (uiNow - lastDwellUiUpdateMs >= 33L) {
                lastDwellUiUpdateMs = uiNow
                postDwellProgress(progressToShow)
            }
        }
    }

    /** Zero-IPC check against the IME bounds cached by [CursorHoverMonitor] off-main. */
    private fun isCursorOverCachedKeyboardPixels(pxIn: Float, pyIn: Float): Boolean {
        if (!pxIn.isFinite() || !pyIn.isFinite()) return false
        val imeRect = cachedImeRect ?: return false
        return imeRect.contains(pxIn.toInt(), pyIn.toInt())
    }

    private fun findImeBounds(windowList: List<android.view.accessibility.AccessibilityWindowInfo?>): android.graphics.Rect? {
        return try {
            val rect = android.graphics.Rect()
            for (i in 0 until windowList.size) {
                val window = windowList[i] ?: continue
                if (window.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                    window.getBoundsInScreen(rect)
                    if (!rect.isEmpty) return rect
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun cachedStampNear(px: Float, py: Float): String? {
        val stamp = cachedContentStamp ?: return null
        val sx = cachedStampX
        val sy = cachedStampY
        if (sx.isNaN() || sy.isNaN()) return null
        val radius = 24f * resources.displayMetrics.density
        return if (kotlin.math.hypot(px - sx, py - sy) <= radius) stamp else null
    }

    private fun buildContentStampFromWindows(
        list: List<android.view.accessibility.AccessibilityWindowInfo?>,
        px: Float,
        py: Float,
        node: com.aircontrol.accessibility.cursor.CursorNodeSnapshot?,
    ): String? {
        return try {
            val rect = android.graphics.Rect()
            var windowPart = ""
            for (w in list) {
                w ?: continue
                if (w.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY ||
                    w.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_MAGNIFICATION_OVERLAY
                ) continue
                w.getBoundsInScreen(rect)
                if (rect.contains(px.toInt(), py.toInt())) {
                    val root = w.root
                    try {
                        windowPart = "${root?.packageName ?: ""}|${w.type}|$rect|${root?.childCount ?: -1}"
                    } finally {
                        if (root != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                            @Suppress("DEPRECATION")
                            root.recycle()
                        }
                    }
                    break
                }
            }
            if (windowPart.isEmpty()) return null
            "$windowPart#${node?.className}#${node?.isClickable}#${node?.hasClickAction}#${node?.isEditable}"
        } catch (_: Exception) {
            null
        }
    }

    private fun contentStampAt(normX: Float, normY: Float, isGaze: Boolean): String? {
        if (!normX.isFinite() || !normY.isFinite() || screenWidth <= 0 || screenHeight <= 0) return null
        val px = if (isGaze) (normX * screenWidth)
        else ActionDispatcher.normalizeToScreenX(normX, screenWidth)
        val py = if (isGaze) (normY * screenHeight)
        else ActionDispatcher.normalizeToScreenY(normY, screenHeight, screenWidth)
        return try {
            val list = windows ?: return null
            val node = CursorHitTester.hitTest(list, px, py, packageName)
            buildContentStampFromWindows(list, px, py, node)
        } catch (_: Exception) {
            null
        }
    }

    // ---------- Screen metrics ----------

    private fun updateScreenMetrics() {
        val windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // AccessibilityService.dispatchGesture uses raw display coordinates.
            // Do NOT subtract system-bar insets (fix #1).
            val metrics = windowManager.currentWindowMetrics
            screenWidth = metrics.bounds.width()
            screenHeight = metrics.bounds.height()
        } else {
            val metrics = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            screenWidth = metrics.widthPixels
            screenHeight = metrics.heightPixels
        }
        Timber.d("Screen metrics updated: %dx%d", screenWidth, screenHeight)
    }

    // ---------- Screen state receiver ----------

    private fun registerScreenStateReceiver() {
        if (isReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(
            this, screenReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        isReceiverRegistered = true
    }

    private fun unregisterScreenStateReceiver() {
        if (!isReceiverRegistered) return
        runCatching { unregisterReceiver(screenReceiver) }
        isReceiverRegistered = false
    }

    companion object {
        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        private val _gazeTracking = MutableStateFlow(false)
        val gazeTracking: StateFlow<Boolean> = _gazeTracking.asStateFlow()

        fun setGazeTracking(detected: Boolean) {
            if (_gazeTracking.value != detected) _gazeTracking.value = detected
        }

        private fun publishConnectionState(connected: Boolean) {
            _isConnected.value = connected
        }

        private const val CURSOR_FREEZE_MS_GESTURE = 80L
        private const val CURSOR_FREEZE_MS_PINCH = 350L

        private const val DEFAULT_CURSOR_SMOOTHER_MIN_CUTOFF = 1.3f
        private const val DEFAULT_CURSOR_SMOOTHER_BETA = 4.5f

        private const val MIN_SMOOTHING_CUTOFF = 0.5f
        private const val MAX_SMOOTHING_CUTOFF = 4.0f

        private const val CAMERA_WATCHDOG_MS = 5_000L
        private const val CAMERA_RETRY_BASE_MS = 2_000L
        private const val CAMERA_MAX_RETRIES = 6

        private const val WATCHDOG_LOG_REPEAT_MS = 60_000L

        private const val INJECTION_RETRY_MS = 1_500L
        private const val COMPONENT = "GestureControlAccessibilityService"
        private const val INJECTION_MAX_RETRIES = 4

        private const val STATIONARY_THRESHOLD = 0.008f
        private const val HOVER_AFTER_MS = 150L

        private const val GAZE_SMOOTHER_D_CUTOFF = 2.0f
        private const val TARGET_GRAVITY_STRENGTH = 0.35f

        private const val GAZE_HIDE_MISS_FRAMES = 4
        private const val GAZE_REACQUIRE_PRIME_FRAMES = 2
        private const val BLINK_INTENT_STILLNESS_MS = 90L
        private const val GAZE_MOVE_EPSILON = 0.008f
        private const val PRE_BLINK_LOOKBACK_MS = 130L
        private const val MAX_HISTORY_AGE_MS = 250L

        private const val GAZE_DWELL_STABLE_MS = 500L
        private const val GAZE_DELIBERATE_SACCADE_MIN = 0.02f
        private const val GAZE_DWELL_SPIKE_GRACE_FRAMES = 2
        private const val DWELL_RESET_COOLDOWN_MS = 250L
        private const val DWELL_REARM_RADIUS = 0.03f
    }
}
