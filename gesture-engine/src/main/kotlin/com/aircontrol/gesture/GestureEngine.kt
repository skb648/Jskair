package com.aircontrol.gesture

import com.aircontrol.gesture.config.GestureEngineConfig
import com.aircontrol.gesture.detection.DynamicGestureDetector
import com.aircontrol.gesture.detection.StaticPoseClassifier
import com.aircontrol.gesture.model.GestureEngineState
import com.aircontrol.gesture.model.GestureEvent
import com.aircontrol.gesture.model.HandGestureSnapshot
import com.aircontrol.gesture.model.HandInput
import com.aircontrol.gesture.model.Handedness
import com.aircontrol.gesture.model.LandmarkIndex
import com.aircontrol.gesture.model.LandmarkTemplate
import com.aircontrol.gesture.model.MultiHandInput
import com.aircontrol.gesture.model.PinchPhase
import com.aircontrol.gesture.model.Pose
import com.aircontrol.gesture.model.SwipeDirection
import com.aircontrol.gesture.statemachine.GestureStateMachine
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.concurrent.Volatile

private enum class PinchState { IDLE, HOVER, PINCH_START, PINCH_HOLD, PINCH_RELEASE }

class GestureEngine(
    initialConfig: GestureEngineConfig = GestureEngineConfig(),
    private val isSecondarySlot: Boolean = false,
) {
    private val configLock = Any()

    @Volatile var config: GestureEngineConfig = initialConfig
        private set

    private val poseClassifier = StaticPoseClassifier(initialConfig)
    private val dynamicDetector = DynamicGestureDetector(initialConfig)
    private val stateMachine = GestureStateMachine(initialConfig)

    /** Secondary slot engine for genuine dual-hand tracking (only allocated on primary engine). */
    private val secondarySlot: GestureEngine? = if (!isSecondarySlot) {
        GestureEngine(initialConfig, isSecondarySlot = true)
    } else {
        null
    }
    private var primarySlotTrackId: Int? = null
    private var primarySlotHandedness: Handedness = Handedness.UNKNOWN
    private var secondarySlotTrackId: Int? = null
    private var secondarySlotHandedness: Handedness = Handedness.UNKNOWN
    private var lastCrossHandDiscreteActionMs: Long = Long.MIN_VALUE
    private var customTemplatesCache: List<LandmarkTemplate> = emptyList()

    /**
     * When bufferedMode is active on a slot during multi-hand arbitration, emitted
     * semantic and cursor events are staged in [stagedSemanticEvents] / [stagedCursorEvents]
     * so the multi-hand coordinator can arbitrate conflicts before emitting externally.
     */
    private var bufferedMode: Boolean = false
    private val stagedSemanticEvents = ArrayList<GestureEvent>(4)
    private val stagedCursorEvents = ArrayList<GestureEvent.CursorMoved>(2)

    private val _cursorEvents = MutableSharedFlow<GestureEvent.CursorMoved>(
        replay = 0,
        extraBufferCapacity = 1,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )
    val cursorEvents: SharedFlow<GestureEvent.CursorMoved> = _cursorEvents.asSharedFlow()

    private val _semanticEvents = MutableSharedFlow<GestureEvent>(
        replay = 0,
        extraBufferCapacity = 32,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.SUSPEND,
    )
    val semanticEvents: SharedFlow<GestureEvent> = _semanticEvents.asSharedFlow()

    val gestureEvents: Flow<GestureEvent> = merge(
        semanticEvents,
        cursorEvents,
    )
    private val _engineState = MutableStateFlow(GestureEngineState.DISARMED)
    val engineState: StateFlow<GestureEngineState> = _engineState.asStateFlow()
    private val _currentPose = MutableStateFlow(Pose.NONE)
    val currentPose: StateFlow<Pose> = _currentPose.asStateFlow()
    private val _armingProgress = MutableStateFlow(0f)
    val armingProgress: StateFlow<Float> = _armingProgress.asStateFlow()
    private val _lowConfidence = MutableStateFlow(false)
    val lowConfidence: StateFlow<Boolean> = _lowConfidence.asStateFlow()
    private val _pinchProximity = MutableStateFlow(0f)
    val pinchProximity: StateFlow<Float> = _pinchProximity.asStateFlow()
    private val _perHandStates = MutableStateFlow<Map<Int, HandGestureSnapshot>>(emptyMap())
    val perHandStates: StateFlow<Map<Int, HandGestureSnapshot>> = _perHandStates.asStateFlow()

    // Internal slot state flows so multi-hand publishing never overwrites Slot A's own state.
    private var slotEngineState: GestureEngineState = GestureEngineState.DISARMED
    private var slotCurrentPose: Pose = Pose.NONE
    private var slotArmingProgress: Float = 0f
    private var slotLowConfidence: Boolean = false
    private var slotPinchProximity: Float = 0f

    private var pinchState = PinchState.IDLE
    private var pinchStateEntryTimeMs = 0L
    @Volatile private var wasPinching = false
    @Volatile private var pinchAnchoredX = 0f
    @Volatile private var pinchAnchoredY = 0f
    @Volatile private var pinchDragUnlocked = false
    @Volatile private var currentPinchPhase: PinchPhase? = null
    @Volatile private var lastPinchEndMs = Long.MIN_VALUE
    @Volatile private var lastCustomGestureId: String? = null
    private var pendingCustomGestureId: String? = null
    private var pendingCustomGestureSinceMs: Long = Long.MIN_VALUE
    private var customGestureNoMatchSinceMs: Long = Long.MIN_VALUE
    @Volatile private var prevIndexTipX = 0.5f
    @Volatile private var prevIndexTipY = 0.5f
    @Volatile private var prevIndexTipTimestampMs = Long.MIN_VALUE
    @Volatile private var currentVelocity = 0f
    @Volatile private var palmHoldStartMs = 0L
    @Volatile private var palmHolding = false
    @Volatile private var palmHomeFired = false
    @Volatile private var palmHoldAnchorX = -1f
    @Volatile private var palmHoldAnchorY = -1f
    @Volatile private var handStillSinceMs = Long.MIN_VALUE
    @Volatile private var thumbPoseSinceMs = Long.MIN_VALUE
    @Volatile private var measuredFrameIntervalMs = 0L
    @Volatile private var prevFrameTimestampMs = Long.MIN_VALUE
    @Volatile private var armedSinceMs = Long.MIN_VALUE
    @Volatile private var lowConfBadFrames = 0
    @Volatile private var lowConfGoodFrames = 0
    @Volatile private var lowConfidenceMode = false

    @Volatile private var lastPalmX = 0.5f
    @Volatile private var lastPalmY = 0.5f
    @Volatile private var hasPalmPosition = false

    internal val isPinchActive: Boolean
        get() = wasPinching || pinchState == PinchState.PINCH_START || pinchState == PinchState.PINCH_HOLD || pinchState == PinchState.PINCH_RELEASE

    fun stop() {
        secondarySlot?.stop()
    }

    @Volatile var onSwipeDecision: ((detected: Boolean, direction: SwipeDirection?, confidence: Float, reason: String?, displacementX: Float, displacementY: Float, timestampMs: Long) -> Unit)? = null

    fun swipeDebugInfo(): DynamicGestureDetector.SwipeDebugInfo = dynamicDetector.swipeDebugInfo()

    fun updateSensitivity(sensitivity: Int) {
        val clamped = sensitivity.coerceIn(0, 100)
        synchronized(configLock) {
            val newConfig = config.copy(sensitivity = clamped)
            config = newConfig
            poseClassifier.updateConfig(newConfig)
            dynamicDetector.updateConfig(newConfig)
            stateMachine.updateConfig(newConfig)
        }
        secondarySlot?.updateSensitivity(clamped)
    }

    fun updateSwipeRequiresOpenHand(requiresOpenHand: Boolean) {
        synchronized(configLock) {
            if (config.swipeRequiresOpenHand == requiresOpenHand) return
            val newConfig = config.copy(swipeRequiresOpenHand = requiresOpenHand)
            config = newConfig
            dynamicDetector.updateConfig(newConfig)
        }
        secondarySlot?.updateSwipeRequiresOpenHand(requiresOpenHand)
    }

    fun updatePalmHomeEnabled(enabled: Boolean) {
        synchronized(configLock) {
            if (config.palmHomeEnabled == enabled) return
            config = config.copy(palmHomeEnabled = enabled)
            if (!enabled) resetPalmTracking()
        }
        secondarySlot?.updatePalmHomeEnabled(enabled)
    }

    fun updateCalibration(handSizeMm: Float, pinchDistanceMm: Float) {
        val ratio = if (handSizeMm.isFinite() && handSizeMm > 0f && pinchDistanceMm.isFinite() && pinchDistanceMm > 0f) {
            (pinchDistanceMm / handSizeMm).takeIf { it.isFinite() && it > 0f }
        } else {
            null
        }
        synchronized(configLock) {
            val newConfig = config.copy(calibratedPinchRatio = ratio)
            config = newConfig
            poseClassifier.updateConfig(newConfig)
            dynamicDetector.updateConfig(newConfig)
            stateMachine.updateConfig(newConfig)
        }
        secondarySlot?.updateCalibration(handSizeMm, pinchDistanceMm)
    }

    fun updateCustomTemplates(templates: List<LandmarkTemplate>) {
        synchronized(configLock) {
            customTemplatesCache = templates
            poseClassifier.updateCustomTemplates(templates)
            lastCustomGestureId = null
            pendingCustomGestureId = null
            pendingCustomGestureSinceMs = Long.MIN_VALUE
            customGestureNoMatchSinceMs = Long.MIN_VALUE
        }
        secondarySlot?.updateCustomTemplates(templates)
    }

    private suspend fun emitSemanticEvent(event: GestureEvent) {
        if (bufferedMode) {
            stagedSemanticEvents.add(event)
        } else {
            _semanticEvents.emit(event)
        }
    }

    private fun emitCursorEvent(event: GestureEvent.CursorMoved) {
        if (bufferedMode) {
            stagedCursorEvents.clear()
            stagedCursorEvents.add(event)
        } else {
            _cursorEvents.tryEmit(event)
        }
    }

    /** Compatibility entry point for synchronous unit callers. Production adapters use the suspend variant. */
    fun processFrame(input: HandInput) = kotlinx.coroutines.runBlocking { processFrameSuspending(input) }

    /** Multi-hand synchronous entry point for unit callers. */
    fun processMultiHandFrame(multiInput: MultiHandInput) =
        kotlinx.coroutines.runBlocking { processMultiHandFrameSuspending(multiInput) }

    /**
     * Processes up to two simultaneously tracked hands with independent per-track
     * gesture state machines and cross-hand action arbitration.
     */
    suspend fun processMultiHandFrameSuspending(multiInput: MultiHandInput) {
        val secondary = secondarySlot
        val validHands = multiInput.hands.filter { it.isDetected }
        val singleHandMatchesPrimary = validHands.size <= 1 &&
            secondarySlotTrackId == null &&
            (validHands.isEmpty() || primarySlotTrackId == null || validHands[0].trackId == 0 || validHands[0].trackId == primarySlotTrackId)
        if (secondary == null || singleHandMatchesPrimary) {
            val primaryHand = if (multiInput.primaryTrackId != null) {
                validHands.firstOrNull { it.trackId == multiInput.primaryTrackId || it.trackId == 0 }
                    ?: HandInput.EMPTY.copy(timestampMs = multiInput.timestampMs)
            } else {
                HandInput.EMPTY.copy(timestampMs = multiInput.timestampMs)
            }
            if (primaryHand.isDetected && primaryHand.trackId != 0) {
                primarySlotTrackId = primaryHand.trackId
                primarySlotHandedness = primaryHand.handedness
            }
            processSingleSlotSuspending(primaryHand)
            publishPrimarySlotFlows()
            if (!primaryHand.isDetected && slotEngineState == GestureEngineState.DISARMED && !this.isPinchActive) {
                primarySlotTrackId = null
            }
            publishSingleSlotSnapshot(multiInput)
            return
        }

        val timestampMs = multiInput.timestampMs
        var handForSlotA: HandInput? = null
        var handForSlotB: HandInput? = null
        val unassigned = ArrayList<HandInput>(2)
        val usedIds = HashSet<Int>(4)
        for (hand in validHands) {
            if (hand.trackId != 0) usedIds.add(hand.trackId)
        }
        primarySlotTrackId?.let { usedIds.add(it) }
        secondarySlotTrackId?.let { usedIds.add(it) }
        var nextSyntheticId = -1

        for (hand in validHands) {
            val tid = if (hand.trackId != 0) {
                hand.trackId
            } else {
                while (usedIds.contains(nextSyntheticId)) nextSyntheticId--
                val synthetic = nextSyntheticId--
                usedIds.add(synthetic)
                synthetic
            }
            val normalizedHand = if (hand.trackId == tid) hand else hand.copy(trackId = tid)
            when (tid) {
                primarySlotTrackId -> handForSlotA = normalizedHand
                secondarySlotTrackId -> handForSlotB = normalizedHand
                else -> unassigned.add(normalizedHand)
            }
        }

        for (hand in unassigned) {
            val prefersPrimarySlot = hand.trackId == multiInput.primaryTrackId
            if (handForSlotA == null && !this.isPinchActive && (primarySlotTrackId == null || prefersPrimarySlot || handForSlotB != null)) {
                if (primarySlotTrackId != null && primarySlotTrackId != hand.trackId) {
                    resetSingleSlotOnly()
                }
                primarySlotTrackId = hand.trackId
                primarySlotHandedness = hand.handedness
                handForSlotA = hand
            } else if (handForSlotB == null && !secondary.isPinchActive) {
                if (secondarySlotTrackId != null && secondarySlotTrackId != hand.trackId) {
                    secondary.resetSingleSlotOnly()
                }
                secondarySlotTrackId = hand.trackId
                secondarySlotHandedness = hand.handedness
                handForSlotB = hand
            }
        }

        val inputA = handForSlotA ?: HandInput.EMPTY.copy(timestampMs = timestampMs, trackId = primarySlotTrackId ?: 0)
        val inputB = handForSlotB ?: HandInput.EMPTY.copy(timestampMs = timestampMs, trackId = secondarySlotTrackId ?: 0)

        if (handForSlotA != null) primarySlotHandedness = handForSlotA.handedness
        if (handForSlotB != null) secondarySlotHandedness = handForSlotB.handedness

        val slotAPinchingBefore = this.isPinchActive
        val slotBPinchingBefore = secondary.isPinchActive

        this.bufferedMode = true
        this.stagedSemanticEvents.clear()
        this.stagedCursorEvents.clear()
        secondary.bufferedMode = true
        secondary.stagedSemanticEvents.clear()
        secondary.stagedCursorEvents.clear()

        try {
            this.processSingleSlotSuspending(inputA)
            if (secondarySlotTrackId != null || handForSlotB != null) {
                secondary.processSingleSlotSuspending(inputB)
            }
        } finally {
            this.bufferedMode = false
            secondary.bufferedMode = false
        }

        // Only lock pointer continuity to a slot that was ALREADY pinching before this frame;
        // an unconfirmed PINCH_START on the secondary hand must not hijack ownership.
        val pointerOwnerIsSlotA = when {
            slotAPinchingBefore -> true
            slotBPinchingBefore -> false
            multiInput.primaryTrackId != null && multiInput.primaryTrackId == secondarySlotTrackId -> false
            multiInput.primaryTrackId != null && multiInput.primaryTrackId == primarySlotTrackId -> true
            multiInput.primaryTrackId == null -> true
            else -> handForSlotA != null
        }

        val primaryEligible = multiInput.primaryTrackId != null
        val ownerSlot = if (pointerOwnerIsSlotA) this else secondary
        val otherSlot = if (pointerOwnerIsSlotA) secondary else this
        val ownerEvents = ownerSlot.stagedSemanticEvents
        val otherEvents = otherSlot.stagedSemanticEvents
        val ownerWasPinching = if (pointerOwnerIsSlotA) slotAPinchingBefore else slotBPinchingBefore
        val otherWasPinching = if (pointerOwnerIsSlotA) slotBPinchingBefore else slotAPinchingBefore
        val ownerNowPinching = ownerWasPinching || ownerSlot.wasPinching

        var discreteFiredThisFrame = false

        for (ev in ownerEvents) {
            val isLifecycleOrRelease = ev is GestureEvent.Armed ||
                ev is GestureEvent.Disarmed ||
                (ev is GestureEvent.Pinch && ev.phase == PinchPhase.END)
            if (!primaryEligible && !isLifecycleOrRelease) {
                if (ev is GestureEvent.Pinch && ev.phase == PinchPhase.START) {
                    ownerSlot.abortPinchInternal()
                }
                continue
            }

            val isDiscrete = ev is GestureEvent.Swipe ||
                ev is GestureEvent.PoseTriggered ||
                ev is GestureEvent.PalmHome ||
                ev is GestureEvent.CustomGestureTriggered ||
                (ev is GestureEvent.Pinch && ev.phase == PinchPhase.START)

            if (isDiscrete) {
                discreteFiredThisFrame = true
                lastCrossHandDiscreteActionMs = timestampMs
            }
            _semanticEvents.emit(ev)
        }

        val secondaryAllowedToAct = primaryEligible &&
            !ownerNowPinching &&
            !discreteFiredThisFrame &&
            (lastCrossHandDiscreteActionMs == Long.MIN_VALUE ||
                (timestampMs - lastCrossHandDiscreteActionMs) >= CROSS_HAND_ARBITRATION_MS)

        for (ev in otherEvents) {
            val isPinchEnd = ev is GestureEvent.Pinch && ev.phase == PinchPhase.END
            if (isPinchEnd && otherWasPinching) {
                _semanticEvents.emit(ev)
                continue
            }
            if (!secondaryAllowedToAct) {
                if (ev is GestureEvent.Pinch && ev.phase == PinchPhase.START) {
                    otherSlot.abortPinchInternal()
                }
                continue
            }
            val isDiscrete = ev is GestureEvent.Swipe ||
                ev is GestureEvent.PoseTriggered ||
                ev is GestureEvent.PalmHome ||
                ev is GestureEvent.CustomGestureTriggered ||
                (ev is GestureEvent.Pinch && ev.phase == PinchPhase.START)
            if (isDiscrete) {
                if (discreteFiredThisFrame) {
                    if (ev is GestureEvent.Pinch && ev.phase == PinchPhase.START) {
                        otherSlot.abortPinchInternal()
                    }
                    continue
                }
                discreteFiredThisFrame = true
                lastCrossHandDiscreteActionMs = timestampMs
                _semanticEvents.emit(ev)
            } else if (ev is GestureEvent.Pinch && ev.phase == PinchPhase.MOVE && otherWasPinching) {
                _semanticEvents.emit(ev)
            }
        }

        if (primaryEligible) {
            val ownerCursor = ownerSlot.stagedCursorEvents
            ownerCursor.lastOrNull()?.let { _cursorEvents.tryEmit(it) }
        }

        if (handForSlotA == null && slotEngineState == GestureEngineState.DISARMED && !this.isPinchActive) {
            primarySlotTrackId = null
        }
        if (handForSlotB == null && secondary.slotEngineState == GestureEngineState.DISARMED && !secondary.isPinchActive) {
            secondarySlotTrackId = null
        }

        val snapshots = LinkedHashMap<Int, HandGestureSnapshot>(2)
        primarySlotTrackId?.let { tid ->
            if (handForSlotA != null || slotEngineState != GestureEngineState.DISARMED) {
                snapshots[tid] = HandGestureSnapshot(
                    trackId = tid,
                    handedness = primarySlotHandedness,
                    engineState = slotEngineState,
                    currentPose = slotCurrentPose,
                    armingProgress = slotArmingProgress,
                    pinchProximity = slotPinchProximity,
                    lowConfidence = slotLowConfidence,
                    isPrimaryPointer = pointerOwnerIsSlotA && primaryEligible,
                )
            }
        }
        secondarySlotTrackId?.let { tid ->
            if (handForSlotB != null || secondary.slotEngineState != GestureEngineState.DISARMED) {
                snapshots[tid] = HandGestureSnapshot(
                    trackId = tid,
                    handedness = secondarySlotHandedness,
                    engineState = secondary.slotEngineState,
                    currentPose = secondary.slotCurrentPose,
                    armingProgress = secondary.slotArmingProgress,
                    pinchProximity = secondary.slotPinchProximity,
                    lowConfidence = secondary.slotLowConfidence,
                    isPrimaryPointer = !pointerOwnerIsSlotA && primaryEligible,
                )
            }
        }
        _perHandStates.value = snapshots

        if (!pointerOwnerIsSlotA && primaryEligible) {
            _engineState.value = secondary.slotEngineState
            _currentPose.value = secondary.slotCurrentPose
            _armingProgress.value = secondary.slotArmingProgress
            _lowConfidence.value = secondary.slotLowConfidence
            _pinchProximity.value = secondary.slotPinchProximity
        } else {
            publishPrimarySlotFlows()
        }
    }

    private fun publishPrimarySlotFlows() {
        _engineState.value = slotEngineState
        _currentPose.value = slotCurrentPose
        _armingProgress.value = slotArmingProgress
        _lowConfidence.value = slotLowConfidence
        _pinchProximity.value = slotPinchProximity
    }

    private fun publishSingleSlotSnapshot(multiInput: MultiHandInput) {
        val snapshots = LinkedHashMap<Int, HandGestureSnapshot>(2)
        for (hand in multiInput.hands) {
            val tid = if (hand.trackId != 0) hand.trackId else 1
            val isPrimary = multiInput.primaryTrackId == tid || (multiInput.primaryTrackId == null && hand.isDetected && multiInput.hands.size == 1)
            snapshots[tid] = HandGestureSnapshot(
                trackId = tid,
                handedness = hand.handedness,
                engineState = if (isPrimary) slotEngineState else GestureEngineState.DISARMED,
                currentPose = if (isPrimary) slotCurrentPose else Pose.NONE,
                armingProgress = if (isPrimary) slotArmingProgress else 0f,
                pinchProximity = if (isPrimary) slotPinchProximity else 0f,
                lowConfidence = if (isPrimary) slotLowConfidence else false,
                isPrimaryPointer = isPrimary && multiInput.primaryTrackId != null,
            )
        }
        _perHandStates.value = snapshots
    }

    private fun abortPinchInternal() {
        wasPinching = false
        currentPinchPhase = null
        pinchState = PinchState.IDLE
        pinchStateEntryTimeMs = 0L
        pinchAnchoredX = 0f
        pinchAnchoredY = 0f
        pinchDragUnlocked = false
        slotPinchProximity = 0f
        if (!isSecondarySlot && !bufferedMode) _pinchProximity.value = 0f
    }

    suspend fun processFrameSuspending(input: HandInput) {
        if (secondarySlotTrackId != null) {
            secondarySlot?.let { sec ->
                if (sec.wasPinching) {
                    val endX = if (sec.pinchDragUnlocked) sec.lastPalmX else sec.pinchAnchoredX
                    val endY = if (sec.pinchDragUnlocked) sec.lastPalmY else sec.pinchAnchoredY
                    emitSemanticEvent(
                        GestureEvent.Pinch(
                            PinchPhase.END,
                            endX,
                            endY,
                            input.timestampMs,
                            sec.pinchAnchoredX,
                            sec.pinchAnchoredY,
                            sec.currentVelocity,
                        ),
                    )
                }
                sec.resetSingleSlotOnly()
            }
            secondarySlotTrackId = null
            secondarySlotHandedness = Handedness.UNKNOWN
        }
        if (input.isDetected && input.trackId != 0) {
            primarySlotTrackId = input.trackId
            primarySlotHandedness = input.handedness
        }
        processSingleSlotSuspending(input)
        publishPrimarySlotFlows()
        if (input.isDetected) {
            val tid = if (input.trackId != 0) input.trackId else 1
            _perHandStates.value = mapOf(
                tid to HandGestureSnapshot(
                    trackId = tid,
                    handedness = input.handedness,
                    engineState = slotEngineState,
                    currentPose = slotCurrentPose,
                    armingProgress = slotArmingProgress,
                    pinchProximity = slotPinchProximity,
                    lowConfidence = slotLowConfidence,
                    isPrimaryPointer = true,
                ),
            )
        } else {
            _perHandStates.value = emptyMap()
        }
    }

    private suspend fun processSingleSlotSuspending(input: HandInput) {
        val timestampMs = input.timestampMs
        val isLowConfidence = input.isDetected && (!input.confidence.isFinite() || input.confidence < CONFIDENCE_THRESHOLD)
        if (isLowConfidence) {
            lowConfBadFrames++
            lowConfGoodFrames = 0
        } else if (input.isDetected) {
            lowConfGoodFrames++
            lowConfBadFrames = 0
        }
        if (!lowConfidenceMode && lowConfBadFrames >= LOW_CONFIDENCE_MIN_FRAMES) {
            lowConfidenceMode = true
        } else if (lowConfidenceMode && lowConfGoodFrames >= LOW_CONFIDENCE_EXIT_FRAMES) {
            lowConfidenceMode = false
        }
        val lowConfidence = lowConfidenceMode
        val lowConfDebounceFrames = if (measuredFrameIntervalMs > 0L) {
            (420f / measuredFrameIntervalMs).toInt().coerceIn(2, 24)
        } else {
            LOW_CONFIDENCE_DEBOUNCE_FRAMES
        }
        slotLowConfidence = lowConfidence

        val aspect = input.frameAspectRatio.takeIf { it.isFinite() && it in 0.4f..2.5f } ?: 1f

        if (input.isDetected) {
            updateMeasuredFrameInterval(timestampMs)
            poseClassifier.effectiveDebounceFrames = if (lowConfidence) {
                lowConfDebounceFrames
            } else {
                config.debounceFramesFor(measuredFrameIntervalMs)
            }

            val palm = CursorAnchor.palm(input)
            if (palm != null && !lowConfidence) {
                lastPalmX = palm.first
                lastPalmY = palm.second
                hasPalmPosition = true
            }

            val indexTip = input.landmarks[LandmarkIndex.INDEX_TIP]
            val wrist = input.landmarks[LandmarkIndex.WRIST]
            val middleBase = input.landmarks[LandmarkIndex.MIDDLE_MCP]
            val tipFinite = indexTip.x.isFinite() && indexTip.y.isFinite()
            val scaleFinite = wrist.x.isFinite() && wrist.y.isFinite() && middleBase.x.isFinite() && middleBase.y.isFinite()
            if (tipFinite && scaleFinite) {
                if (prevIndexTipTimestampMs != Long.MIN_VALUE && timestampMs > prevIndexTipTimestampMs) {
                    val dtMs = timestampMs - prevIndexTipTimestampMs
                    val handScale = kotlin.math.hypot(
                        (middleBase.x - wrist.x) * aspect,
                        middleBase.y - wrist.y,
                    ).coerceIn(0.05f, 0.6f)
                    val dx = (indexTip.x - prevIndexTipX) * aspect
                    val dy = indexTip.y - prevIndexTipY
                    val raw = kotlin.math.sqrt(dx * dx + dy * dy) / (dtMs / 1000f)
                    val computed = raw / handScale * REFERENCE_HAND_SCALE
                    if (computed.isFinite()) currentVelocity = computed
                } else if (prevIndexTipTimestampMs == Long.MIN_VALUE) {
                    currentVelocity = 0f
                }
                prevIndexTipX = indexTip.x
                prevIndexTipY = indexTip.y
                if (prevIndexTipTimestampMs == Long.MIN_VALUE || timestampMs > prevIndexTipTimestampMs) {
                    prevIndexTipTimestampMs = timestampMs
                }
            } else {
                // Non-finite tip/scale must not poison next frame's velocity or read as "still".
                currentVelocity = Float.POSITIVE_INFINITY
                prevIndexTipTimestampMs = Long.MIN_VALUE
                handStillSinceMs = Long.MIN_VALUE
            }
            if (!lowConfidence && hasPalmPosition && tipFinite && scaleFinite) {
                if (!currentVelocity.isFinite() || currentVelocity > config.thumbGestureMaxVelocity) {
                    handStillSinceMs = Long.MIN_VALUE
                } else if (handStillSinceMs == Long.MIN_VALUE) {
                    handStillSinceMs = timestampMs
                }
            } else if (lowConfidence) {
                handStillSinceMs = Long.MIN_VALUE
            }
        } else {
            prevFrameTimestampMs = Long.MIN_VALUE
            prevIndexTipTimestampMs = Long.MIN_VALUE
            handStillSinceMs = Long.MIN_VALUE
            currentVelocity = 0f
            lowConfBadFrames = 0
            lowConfGoodFrames = 0
            lowConfidenceMode = false
            slotLowConfidence = false
        }

        val pose = poseClassifier.classify(input, currentVelocity)
        slotCurrentPose = pose
        val rawPose = poseClassifier.lastRawPose
        val openHandLikeForSwipe = pose == Pose.OPEN_PALM || (rawPose == Pose.OPEN_PALM && pose == Pose.NONE)
        val swipeAllowed = !config.swipeRequiresOpenHand || openHandLikeForSwipe
        val swipeResult = dynamicDetector.process(input, gestureAllowed = swipeAllowed)

        val isThumbPose = pose == Pose.THUMB_UP || pose == Pose.THUMB_DOWN
        if (isThumbPose) {
            if (thumbPoseSinceMs == Long.MIN_VALUE) thumbPoseSinceMs = timestampMs
        } else {
            thumbPoseSinceMs = Long.MIN_VALUE
        }
        val still = handStillSinceMs != Long.MIN_VALUE
        val thumbHeldLongEnough = still && isThumbPose &&
            thumbPoseSinceMs != Long.MIN_VALUE &&
            (timestampMs - thumbPoseSinceMs) >= config.thumbGestureHoldMs
        val suppressExecution = (isThumbPose && !thumbHeldLongEnough) || lowConfidence

        val transition = stateMachine.process(
            pose = pose,
            handDetected = input.isDetected,
            timestampMs = timestampMs,
            fistLike = poseClassifier.lastFrameFistLike,
            suppressPoseExecution = suppressExecution,
        )
        slotEngineState = transition.newState
        slotArmingProgress = stateMachine.armingProgress
        if (!isSecondarySlot && !bufferedMode) {
            _engineState.value = slotEngineState
        }

        processPinch(input, timestampMs, allowEntry = !lowConfidence, aspect = aspect)

        if (config.palmHomeEnabled && !lowConfidence && hasPalmPosition && slotEngineState == GestureEngineState.ARMED && input.isDetected) {
            if (pose == Pose.OPEN_PALM) {
                val travel = if (palmHoldAnchorX >= 0f) {
                    maxOf(
                        kotlin.math.abs(lastPalmX - palmHoldAnchorX) * aspect,
                        kotlin.math.abs(lastPalmY - palmHoldAnchorY),
                    )
                } else 0f
                val isMoving = !currentVelocity.isFinite() || currentVelocity > 0.14f || travel > config.palmHomeMaxCursorMovement

                if (!palmHolding || isMoving) {
                    palmHolding = true
                    palmHoldStartMs = timestampMs
                    palmHoldAnchorX = lastPalmX
                    palmHoldAnchorY = lastPalmY
                    palmHomeFired = false
                } else if (!palmHomeFired && (timestampMs - palmHoldStartMs) >= config.palmHomeHoldMs && palmHomeConditionsMet(input, timestampMs, aspect)) {
                    palmHomeFired = true
                    emitSemanticEvent(GestureEvent.PalmHome(timestampMs))
                }
            } else {
                resetPalmTracking()
            }
        } else {
            resetPalmTracking()
        }

        if (transition.stateChanged) {
            when (transition.newState) {
                GestureEngineState.ARMED -> {
                    armedSinceMs = timestampMs
                    emitSemanticEvent(GestureEvent.Armed(timestampMs))
                }
                GestureEngineState.DISARMED -> {
                    emitSemanticEvent(GestureEvent.Disarmed(timestampMs))
                    lastCustomGestureId = null
                    pendingCustomGestureId = null
                    pendingCustomGestureSinceMs = Long.MIN_VALUE
                    customGestureNoMatchSinceMs = Long.MIN_VALUE
                }
                else -> Unit
            }
        }

        val effectiveState = slotEngineState
        val canDispatchSwipeOrPose = effectiveState == GestureEngineState.ARMED ||
            effectiveState == GestureEngineState.EXECUTING ||
            effectiveState == GestureEngineState.COOLDOWN ||
            (effectiveState == GestureEngineState.ARMING && swipeResult.detected && swipeResult.direction != null)
        if (canDispatchSwipeOrPose) {
            val pinchActive = wasPinching || currentPinchPhase != null || pinchState == PinchState.PINCH_START
            val swipeSuppressed = pinchActive ||
                (lastPinchEndMs != Long.MIN_VALUE && (timestampMs - lastPinchEndMs) in 0L until SWIPE_SUPPRESSION_AFTER_PINCH_MS)
            if (swipeResult.detected && swipeResult.direction != null && !swipeSuppressed) {
                if (slotEngineState == GestureEngineState.ARMING) {
                    stateMachine.forceArm(timestampMs)
                    slotEngineState = GestureEngineState.ARMED
                    slotArmingProgress = 1f
                    if (!isSecondarySlot && !bufferedMode) {
                        _engineState.value = slotEngineState
                        _armingProgress.value = slotArmingProgress
                    }
                    armedSinceMs = timestampMs
                    emitSemanticEvent(GestureEvent.Armed(timestampMs))
                }
                emitSemanticEvent(GestureEvent.Swipe(swipeResult.direction, timestampMs, swipeResult.peakVelocity))
                onSwipeDecision?.invoke(
                    true, swipeResult.direction, swipeResult.confidence, null,
                    swipeResult.displacementX, swipeResult.displacementY, timestampMs,
                )
            } else if (swipeResult.detected) {
                onSwipeDecision?.invoke(
                    false, swipeResult.direction, swipeResult.confidence,
                    "PINCH_ACTIVE",
                    swipeResult.displacementX, swipeResult.displacementY, timestampMs,
                )
            } else if (swipeResult.hadEvidence) {
                onSwipeDecision?.invoke(
                    false, null, swipeResult.confidence, swipeResult.reason?.name,
                    swipeResult.displacementX, swipeResult.displacementY, timestampMs,
                )
            }
            if (transition.shouldExecute && !lowConfidence) {
                val actionablePose = pose.takeIf { it != Pose.NONE && it != Pose.OPEN_PALM && it != Pose.FIST }
                if (actionablePose != null) emitSemanticEvent(GestureEvent.PoseTriggered(actionablePose, timestampMs))
            }
            if (!lowConfidence && input.isDetected && !isPinchActive) {
                val matchedTemplate = poseClassifier.matchCustomTemplate(input)
                if (matchedTemplate != null) {
                    customGestureNoMatchSinceMs = Long.MIN_VALUE
                    if (pendingCustomGestureId != matchedTemplate.gestureId) {
                        pendingCustomGestureId = matchedTemplate.gestureId
                        pendingCustomGestureSinceMs = timestampMs
                    } else if (pendingCustomGestureSinceMs != Long.MIN_VALUE &&
                        (timestampMs - pendingCustomGestureSinceMs) >= CUSTOM_GESTURE_ARMING_MS &&
                        matchedTemplate.gestureId != lastCustomGestureId
                    ) {
                        lastCustomGestureId = matchedTemplate.gestureId
                        emitSemanticEvent(
                            GestureEvent.CustomGestureTriggered(
                                matchedTemplate.gestureId,
                                matchedTemplate.name,
                                timestampMs,
                            ),
                        )
                    }
                } else {
                    pendingCustomGestureId = null
                    pendingCustomGestureSinceMs = Long.MIN_VALUE
                    if (lastCustomGestureId != null) {
                        if (customGestureNoMatchSinceMs == Long.MIN_VALUE) {
                            customGestureNoMatchSinceMs = timestampMs
                        } else if ((timestampMs - customGestureNoMatchSinceMs) >= CUSTOM_GESTURE_RELEASE_MS) {
                            lastCustomGestureId = null
                            customGestureNoMatchSinceMs = Long.MIN_VALUE
                        }
                    }
                }
            }
        }

        val isPinchAnchored = (wasPinching || pinchState == PinchState.PINCH_START) && !pinchDragUnlocked
        val effectiveCursorX = if (isPinchAnchored) pinchAnchoredX else lastPalmX
        val effectiveCursorY = if (isPinchAnchored) pinchAnchoredY else lastPalmY
        if (input.isDetected && hasPalmPosition && effectiveCursorX.isFinite() && effectiveCursorY.isFinite() &&
            (slotEngineState == GestureEngineState.ARMING || slotEngineState == GestureEngineState.ARMED ||
                slotEngineState == GestureEngineState.EXECUTING || slotEngineState == GestureEngineState.COOLDOWN)
        ) {
            val isSilent = slotEngineState == GestureEngineState.ARMING
            val hint = if (lowConfidence) LOW_CONFIDENCE_SMOOTHER_MIN_CUTOFF else null
            emitCursorEvent(GestureEvent.CursorMoved(effectiveCursorX, effectiveCursorY, timestampMs, isSilent, hint))
        }
    }

    private suspend fun processPinch(
        input: HandInput,
        timestampMs: Long,
        allowEntry: Boolean,
        aspect: Float,
    ) {
        val currentState = slotEngineState
        val isAllowedState = currentState == GestureEngineState.ARMED ||
            currentState == GestureEngineState.EXECUTING ||
            currentState == GestureEngineState.COOLDOWN ||
            (currentState == GestureEngineState.ARMING && input.isDetected)
        if (!isAllowedState) {
            slotPinchProximity = 0f
            if (wasPinching) {
                val endX = if (pinchDragUnlocked) lastPalmX else pinchAnchoredX
                val endY = if (pinchDragUnlocked) lastPalmY else pinchAnchoredY
                emitSemanticEvent(GestureEvent.Pinch(PinchPhase.END, endX, endY, timestampMs, pinchAnchoredX, pinchAnchoredY, currentVelocity))
            }
            wasPinching = false
            currentPinchPhase = null
            pinchState = PinchState.IDLE
            pinchStateEntryTimeMs = 0L
            pinchAnchoredX = 0f
            pinchAnchoredY = 0f
            pinchDragUnlocked = false
            return
        }
        if (!input.isDetected) {
            slotPinchProximity = 0f
            if (wasPinching) {
                val endX = if (pinchDragUnlocked) lastPalmX else pinchAnchoredX
                val endY = if (pinchDragUnlocked) lastPalmY else pinchAnchoredY
                emitSemanticEvent(GestureEvent.Pinch(PinchPhase.END, endX, endY, timestampMs, pinchAnchoredX, pinchAnchoredY, currentVelocity))
                wasPinching = false
                currentPinchPhase = null
                pinchState = PinchState.IDLE
                pinchDragUnlocked = false
            } else if (pinchState != PinchState.IDLE) {
                pinchState = PinchState.IDLE
                pinchStateEntryTimeMs = timestampMs
            }
            return
        }
        val thumbTip = input.landmarks[LandmarkIndex.THUMB_TIP]
        val indexTip = input.landmarks[LandmarkIndex.INDEX_TIP]
        val wrist = input.landmarks[LandmarkIndex.WRIST]
        val middleMcp = input.landmarks[LandmarkIndex.MIDDLE_MCP]
        val handSize = distance2D(wrist, middleMcp, aspect)
        val rawTipDist = distance2D(thumbTip, indexTip, aspect)
        val handDegenerate = !handSize.isFinite() || handSize <= EPSILON || !rawTipDist.isFinite()
        val thumbIndexDistance = if (handDegenerate) Float.MAX_VALUE else (rawTipDist / handSize)
        val enterThreshold = config.scaledPinchDistanceRatio()
        val exitThreshold = config.scaledPinchReleaseRatio()
        val hoverThreshold = config.scaledPinchHoverRatio()
        val span = (hoverThreshold - enterThreshold).coerceAtLeast(0.02f)
        slotPinchProximity = if (handDegenerate) 0f else ((hoverThreshold - thumbIndexDistance) / span).coerceIn(0f, 1f)
        val timeInState = (timestampMs - pinchStateEntryTimeMs).coerceAtLeast(0L)
        // Allow natural bent-index ("OK") pinches whenever the hand is not a fist.
        val canEnterPinchPose = !poseClassifier.lastFrameFistLike &&
            poseClassifier.lastRawPose != Pose.FIST

        when (pinchState) {
            PinchState.IDLE -> if (allowEntry && canEnterPinchPose && !handDegenerate && thumbIndexDistance < hoverThreshold) {
                pinchState = PinchState.HOVER
                pinchStateEntryTimeMs = timestampMs
            }
            PinchState.HOVER -> {
                val inCooldown = lastPinchEndMs != Long.MIN_VALUE && (timestampMs - lastPinchEndMs) in 0L until PINCH_COOLDOWN_MS
                if (allowEntry && canEnterPinchPose && !handDegenerate && thumbIndexDistance < enterThreshold && !inCooldown) {
                    pinchState = PinchState.PINCH_START
                    pinchStateEntryTimeMs = timestampMs
                    val palm = if (hasPalmPosition) lastPalmX to lastPalmY else 0.5f to 0.5f
                    pinchAnchoredX = palm.first
                    pinchAnchoredY = palm.second
                } else if (!canEnterPinchPose || handDegenerate || thumbIndexDistance > hoverThreshold * 1.5f) {
                    pinchState = PinchState.IDLE
                    pinchStateEntryTimeMs = timestampMs
                }
            }
            PinchState.PINCH_START -> {
                if (!canEnterPinchPose) {
                    pinchState = PinchState.IDLE
                    pinchStateEntryTimeMs = timestampMs
                } else if (handDegenerate || thumbIndexDistance > exitThreshold) {
                    pinchState = PinchState.HOVER
                    pinchStateEntryTimeMs = timestampMs
                } else if (timeInState >= config.pinchConfirmMs && allowEntry) {
                    if (slotEngineState == GestureEngineState.ARMING) {
                        stateMachine.forceArm(timestampMs)
                        slotEngineState = GestureEngineState.ARMED
                        slotArmingProgress = 1f
                        if (!isSecondarySlot && !bufferedMode) {
                            _engineState.value = slotEngineState
                            _armingProgress.value = slotArmingProgress
                        }
                        armedSinceMs = timestampMs
                        emitSemanticEvent(GestureEvent.Armed(timestampMs))
                    }
                    pinchState = PinchState.PINCH_HOLD
                    pinchStateEntryTimeMs = timestampMs
                    wasPinching = true
                    currentPinchPhase = PinchPhase.START
                    pinchDragUnlocked = false
                    emitSemanticEvent(GestureEvent.Pinch(PinchPhase.START, pinchAnchoredX, pinchAnchoredY, timestampMs, pinchAnchoredX, pinchAnchoredY, currentVelocity))
                }
            }
            PinchState.PINCH_HOLD -> {
                if (!canEnterPinchPose || handDegenerate || thumbIndexDistance > exitThreshold) {
                    pinchState = PinchState.PINCH_RELEASE
                    pinchStateEntryTimeMs = timestampMs
                } else {
                    val dragDist = kotlin.math.hypot((lastPalmX - pinchAnchoredX) * aspect, lastPalmY - pinchAnchoredY)
                    if (dragDist.isFinite() && dragDist >= PINCH_DRAG_UNLOCK_THRESHOLD) {
                        pinchDragUnlocked = true
                    }
                    val emitX = if (pinchDragUnlocked) lastPalmX else pinchAnchoredX
                    val emitY = if (pinchDragUnlocked) lastPalmY else pinchAnchoredY
                    currentPinchPhase = PinchPhase.MOVE
                    emitSemanticEvent(GestureEvent.Pinch(PinchPhase.MOVE, emitX, emitY, timestampMs, pinchAnchoredX, pinchAnchoredY, currentVelocity))
                }
            }
            PinchState.PINCH_RELEASE -> {
                if (!handDegenerate && thumbIndexDistance <= exitThreshold) {
                    pinchState = PinchState.PINCH_HOLD
                    pinchStateEntryTimeMs = timestampMs
                } else if (timeInState >= config.pinchReleaseConfirmMs) {
                    pinchState = PinchState.IDLE
                    pinchStateEntryTimeMs = timestampMs
                    wasPinching = false
                    currentPinchPhase = PinchPhase.END
                    lastPinchEndMs = timestampMs
                    val emitX = if (pinchDragUnlocked) lastPalmX else pinchAnchoredX
                    val emitY = if (pinchDragUnlocked) lastPalmY else pinchAnchoredY
                    emitSemanticEvent(GestureEvent.Pinch(PinchPhase.END, emitX, emitY, timestampMs, pinchAnchoredX, pinchAnchoredY, currentVelocity))
                    currentPinchPhase = null
                    pinchDragUnlocked = false
                }
            }
        }
    }

    private fun distance2D(
        a: com.aircontrol.gesture.model.Landmark3D,
        b: com.aircontrol.gesture.model.Landmark3D,
        aspect: Float = 1f,
    ): Float {
        if (!a.x.isFinite() || !a.y.isFinite() || !b.x.isFinite() || !b.y.isFinite()) return Float.NaN
        val dx = (a.x - b.x) * aspect
        val dy = a.y - b.y
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }

    private fun palmHomeConditionsMet(input: HandInput, timestampMs: Long, aspect: Float): Boolean {
        if (armedSinceMs == Long.MIN_VALUE || (timestampMs - armedSinceMs) < PALM_HOME_MIN_ARMED_MS) return false
        val wrist = input.landmarks[LandmarkIndex.WRIST]
        val middleMcp = input.landmarks[LandmarkIndex.MIDDLE_MCP]
        if (!wrist.x.isFinite() || !wrist.y.isFinite() || !middleMcp.x.isFinite() || !middleMcp.y.isFinite()) return false
        val size = kotlin.math.hypot((middleMcp.x - wrist.x) * aspect, middleMcp.y - wrist.y)
        return size.isFinite() && size >= config.palmHomeMinHandSizeNormalized
    }

    private fun resetPalmTracking() {
        palmHolding = false; palmHoldStartMs = 0L; palmHoldAnchorX = -1f; palmHoldAnchorY = -1f; palmHomeFired = false
    }

    private fun updateMeasuredFrameInterval(timestampMs: Long) {
        if (prevFrameTimestampMs != Long.MIN_VALUE && timestampMs > prevFrameTimestampMs) {
            val interval = (timestampMs - prevFrameTimestampMs).coerceIn(1L, 1000L)
            measuredFrameIntervalMs = if (measuredFrameIntervalMs == 0L) interval else (measuredFrameIntervalMs * 3 + interval) / 4
        }
        if (prevFrameTimestampMs == Long.MIN_VALUE || timestampMs > prevFrameTimestampMs) {
            prevFrameTimestampMs = timestampMs
        }
    }

    private fun resetSingleSlotOnly() {
        poseClassifier.reset(); poseClassifier.effectiveDebounceFrames = config.poseDebounceFrames; dynamicDetector.reset(); stateMachine.reset()
        synchronized(configLock) {
            poseClassifier.updateCustomTemplates(customTemplatesCache)
        }
        pinchState = PinchState.IDLE; pinchStateEntryTimeMs = 0L; wasPinching = false; currentPinchPhase = null; pinchDragUnlocked = false
        pinchAnchoredX = 0f; pinchAnchoredY = 0f; lastPinchEndMs = Long.MIN_VALUE
        lastCustomGestureId = null; pendingCustomGestureId = null; pendingCustomGestureSinceMs = Long.MIN_VALUE; customGestureNoMatchSinceMs = Long.MIN_VALUE
        lowConfBadFrames = 0; lowConfGoodFrames = 0; lowConfidenceMode = false; slotLowConfidence = false
        prevIndexTipX = 0.5f; prevIndexTipY = 0.5f; prevIndexTipTimestampMs = Long.MIN_VALUE; currentVelocity = 0f
        resetPalmTracking(); handStillSinceMs = Long.MIN_VALUE; thumbPoseSinceMs = Long.MIN_VALUE; measuredFrameIntervalMs = 0L; prevFrameTimestampMs = Long.MIN_VALUE; armedSinceMs = Long.MIN_VALUE
        lastPalmX = 0.5f; lastPalmY = 0.5f; hasPalmPosition = false
        stagedSemanticEvents.clear(); stagedCursorEvents.clear(); bufferedMode = false
        slotEngineState = GestureEngineState.DISARMED; slotCurrentPose = Pose.NONE; slotArmingProgress = 0f; slotPinchProximity = 0f
        publishPrimarySlotFlows()
    }

    fun reset() {
        resetSingleSlotOnly()
        secondarySlot?.resetSingleSlotOnly()
        primarySlotTrackId = null
        primarySlotHandedness = Handedness.UNKNOWN
        secondarySlotTrackId = null
        secondarySlotHandedness = Handedness.UNKNOWN
        lastCrossHandDiscreteActionMs = Long.MIN_VALUE
        _perHandStates.value = emptyMap()
    }

    companion object {
        private const val REFERENCE_HAND_SCALE = 0.2f
        private const val PINCH_DRAG_UNLOCK_THRESHOLD = 0.048f
        private const val PINCH_COOLDOWN_MS = 40L
        private const val SWIPE_SUPPRESSION_AFTER_PINCH_MS = 60L
        private const val CROSS_HAND_ARBITRATION_MS = 180L
        private const val CUSTOM_GESTURE_ARMING_MS = 160L
        private const val CUSTOM_GESTURE_RELEASE_MS = 120L
        private const val CONFIDENCE_THRESHOLD = 0.7f
        private const val LOW_CONFIDENCE_MIN_FRAMES = 3
        private const val LOW_CONFIDENCE_EXIT_FRAMES = 3
        private const val LOW_CONFIDENCE_DEBOUNCE_FRAMES = 7
        private const val LOW_CONFIDENCE_SMOOTHER_MIN_CUTOFF = 0.6f
        private const val PALM_HOME_MIN_ARMED_MS = 1200L
        private const val EPSILON = 1e-6f
    }
}
