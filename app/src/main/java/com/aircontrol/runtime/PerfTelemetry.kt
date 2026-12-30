package com.aircontrol.runtime

/**
 * In-memory performance & lifecycle telemetry.
 *
 * Motivation: the 2026-09-07 audit could only *infer* frame-interval health,
 * allocation pressure and watchdog behavior from logcat after the fact. This
 * makes the pipeline instrument itself: frame intervals, analyzer and inference
 * durations, configured-vs-actual FPS, throttle drops, thermal/power/memory
 * events, watchdog actions and camera lifecycle transitions are recorded in a
 * bounded ring buffer, exposed to the Debug screen and (only in debug builds)
 * summarized to the log at most once every [LOG_INTERVAL_MS].
 *
 * Design rules:
 * - **Hot-path safe**: recording methods are synchronized short integer/long
 *   operations with zero allocations; safe to call per frame (≤30 Hz).
 * - **Rate-limited logging**: [maybeLogSummary] emits at most one summary per
 *   [LOG_INTERVAL_MS] and only while [enableLogging] is true. Production sets
 *   `enableLogging = BuildConfig.DEBUG` and the release log tree is WARN+, so
 *   telemetry can never become a logging performance problem in release.
 * - **Deterministic**: every method takes its timestamp as a parameter, so
 *   unit tests control time exactly.
 *
 * Pure Kotlin (no Android imports) — testable on the JVM.
 */
object PerfTelemetry {

    private const val FRAME_WINDOW = 128
    private const val LATENCY_WINDOW = 128
    private const val EVENT_WINDOW = 64
    private const val LOG_INTERVAL_MS = 30_000L

    /** Debug builds only — set from `AirControlApp.onCreate`. */
    @Volatile
    var enableLogging: Boolean = false

    /** Log sink (Timber in production). Swapped in tests. */
    @Volatile
    var loggingSink: (String) -> Unit = {}

    // ---- frame interval window -------------------------------------------
    private val frameIntervals = LongArray(FRAME_WINDOW)
    private var frameIntervalCount = 0
    private var frameIntervalWrite = 0

    // -1 = "no baseline yet". A 0L sentinel would swallow a first frame at
    // elapsedRealtime()==0 and is ambiguous with a real timestamp in tests.
    private var lastFrameAtMs = -1L

    // ---- duration accumulators (reset on every summary) -------------------
    private var analyzerSamples = 0L
    private var analyzerSumMs = 0L
    private var analyzerMaxMs = 0L
    private var handInferSamples = 0L
    private var handInferSumMs = 0L
    private var handInferMaxMs = 0L
    private var faceInferSamples = 0L
    private var faceInferSumMs = 0L
    private var faceInferMaxMs = 0L

    private var conversionSamples = 0L
    private var conversionSumMs = 0L
    private var conversionMaxMs = 0L

    // ---- counters ----------------------------------------------------------
    private var framesProcessed = 0L
    private var framesDroppedThrottle = 0L
    private var framesDroppedNoTracker = 0L
    private var framesDroppedBackpressure = 0L
    private var handFramesShedStale = 0L
    private var framesDroppedConversion = 0L
    private var handGateBusy = false
    private var faceGateBusy = false
    private var handRefusals = 0L
    private var faceRefusals = 0L
    private var expiredReservations = 0L
    private var watchdogActions = 0L
    private var configuredFps = 0
    private var lastActualFps = 0f

    // Lifecycle/error counters and bounded stage-age samples.
    private var cameraUnavailable = 0L
    private var cameraOpenFailures = 0L
    private var cameraRestarts = 0L
    private var frameOwnershipViolations = 0L
    private var pipelineExceptions = 0L
    private val handResultAges = LongArray(LATENCY_WINDOW)
    private var handResultAgeCount = 0
    private var handResultAgeWrite = 0
    private val faceResultAges = LongArray(LATENCY_WINDOW)
    private var faceResultAgeCount = 0
    private var faceResultAgeWrite = 0
    private val cursorDispatchAges = LongArray(LATENCY_WINDOW)
    private var cursorDispatchAgeCount = 0
    private var cursorDispatchAgeWrite = 0
    private val handResultIntervals = LongArray(FRAME_WINDOW)
    private var handResultIntervalCount = 0
    private var handResultIntervalWrite = 0
    private var lastHandResultAtMs = -1L
    private val faceResultIntervals = LongArray(FRAME_WINDOW)
    private var faceResultIntervalCount = 0
    private var faceResultIntervalWrite = 0
    private var lastFaceResultAtMs = -1L
    private var handDelegate: String = "UNINITIALIZED"
    private var faceDelegate: String = "UNINITIALIZED"

