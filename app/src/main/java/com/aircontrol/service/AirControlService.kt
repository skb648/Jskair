package com.aircontrol.service

import com.aircontrol.gestures.GestureDetector
import com.aircontrol.tracking.HandTracker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

interface AirControlService {
    val isRunning: Boolean
    val currentGestureLabel: StateFlow<String>
    suspend fun start()
    suspend fun stop()
}

/**
 * Lightweight coordinator used by UI/tests. The production camera ownership is
 * handled by CameraService; callers should not run this at the same time as the
 * foreground camera service.
 */
@Singleton
class AirControlServiceImpl @Inject constructor(
    private val handTracker: HandTracker,
    private val gestureDetector: GestureDetector,
) : AirControlService {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lifecycleMutex = Mutex()
    private val jobs = mutableListOf<Job>()

    private val _isRunning = AtomicBoolean(false)
    override val isRunning: Boolean get() = _isRunning.get()

    private val _currentGestureLabel = MutableStateFlow("")
    override val currentGestureLabel: StateFlow<String> = _currentGestureLabel

    override suspend fun start() = lifecycleMutex.withLock {
        // H-05 Fix: Prevent conflict with CameraService (the production foreground service).
        // If CameraService is already running, don't start AirControlService to avoid
        // double-initializing MediaPipe and causing undefined behavior or crashes.
        if (com.aircontrol.camera.CameraService.isRunning.value) {
            Timber.w("CameraService is already running — skipping AirControlService start to avoid conflict")
            return@withLock
        }

        if (_isRunning.get()) {
            Timber.w("AirControl service already running")
            return@withLock
        }
        Timber.i("Starting AirControl service")
        try {
            handTracker.initialize()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "Failed to initialize hand tracker")
            _isRunning.set(false)
            return@withLock
        }
        _isRunning.set(true)

        synchronized(jobs) {
            // Collect hand frames and feed to gesture detector
            jobs.add(scope.launch {
                handTracker.handFrames.collect { frame ->
                    try {
                        // Suspending variant: never blocks the collector thread with runBlocking.
                        gestureDetector.processHandFrameSuspending(frame)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.e(e, "Error processing hand frame — skipping")
                    }
                }
            })

            // Collect gesture events for label updates
            jobs.add(scope.launch {
                gestureDetector.gestureEvents.collect { event ->
                    try {
                        val label = when (event) {
                            is com.aircontrol.gesture.model.GestureEvent.Swipe ->
                                "Swipe ${event.direction}"
                            is com.aircontrol.gesture.model.GestureEvent.Pinch ->
                                "Pinch ${event.phase}"
                            is com.aircontrol.gesture.model.GestureEvent.PoseTriggered ->
                                event.pose.name
                            is com.aircontrol.gesture.model.GestureEvent.CustomGestureTriggered ->
                                "Custom: ${event.gestureName}"
                            is com.aircontrol.gesture.model.GestureEvent.Armed ->
                                "Armed"
                            is com.aircontrol.gesture.model.GestureEvent.Disarmed ->
                                "Disarmed"
                            is com.aircontrol.gesture.model.GestureEvent.CursorMoved ->
                                "" // Don't update label for cursor moves
                            is com.aircontrol.gesture.model.GestureEvent.PalmHome ->
                                "Palm Home"
                        }
                        if (label.isNotEmpty()) {
                            _currentGestureLabel.value = label
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Timber.e(e, "Error processing gesture event label — skipping")
                    }
                }
            })
        }

        Timber.i("AirControl service started")
    }

    override suspend fun stop() = lifecycleMutex.withLock {
        if (!_isRunning.get()) {
            Timber.w("AirControl service not running")
            return@withLock
        }
        Timber.i("Stopping AirControl service")
        try {
            cancelJobs()
            handTracker.close()
            gestureDetector.reset()
        } finally {
            _isRunning.set(false)
            _currentGestureLabel.value = ""
            Timber.i("AirControl service stopped")
        }
    }

    /**
     * Resets internal state without cancelling the scope.
     * Useful when the singleton is reused after a stop.
     */
    fun reset() {
        cancelJobs()
        _isRunning.set(false)
        _currentGestureLabel.value = ""
        Timber.i("AirControl service reset")
    }

    private fun cancelJobs() {
        val snapshot = synchronized(jobs) {
            val copy = jobs.toList()
            jobs.clear()
            copy
        }
        snapshot.forEach { it.cancel() }
    }
}
