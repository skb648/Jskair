package com.aircontrol.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import com.aircontrol.data.model.CustomGesture
import com.aircontrol.data.model.CustomGestureDirection
import com.aircontrol.data.model.CustomGesturePose
import com.aircontrol.data.model.CustomGestureTrigger
import com.aircontrol.data.model.FingerType
import com.aircontrol.data.model.UserPreferences
import com.aircontrol.data.repository.SettingsRepository
import com.aircontrol.gesture.model.GestureEngineState
import com.aircontrol.gesture.model.GestureEvent
import com.aircontrol.gesture.model.PinchPhase
import com.aircontrol.gesture.model.Pose
import com.aircontrol.gesture.model.SwipeDirection
import com.aircontrol.ui.Suppression
import com.aircontrol.util.CrashGuard
import com.aircontrol.util.collectGuarded
import com.aircontrol.util.launchGuarded
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import timber.log.Timber
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Gesture action mapping configuration.
 * Maps gesture types to their system actions.
 * Persisted per-user so gesture assignments are customizable.
 */
enum class GestureAction {
    NONE,
    SCROLL_UP,
    SCROLL_DOWN,
    SCROLL_LEFT,
    SCROLL_RIGHT,
    BACK,
    HOME,
    RECENTS,
    NOTIFICATIONS,
    QUICK_SETTINGS,
    VOLUME_UP,
    VOLUME_DOWN,
    MEDIA_PLAY_PAUSE,
    SCREENSHOT,
    LOCK_SCREEN,
    TAP,
    DOUBLE_TAP,
    LONG_PRESS,
    DRAG,
}

/**
 * Maps GestureEvent → system actions using the user's gesture configuration.
 *
 * Lifecycle:
 * - [attachService] / [detachService] bind/unbind the dispatcher to the
 *   accessibility service instance. Settings collectors are started on attach
 *   and cancelled on detach, so toggling the accessibility service off/on
 *   correctly re-subscribes to preferences.
 */