    // ---- event ring --------------------------------------------------------
    private val events = ArrayDeque<String>(EVENT_WINDOW)

    // Null until the first summary — 0L would be ambiguous with "emitted at
    // elapsedRealtime()==0" and would break the rate window after the first
    // log at t=0.
    private var lastSummaryAtMs: Long? = null

    // ---- recording API (hot path) ------------------------------------------

    /** One frame entered the analyzer. Computes the inter-frame interval. */
    @Synchronized
    fun recordFrameProcessed(nowMs: Long) {
        if (lastFrameAtMs < 0L) {
            // First frame: establish the baseline, no interval yet.
            lastFrameAtMs = nowMs
        } else if (nowMs > lastFrameAtMs) {
            val interval = nowMs - lastFrameAtMs
            frameIntervals[frameIntervalWrite] = interval
            frameIntervalWrite = (frameIntervalWrite + 1) % FRAME_WINDOW
            if (frameIntervalCount < FRAME_WINDOW) frameIntervalCount++
            lastFrameAtMs = nowMs
        }
        // Equal or backwards timestamps (a tracking dropout echoed late) are
        // ignored entirely — they must neither create a bogus interval nor
        // drag the baseline down (dropout-hardening rule, cf. bug #11).
        framesProcessed++
    }

    /** A frame reached the analyzer but was not processed (FPS throttle). */
    @Synchronized
    fun recordFrameDroppedThrottle() {
        framesDroppedThrottle++
    }

    /** A frame could not be processed because no tracker was available. */
    @Synchronized
    fun recordFrameDroppedNoTracker() {
        framesDroppedNoTracker++
    }

    /**
     * A frame was dropped because no pixel buffer was free — every slot is still being read by
     * inference. This is the intended overload response (drop, don't queue); a growing count means
     * the trackers are slower than the camera, which is the governor's signal, not a bug here.
     */
    @Synchronized
    fun recordFrameDroppedBackpressure() {
        framesDroppedBackpressure++
    }

    /**
     * A hand frame reached the consumer too old to be live (replayed from the transport buffer
     * after a collector stall) and was shed before the gesture engine. Cumulative; a rising count
     * on a device is direct evidence of consumer-side stalls.
     */
    @Synchronized
    fun recordHandFrameShed(nowMs: Long) {
        handFramesShedStale++
        if (handFramesShedStale == 1L || handFramesShedStale % 64L == 0L) addEvent("hand:stale-shed=$handFramesShedStale", nowMs)
    }

    /**
     * The frame's pixels could not be drawn into a buffer (the proxy was invalidated, or the stream
     * changed size between acquiring the buffer and drawing into it). Deliberately NOT folded into
     * `framesDroppedNoTracker`: before, a conversion failure and a missing tracker produced the same
     * number, so two very different faults were indistinguishable from the outside.
     */
    @Synchronized
    fun recordFrameDroppedConversion() {
        framesDroppedConversion++
    }

    /** YUV/rotation/mirror conversion of one frame, measured on the analysis executor. */
    @Synchronized
    fun recordImageConversion(durationMs: Long) {
        if (durationMs < 0L) return
        conversionSamples++
        conversionSumMs += durationMs
        if (durationMs > conversionMaxMs) conversionMaxMs = durationMs
    }

    /**
     * In-flight gate state of the two channels, sampled at watchdog cadence (never per frame —
     * `busy` in particular is only meaningful as a rate, and a per-frame snapshot would be the
     * kind of self-observing cost the audit flagged).
     */
    @Synchronized
    fun recordGateStats(
        handBusy: Boolean,
        faceBusy: Boolean,
        handRefused: Long,
        faceRefused: Long,
        expiredReservations: Long,
    ) {
        handGateBusy = handBusy
        faceGateBusy = faceBusy
        this.handRefusals = handRefused
        this.faceRefusals = faceRefused
        this.expiredReservations = expiredReservations
    }

