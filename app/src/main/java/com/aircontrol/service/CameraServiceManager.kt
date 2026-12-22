package com.aircontrol.service

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.aircontrol.camera.CameraService
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * M-01 Fix: Centralized service manager for CameraService start/stop operations.
 * 
 * Previously, HomeViewModel and SettingsViewModel both had identical
 * startTrackingService() and stopTrackingService() methods. This duplication
 * was a maintenance hazard — if the start logic changed, it had to change in
 * two places. This manager provides a single source of truth.
 * 
 * Usage:
 * ```kotlin
 * @Inject lateinit var serviceManager: CameraServiceManager
 * 
 * fun enableTracking() {
 *     serviceManager.startTracking()
 * }
 * 
 * fun disableTracking() {
 *     serviceManager.stopTracking()
 * }
 * ```
 */
@Singleton
class CameraServiceManager @Inject constructor(
    @ApplicationContext private val appContext: Context,
) {
    /**
     * Whether the accessibility service's watchdog may bring the camera session
     * back after it disappears.
     *
     * Normally true - that is the whole point of the watchdog (a session killed by
     * memory pressure or a camera-hal crash must not stay dead). It is turned off
     * while something else needs exclusive ownership of the camera, e.g. the debug
     * screen, which binds the camera itself and would otherwise lose it again five
     * seconds later to the watchdog. Deliberate user stops do not need this: they
     * turn the master switch off, which the watchdog already honours.
     */
    @Volatile
    var autoReviveEnabled: Boolean = true

    enum class StartResult {
        STARTED,
        ALREADY_ACTIVE,
        MISSING_PERMISSION,
        KEYGUARD_LOCKED,
        FAILED,
    }

    /**
     * Starts the camera tracking foreground service.
     * Safe to call multiple times — guards preconditions before issuing
     * `startForegroundService` so Android 12–15 never receives an unfulfilled
     * foreground-service start token.
     */
    fun startTracking() {
        startTrackingWithResult()
    }

    /** Same as [startTracking], returning whether the foreground start was issued. */
    fun startTrackingWithResult(): StartResult {
        if (ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Timber.w("Skipping CameraService start: CAMERA permission not granted")
            return StartResult.MISSING_PERMISSION
        }
        val km = appContext.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (km?.isKeyguardLocked == true) {
            Timber.i("Skipping CameraService start: device keyguard is locked")
            return StartResult.KEYGUARD_LOCKED
        }
        val state = CameraService.serviceState.value
        if (state.desiredTrackingEnabled && !state.isPaused && state.actualState in setOf(
                com.aircontrol.camera.TrackingState.STARTING,
                com.aircontrol.camera.TrackingState.RUNNING,
                com.aircontrol.camera.TrackingState.WAITING_FOR_CAMERA,
            )
        ) {
            Timber.d("CameraService already active (%s); skipping duplicate startForegroundService", state.actualState)
            return StartResult.ALREADY_ACTIVE
        }
        return runCatching {
            val intent = Intent(appContext, CameraService::class.java).apply {
                action = CameraService.ACTION_START
            }
            ContextCompat.startForegroundService(appContext, intent)
            Timber.i("Camera tracking foreground service start requested")
            StartResult.STARTED
        }.getOrElse { error ->
            Timber.e(error, "Failed to start CameraService")
            StartResult.FAILED
        }
    }

    /**
     * Stops the camera tracking foreground service.
     * Safe to call multiple times — CameraService handles idempotency internally.
     */
    fun stopTracking() {
        // A STARTING/WAITING session is still owned by CameraService and must
        // receive the disable event. Guard on desired ownership, not only on
        // isRunning (which is intentionally false until CameraX is ready).
        val state = CameraService.serviceState.value
        if (!state.desiredTrackingEnabled &&
            state.actualState == com.aircontrol.camera.TrackingState.STOPPED
        ) return
        runCatching {
            val intent = Intent(appContext, CameraService::class.java).apply {
                action = CameraService.ACTION_STOP
            }
            appContext.startService(intent)
            Timber.i("Camera tracking foreground service stop requested")
        }.onFailure { error ->
            Timber.e(error, "Failed to stop CameraService")
        }
    }

    /**
     * Pauses camera tracking (keeps service alive but stops processing).
     *
     * Fix (audit #21): [systemInitiated] marks screen-off pauses, which the
     * watchdog may auto-revive; a user pause (default) is sticky.
     */
    fun pauseTracking(systemInitiated: Boolean = false) {
        val state = CameraService.serviceState.value
        if (state.actualState == com.aircontrol.camera.TrackingState.STOPPED ||
            state.actualState == com.aircontrol.camera.TrackingState.STOPPING
        ) return
        runCatching {
            val intent = Intent(appContext, CameraService::class.java).apply {
                action = if (systemInitiated) CameraService.ACTION_SYSTEM_PAUSE else CameraService.ACTION_PAUSE
            }
            appContext.startService(intent)
            Timber.i("Camera tracking pause requested")
        }.onFailure { error ->
            Timber.e(error, "Failed to pause CameraService")
        }
    }

    /**
     * Resumes camera tracking after pause.
     */
    fun resumeTracking() {
        val state = CameraService.serviceState.value
        if (!state.desiredTrackingEnabled && state.actualState == com.aircontrol.camera.TrackingState.STOPPED) return
        runCatching {
            val intent = Intent(appContext, CameraService::class.java).apply {
                action = CameraService.ACTION_RESUME
            }
            appContext.startService(intent)
            Timber.i("Camera tracking resume requested")
        }.onFailure { error ->
            Timber.e(error, "Failed to resume CameraService")
        }
    }

    /**
     * Returns true if the camera service is currently running.
     */
    fun isTracking(): Boolean {
        val state = CameraService.serviceState.value
        return state.desiredTrackingEnabled && state.actualState !in setOf(
            com.aircontrol.camera.TrackingState.STOPPED,
            com.aircontrol.camera.TrackingState.STOPPING,
            com.aircontrol.camera.TrackingState.FAILED,
        )
    }

    /**
     * Returns true if the camera service is currently paused.
     */
    fun isPaused(): Boolean = CameraService.isPaused.value
}