@Singleton
class ActionDispatcher @Inject constructor(
    private val settingsRepository: SettingsRepository,
) {
    @Volatile
    var onGestureDispatched: ((String) -> Unit)? = null

    private val _dispatchedEvents = MutableSharedFlow<String>(
        extraBufferCapacity = 32,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )
    val dispatchedEvents: SharedFlow<String> = _dispatchedEvents.asSharedFlow()

    private val stateLock = Any()
    private var serviceScope: CoroutineScope? = null
    private val settingsJobs = mutableListOf<Job>()
    @Volatile
    private var accessibilityServiceRef = WeakReference<AccessibilityService>(null)
    @Volatile
    private var audioManager: AudioManager? = null
    @Volatile
    private var currentPreferences = UserPreferences()

    private val gestureMapRef = java.util.concurrent.atomic.AtomicReference(
        ConcurrentHashMap<String, GestureAction>()
    )

    private val gestureMap: ConcurrentHashMap<String, GestureAction>
        get() = gestureMapRef.get() ?: buildDefaultMap()

    companion object {
        private const val MAX_RETRIES = 1
        private const val SCROLL_DURATION_MS = 180L
        private const val TAP_DURATION_MS = 45L
        private const val LONG_PRESS_DURATION_MS = 500L
        private const val DOUBLE_TAP_GAP_MS = 100L
        private const val INTENTIONAL_PINCH_HOLD_MS = 80L
        private const val MIN_MOVING_PINCH_VELOCITY = 0.55f
        private const val MAX_MOVING_PINCH_VELOCITY = 1.10f
        private const val TAP_PATH_DISPLACEMENT_PX = 3f
        private const val DRAG_STEP_DURATION_MS = 52L
        private const val DRAG_END_DURATION_MS = 24L
        private const val HAPTIC_TICK_MS = 15L
        private const val MAX_DRAG_STEP_FRACTION = 0.22f
        private const val DRAG_START_SLOP_FRACTION = 0.025f
        private const val MIN_DRAG_START_SLOP_PX = 12f

        const val KEY_SWIPE_LEFT = "swipe_left"
        const val KEY_SWIPE_RIGHT = "swipe_right"
        const val KEY_SWIPE_UP = "swipe_up"
        const val KEY_SWIPE_DOWN = "swipe_down"
        const val KEY_POSE_PINCH = "pose_pinch"
        const val KEY_POSE_POINTING = "pose_pointing"
        const val KEY_POSE_VICTORY = "pose_victory"
        const val KEY_POSE_THUMB_UP = "pose_thumb_up"
        const val KEY_POSE_THUMB_DOWN = "pose_thumb_down"
        const val KEY_POSE_THREE_FINGERS = "pose_three_fingers"
        const val KEY_POSE_PINCH_HOLD = "pose_pinch_hold"
        const val KEY_PALM_HOME = "palm_home"

        const val TAP_OWNER_HAND = "hand_gesture"
        const val TAP_OWNER_BLINK = "blink"
        const val TAP_OWNER_GAZE_DWELL = "gaze_dwell"
        const val TAP_OWNER_HAND_DWELL = "hand_dwell"

        @Volatile private var cursorGain = 0.5f
        @Volatile private var sitBackModeEnabled = false
        @Volatile private var invertScrollDirection = false

        fun setInvertScrollDirection(invert: Boolean) {
            invertScrollDirection = invert
        }

        const val EDGE_ACCEL_COEFF = 0.16f
        const val SIDE_MARGIN = 0.08f
        const val TOP_DEAD_ZONE = 0.06f
        const val TOP_DEAD_ZONE_SIT_BACK = 0.03f

        // Keep [0, 1] fully reachable even at cursorGain=0 (1.0x); higher gain speeds reach up to 1.75x.
        private fun pointerGainFactor(): Float = 1.0f + cursorGain.coerceIn(0f, 1f) * 0.75f

        fun normalizeDirect(norm: Float, screenDim: Int): Float =
            if (screenDim <= 0 || !norm.isFinite()) 0f else norm.coerceIn(0f, 1f) * screenDim

        private fun applyEdgeAcceleration(norm: Float): Float {
            val u = ((norm - 0.5f) * 2f).coerceIn(-1f, 1f)
            val absU = kotlin.math.abs(u)
            val accelerated = absU + EDGE_ACCEL_COEFF * absU * absU * absU
            val res = kotlin.math.sign(u) * accelerated
            return (0.5f + res * 0.5f).coerceIn(0f, 1f)
        }

        fun normalizeToScreenX(normX: Float, screenWidth: Int): Float {
            if (screenWidth <= 0 || !normX.isFinite()) return 0f
            val margin = SIDE_MARGIN
            val active = 1.0f - 2f * margin
            val clamped = normX.coerceIn(0f, 1f)
            val mapped = ((clamped - margin) / active).coerceIn(0f, 1f)
            val accelerated = applyEdgeAcceleration(mapped)
            val amplified = 0.5f + (accelerated - 0.5f) * pointerGainFactor()
            return amplified.coerceIn(0f, 1f) * screenWidth
        }

        fun normalizeToScreenY(normY: Float, screenHeight: Int, screenWidth: Int = 0): Float {
            if (screenHeight <= 0 || !normY.isFinite()) return 0f
            val topDeadZone = if (sitBackModeEnabled) TOP_DEAD_ZONE_SIT_BACK else TOP_DEAD_ZONE
            val active = 1.0f - topDeadZone
            val clamped = normY.coerceIn(0f, 1f)
            val mapped = ((clamped - topDeadZone) / active).coerceIn(0f, 1f)
            val accelerated = applyEdgeAcceleration(mapped)
            // Keep full [0, 1] vertical reach on portrait phones (previously an
            // aspectCorrection factor shrunk Y to ~[0.14, 0.86] at default gain).
            val amplified = 0.5f + (accelerated - 0.5f) * pointerGainFactor()
            return amplified.coerceIn(0f, 1f) * screenHeight
        }

        fun setCursorMapping(cursorGainPercent: Int, sitBackMode: Boolean) {
            cursorGain = cursorGainPercent.coerceIn(0, 100) / 100f
            sitBackModeEnabled = sitBackMode
        }

        val FINGERS_PER_POSE: Map<Pose, Set<FingerType>> = mapOf(
            Pose.OPEN_PALM to setOf(FingerType.THUMB, FingerType.INDEX, FingerType.MIDDLE, FingerType.RING, FingerType.PINKY),
            Pose.FOUR_FINGERS to setOf(FingerType.INDEX, FingerType.MIDDLE, FingerType.RING, FingerType.PINKY),
            Pose.THREE_FINGERS to setOf(FingerType.INDEX, FingerType.MIDDLE, FingerType.RING),
            Pose.VICTORY to setOf(FingerType.INDEX, FingerType.MIDDLE),
            Pose.POINTING to setOf(FingerType.INDEX),
            Pose.THUMB_UP to setOf(FingerType.THUMB),
            Pose.THUMB_DOWN to setOf(FingerType.THUMB),
            Pose.PINCH to emptySet(),
            Pose.FIST to emptySet(),
        )

        /**
         * Scroll stroke that can never be read as a system navigation gesture.
         *
         * Root cause of "auto back / goes Home": scroll strokes started at the cursor, clamped
         * only 6% from the edge. With the cursor near a side edge, a horizontal scroll began
         * inside Android's Back gesture zone; near the bottom, SCROLL_UP began in the Home
         * gesture zone. Strokes now always start in the middle of the screen.
         * Returns [startX, startY, endX, endY] in pixels.
         */
        internal fun safeScrollPath(
            x: Float,
            y: Float,
            dx: Float,
            dy: Float,
            screenWidth: Int,
            screenHeight: Int,
            distanceScale: Float = 1f,
        ): FloatArray {
            val w = screenWidth.toFloat().coerceAtLeast(1f)
            val h = screenHeight.toFloat().coerceAtLeast(1f)
            val scale = if (distanceScale.isFinite()) distanceScale.coerceIn(0.65f, 1.55f) else 1f
            val startX = x.coerceIn(w * SCROLL_START_MIN_X, w * (1f - SCROLL_START_MIN_X))
            val startY = y.coerceIn(h * SCROLL_START_MIN_Y, h * SCROLL_START_MAX_Y)
            val endX = (startX + dx * w * 0.40f * scale).coerceIn(w * 0.06f, w * 0.94f)
            val endY = (startY + dy * h * 0.42f * scale).coerceIn(h * 0.10f, h * 0.88f)
            return floatArrayOf(startX, startY, endX, endY)
        }

        /**
         * Maps swipe peak velocity (palm-widths/sec) to (distanceScale, durationMs) so
         * gentle flicks nudge smoothly and fast flicks carry brisk momentum.
         * Returns (1.0f, SCROLL_DURATION_MS) when velocity is absent/invalid.
         */
        internal fun computeScrollPhysics(peakVelocity: Float): Pair<Float, Long> {
            if (!peakVelocity.isFinite() || peakVelocity <= 0f) {
                return 1f to SCROLL_DURATION_MS
            }
            val t = ((peakVelocity - 1.5f) / 5.0f).coerceIn(0f, 1f)
            val distanceScale = 0.82f + t * 0.63f // 0.82x gentle .. 1.45x fast flick
            val durationMs = (215f - t * 90f).toLong().coerceIn(120L, 240L) // 215ms .. 125ms
            return distanceScale to durationMs
        }

        /** Moves a touch-down point out of the system Back/Home/notification gesture zones. */
        internal fun safeGestureStart(
            x: Float,
            y: Float,
            screenWidth: Int,
            screenHeight: Int,
            density: Float,
        ): FloatArray {
            val w = screenWidth.toFloat().coerceAtLeast(1f)
            val h = screenHeight.toFloat().coerceAtLeast(1f)
            val side = maxOf(SIDE_GESTURE_ZONE_DP * density, w * 0.06f).coerceAtMost(w * 0.25f)
            val top = maxOf(TOP_GESTURE_ZONE_DP * density, h * 0.03f).coerceAtMost(h * 0.2f)
            val bottom = maxOf(BOTTOM_GESTURE_ZONE_DP * density, h * 0.05f).coerceAtMost(h * 0.2f)
            return floatArrayOf(x.coerceIn(side, w - side), y.coerceIn(top, h - bottom))
        }

        private const val SCROLL_START_MIN_X = 0.25f
        private const val SCROLL_START_MIN_Y = 0.25f
        private const val SCROLL_START_MAX_Y = 0.70f
        // Android's back gesture zone is up to ~40 dp at the highest sensitivity.
        private const val SIDE_GESTURE_ZONE_DP = 48f
        private const val TOP_GESTURE_ZONE_DP = 32f
        private const val BOTTOM_GESTURE_ZONE_DP = 64f

        fun buildDefaultMap(): ConcurrentHashMap<String, GestureAction> {
            val defaultMap = ConcurrentHashMap<String, GestureAction>()
            defaultMap[KEY_SWIPE_LEFT] = GestureAction.SCROLL_LEFT
            defaultMap[KEY_SWIPE_RIGHT] = GestureAction.SCROLL_RIGHT
            defaultMap[KEY_SWIPE_UP] = GestureAction.SCROLL_UP
            defaultMap[KEY_SWIPE_DOWN] = GestureAction.SCROLL_DOWN
            defaultMap[KEY_POSE_PINCH] = GestureAction.TAP
            defaultMap[KEY_POSE_POINTING] = GestureAction.NONE
            defaultMap[KEY_POSE_VICTORY] = GestureAction.MEDIA_PLAY_PAUSE
            defaultMap[KEY_POSE_THUMB_UP] = GestureAction.VOLUME_UP
            defaultMap[KEY_POSE_THUMB_DOWN] = GestureAction.VOLUME_DOWN
            defaultMap[KEY_POSE_THREE_FINGERS] = GestureAction.NONE
            defaultMap[KEY_POSE_PINCH_HOLD] = GestureAction.DRAG
            defaultMap[KEY_PALM_HOME] = GestureAction.HOME
            return defaultMap
        }
    }

    @Volatile private var customGesturesList: List<CustomGesture> = emptyList()
    @Volatile private var currentPose: Pose = Pose.NONE
    private val tapOwnership = InputOwnershipPolicy()
    val blockReasonHub = BlockReasonHub()

    private fun reportBlocked(reason: BlockReason) {
        blockReasonHub.record(reason, nowMonotonicMs())
    }

    private fun maybeReportSuppressed() {
        if (Suppression.isSuppressed()) reportBlocked(BlockReason.SUPPRESSED_DURING_CALIBRATION)
    }

    private var lastDragStroke: GestureDescription.StrokeDescription? = null
    @Volatile private var dragStrokeGen = 0L
    @Volatile private var dragStrokeStartedAtMs = 0L
    @Volatile private var isDragging = false
    val isDragActive: Boolean get() = isDragging
    @Volatile private var wasEverDraggingThisPinch = false
    @Volatile private var dragCancelledThisPinch = false
    @Volatile private var lastDragEndMs = 0L
    @Volatile private var dragCurrentX = 0f
    @Volatile private var dragCurrentY = 0f
    @Volatile private var pinchStartTimeMs = 0L
    @Volatile private var pinchStartX = 0f
    @Volatile private var pinchStartY = 0f
    @Volatile private var pinchStartVelocity = 0f
    @Volatile private var pinchIsDrag = false
    @Volatile private var pinchStartPixelX = 0f
    @Volatile private var pinchStartPixelY = 0f
    @Volatile private var pinchLastX = 0f
    @Volatile private var pinchLastY = 0f

    init {
        gestureMapRef.set(buildDefaultMap())
    }

    fun getGestureMap(): Map<String, GestureAction> = HashMap(gestureMap)

    fun updateGestureAction(key: String, action: GestureAction) {
        gestureMapRef.updateAndGet { existing ->
            val copy = ConcurrentHashMap(existing ?: buildDefaultMap())
            copy[key] = action
            copy
        }
    }

    fun attachService(service: AccessibilityService) {
        val oldScope: CoroutineScope?
        val oldJobs: List<Job>
        synchronized(stateLock) {
            accessibilityServiceRef = WeakReference(service)
            audioManager = service.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            oldJobs = settingsJobs.toList()
            settingsJobs.clear()
            oldScope = serviceScope
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CrashGuard.handler)
            serviceScope = scope
            settingsJobs.add(scope.launchGuarded("dispatcher settings", restart = true) {
                settingsRepository.userPreferences.collectGuarded("dispatcher settings") { prefs ->
                    currentPreferences = prefs
                }
            })
            settingsJobs.add(scope.launchGuarded("gesture map", restart = true) {
                settingsRepository.gestureMapConfig.collectGuarded("gesture map") { config ->
                    val newMap = buildDefaultMap()
                    config.entries.forEach { entry -> newMap[entry.key] = entry.action }
                    gestureMapRef.set(newMap)
                }
            })
            settingsJobs.add(scope.launchGuarded("custom gestures", restart = true) {
                settingsRepository.customGestures.collectGuarded("custom gestures") { gestures ->
                    customGesturesList = gestures.filter { it.isEnabled }
                }
            })
        }
        oldJobs.forEach { it.cancel() }
        oldScope?.cancel()
    }

    fun detachService() {
        val oldScope: CoroutineScope?
        val oldJobs: List<Job>
        synchronized(stateLock) {
            oldJobs = settingsJobs.toList()
            settingsJobs.clear()
            oldScope = serviceScope
            serviceScope = null
            accessibilityServiceRef.clear()
            audioManager = null
        }
        oldJobs.forEach { it.cancel() }
        oldScope?.cancel()
        resetTransientGestureState()
        tapOwnership.reset()
    }

    /**
     * Lifecycle-safe drag cancellation. A service stop is a terminal input boundary:
     * never leave the dispatcher believing a drag is active after its AccessibilityService
     * has gone away. This intentionally does not synthesize a TAP/END action.
     */
    fun cancelActiveDrag() {
        if (!isDragging && !wasEverDraggingThisPinch) return
        Timber.i("Cancelling active drag because the input service is stopping")
        resetDragState()
        wasEverDraggingThisPinch = false
        dragCancelledThisPinch = false
    }

    fun resetTransientGestureState() {
        synchronized(stateLock) {
            dragStrokeGen++
            lastDragStroke = null
            dragStrokeStartedAtMs = 0L
        }
        isDragging = false
        wasEverDraggingThisPinch = false
        dragCancelledThisPinch = false
        pinchIsDrag = false
        pinchStartTimeMs = 0L
        pinchStartX = 0f
        pinchStartY = 0f
        pinchStartVelocity = 0f
        pinchStartPixelX = 0f
        pinchStartPixelY = 0f
        pinchLastX = 0f
        pinchLastY = 0f
        dragCurrentX = 0f
        dragCurrentY = 0f
    }

    internal fun actionAllowed(action: GestureAction): Boolean {
        if (!currentPreferences.gesturesEnabled) return false
        if (Suppression.isSuppressed() && action != GestureAction.NONE) {
            maybeReportSuppressed()
            return false
        }
        return true
    }

    fun dispatch(
        event: GestureEvent,
        engineState: GestureEngineState,
        cursorX: Float,
        cursorY: Float,
        screenWidth: Int,
        screenHeight: Int,
        fromGaze: Boolean = false,
    ): Boolean {
        val isActivePinchMoveOrEnd = event is GestureEvent.Pinch &&
            (event.phase == PinchPhase.MOVE || event.phase == PinchPhase.END)
        val allowCooldownPinch = engineState == GestureEngineState.COOLDOWN && isActivePinchMoveOrEnd
        if (engineState != GestureEngineState.ARMED &&
            engineState != GestureEngineState.EXECUTING &&
            !allowCooldownPinch
        ) {
            if (event is GestureEvent.Pinch && event.phase == PinchPhase.START) {
                if (!actionAllowed(GestureAction.TAP)) return false
                pinchStartTimeMs = nowMonotonicMs()
                pinchStartX = cursorX
                pinchStartY = cursorY
                pinchStartVelocity = event.velocity
                pinchStartPixelX = mapCursorX(cursorX, screenWidth, fromGaze)
                pinchStartPixelY = mapCursorY(cursorY, screenHeight, fromGaze, screenWidth)
                pinchLastX = pinchStartPixelX
                pinchLastY = pinchStartPixelY
                pinchIsDrag = false
                wasEverDraggingThisPinch = false
                dragCancelledThisPinch = false
            } else if (event is GestureEvent.Pinch && event.phase == PinchPhase.END &&
                (isDragging || wasEverDraggingThisPinch || dragCancelledThisPinch)
            ) {
                // Always lift an active drag stroke cleanly even if hand left frame or cooled down.
                val service = accessibilityServiceRef.get()
                val hadService = service != null
                if (isDragging && service != null) {
                    finishDragStroke(service, dragCurrentX, dragCurrentY, screenWidth, screenHeight)
                }
                wasEverDraggingThisPinch = false
                dragCancelledThisPinch = false
                resetDragState()
                return hadService
            } else if (engineState == GestureEngineState.COOLDOWN) {
                reportBlocked(BlockReason.GESTURE_COOLDOWN)
            }
            return false
        }

        val service = accessibilityServiceRef.get()
        if (event is GestureEvent.Pinch) {
            when (event.phase) {
                PinchPhase.START -> {
                    if (!actionAllowed(GestureAction.TAP)) return false
                    pinchStartTimeMs = nowMonotonicMs()
                    pinchStartX = cursorX
                    pinchStartY = cursorY
                    pinchStartVelocity = event.velocity
                    pinchIsDrag = false
                    wasEverDraggingThisPinch = false
                    dragCancelledThisPinch = false
                    pinchStartPixelX = mapCursorX(cursorX, screenWidth, fromGaze)
                    pinchStartPixelY = mapCursorY(cursorY, screenHeight, fromGaze, screenWidth)
                    pinchLastX = pinchStartPixelX
                    pinchLastY = pinchStartPixelY
                    return true
                }
                PinchPhase.MOVE -> {
                    if (service == null || dragCancelledThisPinch) return false
                    val action = gestureMap[KEY_POSE_PINCH_HOLD] ?: GestureAction.DRAG
                    if (!actionAllowed(action)) return false
                    val targetX = mapCursorX(cursorX, screenWidth, fromGaze)
                    val targetY = mapCursorY(cursorY, screenHeight, fromGaze, screenWidth)
                    pinchLastX = targetX
                    pinchLastY = targetY
                    if (action == GestureAction.DRAG) {
                        if (!isDragging) {
                            val slop = maxOf(MIN_DRAG_START_SLOP_PX, screenWidth * DRAG_START_SLOP_FRACTION)
                            val dx = targetX - pinchStartPixelX
                            val dy = targetY - pinchStartPixelY
                            val dist = kotlin.math.sqrt(dx * dx + dy * dy)
                            if (dist < slop) return true
                        }
                        return dispatchDrag(service, targetX, targetY, screenWidth, screenHeight)
                    }
                    return false
                }
                PinchPhase.END -> {
                    val now = nowMonotonicMs()
                    if (isDragging || wasEverDraggingThisPinch || dragCancelledThisPinch) {
                        val hadService = service != null
                        if (isDragging && service != null) {
                            // Lift cleanly in place at dragCurrentX/Y — never drag backward toward start.
                            finishDragStroke(service, dragCurrentX, dragCurrentY, screenWidth, screenHeight)
                        }
                        wasEverDraggingThisPinch = false
                        dragCancelledThisPinch = false
                        resetDragState()
                        return hadService
                    }
                    // Suppress immediate accidental re-tap right after a drag without extending the window.
                    if (lastDragEndMs > 0L && (now - lastDragEndMs) in 0L until 200L) {
                        return false
                    }
                    if (service == null) return false
                    val holdDurationMs = now - pinchStartTimeMs
                    if (isAccidentalMovingPinch(pinchStartVelocity, holdDurationMs)) {
                        reportBlocked(BlockReason.PINCH_MOVED_TOO_FAST)
                        return false
                    }
                    val customPinchAction = matchCustomGesture(Pose.PINCH)
                    val baseAction = customPinchAction ?: gestureMap[KEY_POSE_PINCH] ?: GestureAction.TAP
                    val configuredLongPressMs = currentPreferences.holdDuration.coerceIn(200, 2000).toLong()
                    val action = if (baseAction == GestureAction.TAP && holdDurationMs >= configuredLongPressMs) {
                        GestureAction.LONG_PRESS
                    } else {
                        baseAction
                    }
                    if (!actionAllowed(action)) return false
                    val drift = kotlin.math.hypot(pinchLastX - pinchStartPixelX, pinchLastY - pinchStartPixelY)
                    val slopNow = maxOf(MIN_DRAG_START_SLOP_PX, screenWidth * DRAG_START_SLOP_FRACTION)
                    val overX = if (drift > slopNow) pinchLastX else null
                    val overY = if (drift > slopNow) pinchLastY else null
                    return executeAction(action, pinchStartX, pinchStartY, screenWidth, screenHeight, fromGaze, overX, overY)
                }
            }
        }

        if (service == null) return false

        val action = when (event) {
            is GestureEvent.Swipe -> {
                val mapped = gestureMap[swipeKey(event.direction)]
                val mappedScreenYNorm = if (screenHeight > 0) {
                    mapCursorY(cursorY, screenHeight, fromGaze, screenWidth) / screenHeight.toFloat()
                } else {
                    cursorY
                }
                if (mappedScreenYNorm < 0.08f &&
                    event.direction == com.aircontrol.gesture.model.SwipeDirection.DOWN &&
                    mapped == GestureAction.SCROLL_DOWN
                ) {
                    GestureAction.NOTIFICATIONS
                } else {
                    mapped
                }
            }
            is GestureEvent.PoseTriggered -> {
                val custom = matchCustomGesture(event.pose)
                custom ?: gestureMap[poseKey(event.pose)]
            }
            // Defense in depth: never navigate Home unless the user opted in.
            is GestureEvent.PalmHome ->
                if (currentPreferences.palmHomeEnabled) gestureMap[KEY_PALM_HOME] else GestureAction.NONE
            is GestureEvent.CustomGestureTriggered -> customGesturesList
                .firstOrNull { it.id == event.gestureId && it.isEnabled }
                ?.action
            is GestureEvent.CursorMoved,
            is GestureEvent.Armed,
            is GestureEvent.Disarmed -> GestureAction.NONE
            is GestureEvent.Pinch -> GestureAction.NONE
        } ?: GestureAction.NONE

        currentPose = when (event) {
            is GestureEvent.PoseTriggered -> event.pose
            else -> currentPose
        }

        val swipeVelocity = if (event is GestureEvent.Swipe) event.velocity else 0f
        if (!actionAllowed(action)) return false
        return executeAction(
            action = action,
            cursorX = cursorX,
            cursorY = cursorY,
            screenWidth = screenWidth,
            screenHeight = screenHeight,
            fromGaze = fromGaze,
            scrollVelocity = swipeVelocity,
        )
    }

    private fun mapCursorX(cursorX: Float, screenWidth: Int, fromGaze: Boolean): Float =
        if (fromGaze) normalizeDirect(cursorX, screenWidth) else normalizeToScreenX(cursorX, screenWidth)

    private fun mapCursorY(cursorY: Float, screenHeight: Int, fromGaze: Boolean, screenWidth: Int = 0): Float =
        if (fromGaze) normalizeDirect(cursorY, screenHeight) else normalizeToScreenY(cursorY, screenHeight, screenWidth)

    private fun clampScreenPoint(x: Float, y: Float, screenWidth: Int, screenHeight: Int): Pair<Float, Float>? {
        if (!x.isFinite() || !y.isFinite() || screenWidth <= 0 || screenHeight <= 0) return null
        val maxX = (screenWidth - 1f).coerceAtLeast(1f)
        val maxY = (screenHeight - 1f).coerceAtLeast(1f)
        return x.coerceIn(1f, maxX) to y.coerceIn(1f, maxY)
    }

    private fun executeAction(
        action: GestureAction,
        cursorX: Float,
        cursorY: Float,
        screenWidth: Int,
        screenHeight: Int,
        fromGaze: Boolean = false,
        overridePixelX: Float? = null,
        overridePixelY: Float? = null,
        scrollVelocity: Float = 0f,
    ): Boolean {
        // Defensive second check closes the race where a setup-flow suppression
        // starts between dispatch()'s policy check and execution of the Android
        // accessibility action.
        if (!actionAllowed(action)) return false
        val service = accessibilityServiceRef.get() ?: return false
        val targetPixelX = overridePixelX ?: mapCursorX(cursorX, screenWidth, fromGaze)
        val targetPixelY = overridePixelY ?: mapCursorY(cursorY, screenHeight, fromGaze, screenWidth)

        return when (action) {
            GestureAction.NONE -> false
            GestureAction.SCROLL_UP -> dispatchScroll(service, targetPixelX, targetPixelY, 0f, -1f, screenWidth, screenHeight, scrollVelocity)
            GestureAction.SCROLL_DOWN -> dispatchScroll(service, targetPixelX, targetPixelY, 0f, 1f, screenWidth, screenHeight, scrollVelocity)
            GestureAction.SCROLL_LEFT -> dispatchScroll(service, targetPixelX, targetPixelY, -1f, 0f, screenWidth, screenHeight, scrollVelocity)
            GestureAction.SCROLL_RIGHT -> dispatchScroll(service, targetPixelX, targetPixelY, 1f, 0f, screenWidth, screenHeight, scrollVelocity)
            GestureAction.BACK -> performGlobalAction(service, AccessibilityService.GLOBAL_ACTION_BACK, GestureAction.BACK)
            GestureAction.HOME -> performGlobalAction(service, AccessibilityService.GLOBAL_ACTION_HOME, GestureAction.HOME)
            GestureAction.RECENTS -> performGlobalAction(service, AccessibilityService.GLOBAL_ACTION_RECENTS, GestureAction.RECENTS)
            GestureAction.NOTIFICATIONS -> performGlobalAction(service, AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS, GestureAction.NOTIFICATIONS)
            GestureAction.QUICK_SETTINGS -> performGlobalAction(service, AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS, GestureAction.QUICK_SETTINGS)
            GestureAction.VOLUME_UP -> pressVolume(true)
            GestureAction.VOLUME_DOWN -> pressVolume(false)
            GestureAction.MEDIA_PLAY_PAUSE -> pressMediaPlayPause()
            GestureAction.SCREENSHOT -> {
                if (!ActionCapabilityChecker.isSupported(GestureAction.SCREENSHOT, Build.VERSION.SDK_INT)) {
                    reportBlocked(BlockReason.ACTION_UNSUPPORTED)
                    return false
                }
                performGlobalAction(service, AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT, GestureAction.SCREENSHOT)
            }
            GestureAction.LOCK_SCREEN -> {
                if (!ActionCapabilityChecker.isSupported(GestureAction.LOCK_SCREEN, Build.VERSION.SDK_INT)) {
                    reportBlocked(BlockReason.ACTION_UNSUPPORTED)
                    return false
                }
                performGlobalAction(service, AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN, GestureAction.LOCK_SCREEN)
            }
            GestureAction.TAP -> if (acquireTapOwnership(TAP_OWNER_HAND)) {
                dispatchTap(service, targetPixelX, targetPixelY, screenWidth, screenHeight)
            } else {
                reportBlocked(BlockReason.ANOTHER_MODALITY_ACTED)
                false
            }
            GestureAction.DOUBLE_TAP -> if (acquireTapOwnership(TAP_OWNER_HAND)) {
                dispatchDoubleTap(service, targetPixelX, targetPixelY, screenWidth, screenHeight)
            } else {
                reportBlocked(BlockReason.ANOTHER_MODALITY_ACTED)
                false
            }
            GestureAction.LONG_PRESS -> if (acquireTapOwnership(TAP_OWNER_HAND)) {
                dispatchLongPress(service, targetPixelX, targetPixelY, screenWidth, screenHeight)
            } else {
                reportBlocked(BlockReason.ANOTHER_MODALITY_ACTED)
                false
            }
            GestureAction.DRAG -> dispatchDrag(service, targetPixelX, targetPixelY, screenWidth, screenHeight)
        }
    }

    private fun acquireTapOwnership(source: String): Boolean =
        tapOwnership.tryAcquire(source, nowMonotonicMs())

    fun dispatchBlinkTap(normX: Float, normY: Float, screenWidth: Int, screenHeight: Int): Boolean {
        if (!currentPreferences.blinkClickEnabled) return false
        val service = accessibilityServiceRef.get() ?: run {
            reportBlocked(BlockReason.ACCESSIBILITY_SERVICE_UNAVAILABLE)
            return false
        }
        if (!actionAllowed(GestureAction.TAP)) return false
        if (!acquireTapOwnership(TAP_OWNER_BLINK)) {
            reportBlocked(BlockReason.ANOTHER_MODALITY_ACTED)
            return false
        }
        val pxX = normalizeDirect(normX, screenWidth)
        val pxY = normalizeDirect(normY, screenHeight)
        return dispatchTap(service, pxX, pxY, screenWidth, screenHeight)
    }

    fun dispatchDwellTap(normX: Float, normY: Float, screenWidth: Int, screenHeight: Int, fromGaze: Boolean = false): Boolean {
        val service = accessibilityServiceRef.get() ?: run {
            reportBlocked(BlockReason.ACCESSIBILITY_SERVICE_UNAVAILABLE)
            return false
        }
        if (!actionAllowed(GestureAction.TAP)) return false
        if (!acquireTapOwnership(if (fromGaze) TAP_OWNER_GAZE_DWELL else TAP_OWNER_HAND_DWELL)) {
            reportBlocked(BlockReason.ANOTHER_MODALITY_ACTED)
            return false
        }
        val pxX = if (fromGaze) normalizeDirect(normX, screenWidth) else normalizeToScreenX(normX, screenWidth)
        val pxY = if (fromGaze) normalizeDirect(normY, screenHeight) else normalizeToScreenY(normY, screenHeight, screenWidth)
        return dispatchTap(service, pxX, pxY, screenWidth, screenHeight)
    }

    private fun isAccidentalMovingPinch(startVelocity: Float, holdDurationMs: Long): Boolean {
        if (!currentPreferences.stationaryClickEnabled) return false
        if (holdDurationMs >= INTENTIONAL_PINCH_HOLD_MS) return false
        val norm = currentPreferences.sensitivity.coerceIn(0, 100) / 100f
        val allowedVelocity = MIN_MOVING_PINCH_VELOCITY + norm * (MAX_MOVING_PINCH_VELOCITY - MIN_MOVING_PINCH_VELOCITY)
        return startVelocity > allowedVelocity
    }

    private fun nowMonotonicMs(): Long = runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.currentTimeMillis() }

    private fun matchCustomGesture(pose: Pose): GestureAction? {
        val customPose = when (pose) {
            Pose.OPEN_PALM -> CustomGesturePose.OPEN_PALM
            Pose.FIST -> CustomGesturePose.FIST
            Pose.PINCH -> CustomGesturePose.PINCH
            Pose.POINTING -> CustomGesturePose.POINTING
            Pose.VICTORY -> CustomGesturePose.VICTORY
            Pose.THUMB_UP -> CustomGesturePose.THUMB_UP
            Pose.THUMB_DOWN -> CustomGesturePose.THUMB_DOWN
            Pose.THREE_FINGERS -> CustomGesturePose.THREE_FINGERS
            Pose.FOUR_FINGERS -> CustomGesturePose.FOUR_FINGERS
            Pose.NONE -> null
        } ?: return null
        return customGesturesList.find { gesture ->
            when (val trigger = gesture.triggerPose) {
                is CustomGestureTrigger.PoseWithDirection -> trigger.pose == customPose && trigger.direction == CustomGestureDirection.NONE
                is CustomGestureTrigger.FingerCount -> {
                    val fingers = FINGERS_PER_POSE[pose] ?: return@find false
                    fingers.size == trigger.extendedFingers && (trigger.whichFingers.isEmpty() || fingers == trigger.whichFingers)
                }
                is CustomGestureTrigger.LandmarkTemplateTrigger -> false
            }
        }?.action
    }

    private fun performGlobalAction(service: AccessibilityService, globalAction: Int, action: GestureAction): Boolean {
        val success = service.performGlobalAction(globalAction)
        if (success) {
            _dispatchedEvents.tryEmit(action.name)
            onGestureDispatched?.invoke(action.name)
        }
        return success
    }

    private fun dispatchTap(service: AccessibilityService, x: Float, y: Float, screenWidth: Int, screenHeight: Int): Boolean {
        val (cx, cy) = clampScreenPoint(x, y, screenWidth, screenHeight) ?: return false
        val path = Path().apply { moveTo(cx, cy) }
        return submitGesture(service, GestureDescription.Builder().addStroke(
            GestureDescription.StrokeDescription(path, 0, TAP_DURATION_MS)
        ).build(), GestureAction.TAP)
    }

    private fun dispatchDoubleTap(service: AccessibilityService, x: Float, y: Float, screenWidth: Int, screenHeight: Int): Boolean {
        val (cx, cy) = clampScreenPoint(x, y, screenWidth, screenHeight) ?: return false
        val firstPath = Path().apply { moveTo(cx, cy) }
        val secondPath = Path().apply { moveTo(cx, cy) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(firstPath, 0L, TAP_DURATION_MS))
            .addStroke(GestureDescription.StrokeDescription(secondPath, TAP_DURATION_MS + DOUBLE_TAP_GAP_MS, TAP_DURATION_MS))
            .build()
        return submitGesture(service, gesture, GestureAction.DOUBLE_TAP)
    }

    private fun dispatchLongPress(service: AccessibilityService, x: Float, y: Float, screenWidth: Int, screenHeight: Int): Boolean {
        val (cx, cy) = clampScreenPoint(x, y, screenWidth, screenHeight) ?: return false
        val path = Path().apply { moveTo(cx, cy) }
        return submitGesture(service, GestureDescription.Builder().addStroke(
            GestureDescription.StrokeDescription(path, 0, LONG_PRESS_DURATION_MS)
        ).build(), GestureAction.LONG_PRESS)
    }

    private fun dispatchScroll(
        service: AccessibilityService,
        x: Float,
        y: Float,
        dx: Float,
        dy: Float,
        screenWidth: Int,
        screenHeight: Int,
        peakVelocity: Float = 0f,
    ): Boolean {
        if (!x.isFinite() || !y.isFinite() || screenWidth <= 0 || screenHeight <= 0) return false
        val mult = if (invertScrollDirection) -1f else 1f
        val effectiveDx = dx * mult
        val effectiveDy = dy * mult
        val (distanceScale, durationMs) = computeScrollPhysics(peakVelocity)
        val p = safeScrollPath(x, y, effectiveDx, effectiveDy, screenWidth, screenHeight, distanceScale)
        val path = Path().apply {
            moveTo(p[0], p[1])
            lineTo(p[2], p[3])
        }
        val logicalAction = when {
            effectiveDx > 0f -> GestureAction.SCROLL_RIGHT
            effectiveDx < 0f -> GestureAction.SCROLL_LEFT
            effectiveDy > 0f -> GestureAction.SCROLL_DOWN
            else -> GestureAction.SCROLL_UP
        }
        return submitGesture(
            service,
            GestureDescription.Builder().addStroke(
                GestureDescription.StrokeDescription(path, 0, durationMs)
            ).build(),
            logicalAction,
        )
    }

    private fun finishDragStroke(
        service: AccessibilityService,
        x: Float,
        y: Float,
        screenWidth: Int,
        screenHeight: Int,
    ) {
        val prevStroke: GestureDescription.StrokeDescription?
        val gen: Long
        synchronized(stateLock) {
            prevStroke = lastDragStroke
            gen = dragStrokeGen
        }
        val lift = clampScreenPoint(dragCurrentX, dragCurrentY, screenWidth, screenHeight)
            ?: clampScreenPoint(x, y, screenWidth, screenHeight)
            ?: return
        if (prevStroke != null) {
            // Stationary lift at current drag position prevents reverse velocity fling (snap-back).
            val path = Path().apply {
                moveTo(lift.first, lift.second)
            }
            runCatching {
                val endStroke = prevStroke.continueStroke(path, 0L, DRAG_END_DURATION_MS, false)
                submitGesture(
                    service,
                    GestureDescription.Builder().addStroke(endStroke).build(),
                    GestureAction.DRAG,
                    expectedDragGen = gen,
                )
            }
        }
    }

    private fun dispatchDrag(service: AccessibilityService, x: Float, y: Float, screenWidth: Int, screenHeight: Int): Boolean {
        val (cx, cy) = clampScreenPoint(x, y, screenWidth, screenHeight) ?: return false
        val now = nowMonotonicMs()
        if (!isDragging) {
            // A drag that starts inside the system gesture zone is read by Android as
            // Back (left/right edge) or Home (bottom edge). Start it just inside the zone.
            val density = runCatching { service.resources.displayMetrics.density }.getOrDefault(2.75f)
            val start = safeGestureStart(cx, cy, screenWidth, screenHeight, density)
            val clampedStart = clampScreenPoint(start[0], start[1], screenWidth, screenHeight) ?: return false
            val path = Path().apply { moveTo(clampedStart.first, clampedStart.second) }
            val startStroke = GestureDescription.StrokeDescription(path, 0, DRAG_STEP_DURATION_MS, true)
            val gen = synchronized(stateLock) {
                dragStrokeGen++
                dragStrokeGen
            }
            val submitted = submitGesture(
                service,
                GestureDescription.Builder().addStroke(startStroke).build(),
                GestureAction.DRAG,
                expectedDragGen = gen,
            )
            if (submitted) {
                synchronized(stateLock) {
                    if (gen == dragStrokeGen) {
                        lastDragStroke = startStroke
                        dragStrokeStartedAtMs = now
                    }
                }
                isDragging = true
                wasEverDraggingThisPinch = true
                dragCurrentX = clampedStart.first
                dragCurrentY = clampedStart.second
                pinchStartTimeMs = now
                pinchIsDrag = true
            }
            return submitted
        }

        val maxStrokeMs = runCatching { GestureDescription.getMaxGestureDuration() }.getOrDefault(60_000L)
        if (dragStrokeStartedAtMs > 0L && now - dragStrokeStartedAtMs + DRAG_STEP_DURATION_MS + DRAG_END_DURATION_MS >= maxStrokeMs) {
            finishDragStroke(service, dragCurrentX, dragCurrentY, screenWidth, screenHeight)
            resetDragState()
            return true
        }

        val maxStepX = screenSafeStep(screenWidth.toFloat())
        val maxStepY = screenSafeStep(screenHeight.toFloat())
        val deltaX = (cx - dragCurrentX).coerceIn(-maxStepX, maxStepX)
        val deltaY = (cy - dragCurrentY).coerceIn(-maxStepY, maxStepY)
        if (deltaX == 0f && deltaY == 0f) return true
        val (nextX, nextY) = clampScreenPoint(dragCurrentX + deltaX, dragCurrentY + deltaY, screenWidth, screenHeight) ?: return false
        val path = Path().apply {
            moveTo(dragCurrentX, dragCurrentY)
            lineTo(nextX, nextY)
        }
        val prevStroke: GestureDescription.StrokeDescription?
        val gen: Long
        synchronized(stateLock) {
            prevStroke = lastDragStroke
            gen = dragStrokeGen
        }
        val nextStroke = prevStroke?.continueStroke(path, 0L, DRAG_STEP_DURATION_MS, true)
            ?: GestureDescription.StrokeDescription(path, 0, DRAG_STEP_DURATION_MS, true)
        val submitted = submitGesture(
            service,
            GestureDescription.Builder().addStroke(nextStroke).build(),
            GestureAction.DRAG,
            expectedDragGen = gen,
        )
        if (submitted) {
            synchronized(stateLock) {
                if (gen == dragStrokeGen) {
                    lastDragStroke = nextStroke
                    if (prevStroke == null) dragStrokeStartedAtMs = now
                }
            }
            dragCurrentX = nextX
            dragCurrentY = nextY
            wasEverDraggingThisPinch = true
        } else {
            resetDragState()
        }
        return submitted
    }

    private fun screenSafeStep(screenWidth: Float): Float = screenWidth * MAX_DRAG_STEP_FRACTION

    private fun submitGesture(
        service: AccessibilityService,
        gesture: GestureDescription,
        action: GestureAction,
        expectedDragGen: Long? = null,
    ): Boolean {
        return try {
            service.dispatchGesture(gesture, object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    _dispatchedEvents.tryEmit(action.name)
                    onGestureDispatched?.invoke(action.name)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    Timber.w("Gesture cancelled: %s", action)
                    if (action != GestureAction.DRAG) {
                        reportBlocked(BlockReason.PROTECTED_SCREEN_BLOCKED)
                    } else if (expectedDragGen == null || expectedDragGen == dragStrokeGen) {
                        if (isDragging || wasEverDraggingThisPinch) {
                            dragCancelledThisPinch = true
                        }
                        resetDragState()
                    }
                }
            }, null)
        } catch (e: Throwable) {
            Timber.e(e, "dispatchGesture failed: %s", action)
            if (action == GestureAction.DRAG && (expectedDragGen == null || expectedDragGen == dragStrokeGen)) {
                resetDragState()
            }
            false
        }
    }

    private fun resetDragState() {
        synchronized(stateLock) {
            dragStrokeGen++
            lastDragStroke = null
            dragStrokeStartedAtMs = 0L
        }
        isDragging = false
        pinchIsDrag = false
        pinchStartTimeMs = 0L
        lastDragEndMs = nowMonotonicMs()
    }

    private fun pressMediaPlayPause(): Boolean {
        val audio = audioManager ?: return false
        return try {
            val eventTime = SystemClock.uptimeMillis()
            audio.dispatchMediaKeyEvent(KeyEvent(eventTime, eventTime, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, 0))
            audio.dispatchMediaKeyEvent(KeyEvent(eventTime, eventTime, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, 0))
            _dispatchedEvents.tryEmit(GestureAction.MEDIA_PLAY_PAUSE.name)
            onGestureDispatched?.invoke(GestureAction.MEDIA_PLAY_PAUSE.name)
            true
        } catch (e: Throwable) {
            Timber.e(e, "Media play/pause dispatch failed")
            false
        }
    }

    private fun pressVolume(up: Boolean): Boolean {
        val audio = audioManager ?: return false
        return try {
            val action = if (up) GestureAction.VOLUME_UP else GestureAction.VOLUME_DOWN
            audio.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                if (up) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
                AudioManager.FLAG_SHOW_UI,
            )
            _dispatchedEvents.tryEmit(action.name)
            onGestureDispatched?.invoke(action.name)
            true
        } catch (e: Throwable) {
            Timber.e(e, "volume dispatch failed")
            false
        }
    }

    private fun swipeKey(direction: SwipeDirection): String = when (direction) {
        SwipeDirection.LEFT -> KEY_SWIPE_LEFT
        SwipeDirection.RIGHT -> KEY_SWIPE_RIGHT
        SwipeDirection.UP -> KEY_SWIPE_UP
        SwipeDirection.DOWN -> KEY_SWIPE_DOWN
    }

    private fun poseKey(pose: Pose): String = when (pose) {
        Pose.PINCH -> KEY_POSE_PINCH
        Pose.POINTING -> KEY_POSE_POINTING
        Pose.VICTORY -> KEY_POSE_VICTORY
        Pose.THUMB_UP -> KEY_POSE_THUMB_UP
        Pose.THUMB_DOWN -> KEY_POSE_THUMB_DOWN
        else -> "pose_${pose.name.lowercase(Locale.ROOT)}"
    }
}