    @Synchronized
    fun recordAnalyzerDuration(durationMs: Long) {
        if (durationMs < 0L) return
        analyzerSamples++
        analyzerSumMs += durationMs
        if (durationMs > analyzerMaxMs) analyzerMaxMs = durationMs
    }

    @Synchronized
    fun recordHandInference(durationMs: Long, nowMs: Long = -1L) {
        if (durationMs < 0L) return
        handInferSamples++
        handInferSumMs += durationMs
        if (durationMs > handInferMaxMs) handInferMaxMs = durationMs
        if (nowMs >= 0L) {
            if (lastHandResultAtMs < 0L) {
                lastHandResultAtMs = nowMs
            } else if (nowMs > lastHandResultAtMs) {
                val interval = nowMs - lastHandResultAtMs
                handResultIntervals[handResultIntervalWrite] = interval
                handResultIntervalWrite = (handResultIntervalWrite + 1) % FRAME_WINDOW
                if (handResultIntervalCount < FRAME_WINDOW) handResultIntervalCount++
                lastHandResultAtMs = nowMs
            }
        }
    }

    @Synchronized
    fun recordFaceInference(durationMs: Long, nowMs: Long = -1L) {
        if (durationMs < 0L) return
        faceInferSamples++
        faceInferSumMs += durationMs
        if (durationMs > faceInferMaxMs) faceInferMaxMs = durationMs
        if (nowMs >= 0L) {
            if (lastFaceResultAtMs < 0L) {
                lastFaceResultAtMs = nowMs
            } else if (nowMs > lastFaceResultAtMs) {
                val interval = nowMs - lastFaceResultAtMs
                faceResultIntervals[faceResultIntervalWrite] = interval
                faceResultIntervalWrite = (faceResultIntervalWrite + 1) % FRAME_WINDOW
                if (faceResultIntervalCount < FRAME_WINDOW) faceResultIntervalCount++
                lastFaceResultAtMs = nowMs
            }
        }
    }

    @Synchronized
    fun recordCursorDispatched(frameTimestampMs: Long, dispatchNowMs: Long) {
        val ageMs = dispatchNowMs - frameTimestampMs
        if (ageMs in 0L..5_000L) {
            cursorDispatchAges[cursorDispatchAgeWrite] = ageMs
            cursorDispatchAgeWrite = (cursorDispatchAgeWrite + 1) % LATENCY_WINDOW
            if (cursorDispatchAgeCount < LATENCY_WINDOW) cursorDispatchAgeCount++
        }
    }

    @Synchronized
    fun recordConfiguredFps(fps: Int) {
        configuredFps = fps
    }

    // ---- recording API (low-frequency events) -------------------------------

    @Synchronized
    fun recordThermalTransition(from: String, to: String, nowMs: Long) {
        addEvent("thermal $from→$to", nowMs)
    }

    @Synchronized
    fun recordPowerSaveChanged(powerSave: Boolean, nowMs: Long) {
        addEvent("powerSave=$powerSave", nowMs)
    }

    @Synchronized
    fun recordMemoryTrim(level: Int, releasedTrackers: Boolean, nowMs: Long) {
        addEvent("trim=$level released=$releasedTrackers", nowMs)
    }

    @Synchronized
    fun recordWatchdogAction(action: String, nowMs: Long) {
        watchdogActions++
        addEvent("watchdog:$action", nowMs)
    }

    @Synchronized
    fun recordCameraLifecycle(event: String, nowMs: Long) {
        addEvent("camera:$event", nowMs)
        when (event) {
            "recovered", "started" -> if (event == "recovered") cameraRestarts++
            "bind-failed" -> cameraOpenFailures++
        }
    }

    @Synchronized
    fun recordCameraUnavailable(nowMs: Long) {
        cameraUnavailable++
        addEvent("camera:temporarily-unavailable", nowMs)
    }

    @Synchronized
    fun recordFrameOwnershipViolation() {
        frameOwnershipViolations++
    }

    @Synchronized
    fun recordPipelineException(stage: String, exceptionType: String, nowMs: Long = -1L) {
        pipelineExceptions++
        val ts = if (nowMs >= 0L) nowMs else android.os.SystemClock.elapsedRealtime()
        addEvent("pipeline-error:$stage:$exceptionType", ts)
    }

    /** Clears inter-frame interval baselines and FPS rings on pause so resume/paused UI stays accurate. */
    @Synchronized
    fun onTrackingPaused() {
        lastFrameAtMs = -1L
        lastHandResultAtMs = -1L
        lastFaceResultAtMs = -1L
        frameIntervalCount = 0
        frameIntervalWrite = 0
        lastActualFps = 0f
        handResultIntervalCount = 0
        handResultIntervalWrite = 0
        faceResultIntervalCount = 0
        faceResultIntervalWrite = 0
    }

    @Synchronized
    fun recordHandFrameCompleted(frameId: Long, ageMs: Long) {
        if (ageMs >= 0L) {
            handResultAges[handResultAgeWrite] = ageMs
            handResultAgeWrite = (handResultAgeWrite + 1) % LATENCY_WINDOW
            if (handResultAgeCount < LATENCY_WINDOW) handResultAgeCount++
        }
    }

    @Synchronized
    fun recordFaceFrameCompleted(frameId: Long, ageMs: Long) {
        if (ageMs >= 0L) {
            faceResultAges[faceResultAgeWrite] = ageMs
            faceResultAgeWrite = (faceResultAgeWrite + 1) % LATENCY_WINDOW
            if (faceResultAgeCount < LATENCY_WINDOW) faceResultAgeCount++
        }
    }

    @Synchronized
    fun recordTrackerEvent(event: String, nowMs: Long) {
        addEvent("tracker:$event", nowMs)
    }

    @Synchronized
    fun recordHandDelegate(delegateName: String) {
        handDelegate = delegateName
    }

    @Synchronized
    fun recordFaceDelegate(delegateName: String) {
        faceDelegate = delegateName
    }

    // ---- read API ------------------------------------------------------------

    /** Immutable view for the Debug screen / tests. */
    data class Snapshot(
        val framesProcessed: Long,
        val framesDroppedThrottle: Long,
        val framesDroppedNoTracker: Long,
        val intervalMinMs: Long,
        val intervalP50Ms: Long,
        val intervalP95Ms: Long,
        val intervalMaxMs: Long,
        val actualFps: Float,
        val configuredFps: Int,
        val analyzerAvgMs: Long,
        val analyzerMaxMs: Long,
        val handInferAvgMs: Long,
        val handInferMaxMs: Long,
        val faceInferAvgMs: Long,
        val faceInferMaxMs: Long,
        val conversionAvgMs: Long,
        val conversionMaxMs: Long,
        val framesDroppedBackpressure: Long,
        val framesDroppedConversion: Long,
        val handFramesShedStale: Long,
        val handGateBusy: Boolean,
        val faceGateBusy: Boolean,
        val handRefusals: Long,
        val faceRefusals: Long,
        val expiredReservations: Long,
        val watchdogActions: Long,
        val events: List<String>,
        val cameraUnavailable: Long = 0L,
        val cameraOpenFailures: Long = 0L,
        val cameraRestarts: Long = 0L,
        val frameOwnershipViolations: Long = 0L,
        val pipelineExceptions: Long = 0L,
        val handResultAgeP50Ms: Long = 0L,
        val handResultAgeP95Ms: Long = 0L,
        val handResultAgeP99Ms: Long = 0L,
        val faceResultAgeP50Ms: Long = 0L,
        val faceResultAgeP95Ms: Long = 0L,
        val faceResultAgeP99Ms: Long = 0L,
        val cursorDispatchAgeP50Ms: Long = 0L,
        val cursorDispatchAgeP95Ms: Long = 0L,
        val handResultFps: Float = 0f,
        val faceResultFps: Float = 0f,
        val handDelegate: String = "UNINITIALIZED",
        val faceDelegate: String = "UNINITIALIZED",
    )

    @Synchronized
    fun snapshot(): Snapshot {
        val sorted = frameIntervals.copyOf(frameIntervalCount).also { it.sort() }
        val min = sorted.firstOrNull() ?: 0L
        val max = sorted.lastOrNull() ?: 0L
        val p50 = percentile(sorted, 0.50)
        val p95 = percentile(sorted, 0.95)
        val p50Fps = if (p50 > 0L) 1000f / p50 else 0f
        lastActualFps = p50Fps
        val handP50Interval = latencyPercentile(handResultIntervals, handResultIntervalCount, 0.50)
        val faceP50Interval = latencyPercentile(faceResultIntervals, faceResultIntervalCount, 0.50)
        return Snapshot(
            framesProcessed = framesProcessed,
            framesDroppedThrottle = framesDroppedThrottle,
            framesDroppedNoTracker = framesDroppedNoTracker,
            intervalMinMs = min,
            intervalP50Ms = p50,
            intervalP95Ms = p95,
            intervalMaxMs = max,
            actualFps = p50Fps,
            configuredFps = configuredFps,
            analyzerAvgMs = if (analyzerSamples > 0) analyzerSumMs / analyzerSamples else 0L,
            analyzerMaxMs = analyzerMaxMs,
            handInferAvgMs = if (handInferSamples > 0) handInferSumMs / handInferSamples else 0L,
            handInferMaxMs = handInferMaxMs,
            faceInferAvgMs = if (faceInferSamples > 0) faceInferSumMs / faceInferSamples else 0L,
            faceInferMaxMs = faceInferMaxMs,
            conversionAvgMs = if (conversionSamples > 0) conversionSumMs / conversionSamples else 0L,
            conversionMaxMs = conversionMaxMs,
            framesDroppedBackpressure = framesDroppedBackpressure,
            framesDroppedConversion = framesDroppedConversion,
            handFramesShedStale = handFramesShedStale,
            handGateBusy = handGateBusy,
            faceGateBusy = faceGateBusy,
            handRefusals = handRefusals,
            faceRefusals = faceRefusals,
            expiredReservations = expiredReservations,
            watchdogActions = watchdogActions,
            events = events.toList(),
            cameraUnavailable = cameraUnavailable,
            cameraOpenFailures = cameraOpenFailures,
            cameraRestarts = cameraRestarts,
            frameOwnershipViolations = frameOwnershipViolations,
            pipelineExceptions = pipelineExceptions,
            handResultAgeP50Ms = latencyPercentile(handResultAges, handResultAgeCount, 0.50),
            handResultAgeP95Ms = latencyPercentile(handResultAges, handResultAgeCount, 0.95),
            handResultAgeP99Ms = latencyPercentile(handResultAges, handResultAgeCount, 0.99),
            faceResultAgeP50Ms = latencyPercentile(faceResultAges, faceResultAgeCount, 0.50),
            faceResultAgeP95Ms = latencyPercentile(faceResultAges, faceResultAgeCount, 0.95),
            faceResultAgeP99Ms = latencyPercentile(faceResultAges, faceResultAgeCount, 0.99),
            cursorDispatchAgeP50Ms = latencyPercentile(cursorDispatchAges, cursorDispatchAgeCount, 0.50),
            cursorDispatchAgeP95Ms = latencyPercentile(cursorDispatchAges, cursorDispatchAgeCount, 0.95),
            handResultFps = if (handP50Interval > 0L) 1000f / handP50Interval else 0f,
            faceResultFps = if (faceP50Interval > 0L) 1000f / faceP50Interval else 0f,
            handDelegate = handDelegate,
            faceDelegate = faceDelegate,
        )
    }

    /**
     * Emits the rate-limited summary line. Returns true if a line was emitted.
     * Callers invoke this from low-frequency paths (e.g. the frame watchdog),
     * never per frame.
     */
    fun maybeLogSummary(nowMs: Long): Boolean {
        val summary: String
        synchronized(this) {
            if (!enableLogging) return false
            val last = lastSummaryAtMs
            if (last != null && nowMs - last < LOG_INTERVAL_MS) return false
            lastSummaryAtMs = nowMs
            val s = snapshot()
            summary = "perf: frames=${s.framesProcessed} drop(throttle=${s.framesDroppedThrottle}," +
                "noTracker=${s.framesDroppedNoTracker}) fps(actual=${String.format(java.util.Locale.US, "%.1f", s.actualFps)}," +
                "cfg=${s.configuredFps}) interval(p50=${s.intervalP50Ms}ms,p95=${s.intervalP95Ms}ms," +
                "max=${s.intervalMaxMs}ms) analyzer(avg=${s.analyzerAvgMs}ms,max=${s.analyzerMaxMs}ms)" +
                " hand(avg=${s.handInferAvgMs}ms,max=${s.handInferMaxMs}ms)" +
                " face(avg=${s.faceInferAvgMs}ms,max=${s.faceInferMaxMs}ms)" +
                " conv(avg=${s.conversionAvgMs}ms,max=${s.conversionMaxMs}ms)" +
                " drop(backpressure=${s.framesDroppedBackpressure},conversion=${s.framesDroppedConversion},stale=${s.handFramesShedStale})" +
                " inFlight(hand=${if (s.handGateBusy) 1 else 0},face=${if (s.faceGateBusy) 1 else 0})" +
                " refused(hand=${s.handRefusals},face=${s.faceRefusals},expired=${s.expiredReservations})" +
                " watchdog=${s.watchdogActions}) lifecycle(unavailable=${s.cameraUnavailable}," +
                "restarts=${s.cameraRestarts},ownership=${s.frameOwnershipViolations}," +
                "exceptions=${s.pipelineExceptions}) resultAge(hand=${s.handResultAgeP50Ms}/" +
                "${s.handResultAgeP95Ms}/${s.handResultAgeP99Ms},face=${s.faceResultAgeP50Ms}/" +
                "${s.faceResultAgeP95Ms}/${s.faceResultAgeP99Ms})"
            // Reset the accumulators so each window is fresh; the event ring and
            // cumulative counters stay.
            analyzerSamples = 0; analyzerSumMs = 0; analyzerMaxMs = 0
            handInferSamples = 0; handInferSumMs = 0; handInferMaxMs = 0
            faceInferSamples = 0; faceInferSumMs = 0; faceInferMaxMs = 0
            conversionSamples = 0; conversionSumMs = 0; conversionMaxMs = 0
            framesDroppedThrottle = 0; framesDroppedNoTracker = 0; framesDroppedBackpressure = 0
            framesDroppedConversion = 0
        }
        loggingSink(summary)
        return true
    }

    /** Test hook: clears every counter, window and event. */
    @Synchronized
    fun reset() {
        frameIntervalCount = 0
        frameIntervalWrite = 0
        lastFrameAtMs = -1L
        analyzerSamples = 0; analyzerSumMs = 0; analyzerMaxMs = 0
        handInferSamples = 0; handInferSumMs = 0; handInferMaxMs = 0
        faceInferSamples = 0; faceInferSumMs = 0; faceInferMaxMs = 0
        conversionSamples = 0; conversionSumMs = 0; conversionMaxMs = 0
        framesProcessed = 0
        framesDroppedThrottle = 0
        framesDroppedNoTracker = 0
        framesDroppedBackpressure = 0
        framesDroppedConversion = 0
        handFramesShedStale = 0
        handGateBusy = false; faceGateBusy = false
        handRefusals = 0; faceRefusals = 0; expiredReservations = 0
        watchdogActions = 0
        configuredFps = 0
        lastActualFps = 0f
        cameraUnavailable = 0L
        cameraOpenFailures = 0L
        cameraRestarts = 0L
        frameOwnershipViolations = 0L
        pipelineExceptions = 0L
        handResultAgeCount = 0; handResultAgeWrite = 0
        faceResultAgeCount = 0; faceResultAgeWrite = 0
        cursorDispatchAgeCount = 0; cursorDispatchAgeWrite = 0
        handResultIntervalCount = 0; handResultIntervalWrite = 0; lastHandResultAtMs = -1L
        faceResultIntervalCount = 0; faceResultIntervalWrite = 0; lastFaceResultAtMs = -1L
        handDelegate = "UNINITIALIZED"
        faceDelegate = "UNINITIALIZED"
        events.clear()
        lastSummaryAtMs = null
    }

    private fun addEvent(event: String, nowMs: Long) {
        if (events.size >= EVENT_WINDOW) events.removeFirst()
        events.addLast("@${nowMs % 1_000_000L} $event")
    }

    private fun latencyPercentile(values: LongArray, count: Int, p: Double): Long {
        if (count == 0) return 0L
        val sorted = values.copyOf(count)
        sorted.sort()
        return percentile(sorted, p)
    }

    private fun percentile(sorted: LongArray, p: Double): Long {
        if (sorted.isEmpty()) return 0L
        // Ceiling-rank interpolation: with 95×40ms + 5×400ms, p95 must land
        // ON the spike (index 95), not below it — truncation would report a
        // healthy p95 while 5% of frames stall.
        val index = kotlin.math.ceil((sorted.size - 1) * p).toInt()
            .coerceIn(0, sorted.size - 1)
        return sorted[index]
    }
}
