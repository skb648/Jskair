package com.aircontrol.data.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.aircontrol.accessibility.GestureAction
import com.aircontrol.data.model.CursorResponseProfile
import com.aircontrol.data.model.CustomGesture
import com.aircontrol.data.model.CustomGestureDirection
import com.aircontrol.data.model.CustomGesturePose
import com.aircontrol.data.model.CustomGestureTrigger
import com.aircontrol.data.model.FingerType
import com.aircontrol.data.model.GestureMapConfig
import com.aircontrol.data.model.GestureMapEntry
import com.aircontrol.data.model.HandPreference
import com.aircontrol.data.model.UserPreferences
import com.aircontrol.di.ApplicationScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import androidx.annotation.VisibleForTesting
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

private object PreferencesKeys {
    val GESTURES_ENABLED = booleanPreferencesKey("gestures_enabled")
    val SENSITIVITY = intPreferencesKey("sensitivity")
    val HAND_PREFERENCE = stringPreferencesKey("hand_preference")
    val ANALYSIS_FPS = intPreferencesKey("analysis_fps")
    val CURSOR_ENABLED = booleanPreferencesKey("cursor_enabled")
    val HAPTIC_FEEDBACK = booleanPreferencesKey("haptic_feedback")
    val ONBOARDING_COMPLETED = booleanPreferencesKey("onboarding_completed")
    val CURSOR_SPEED = intPreferencesKey("cursor_speed")
    val HOLD_DURATION = intPreferencesKey("hold_duration")
    val BATTERY_SAVER = booleanPreferencesKey("battery_saver")
    val START_ON_BOOT = booleanPreferencesKey("start_on_boot")
    val STATUS_PILL_ENABLED = booleanPreferencesKey("status_pill_enabled")
    val GESTURE_MAP_JSON = stringPreferencesKey("gesture_map_json")
    val GESTURE_MAP_VERSION = intPreferencesKey("gesture_map_version")
    val CALIBRATED_HAND_SIZE_MM = floatPreferencesKey("calibrated_hand_size_mm")
    val CALIBRATED_PINCH_DISTANCE_MM = floatPreferencesKey("calibrated_pinch_distance_mm")
    val IS_CALIBRATED = booleanPreferencesKey("is_calibrated")
    val CUSTOM_GESTURES_JSON = stringPreferencesKey("custom_gestures_json")
    val DWELL_ENABLED = booleanPreferencesKey("dwell_enabled")
    val DWELL_DURATION_MS = intPreferencesKey("dwell_duration_ms")
    val STATIONARY_CLICK_ENABLED = booleanPreferencesKey("stationary_click_enabled")
    val PALM_HOME_ENABLED = booleanPreferencesKey("palm_home_enabled")
    val SWIPE_REQUIRES_OPEN_HAND = booleanPreferencesKey("swipe_requires_open_hand")
    val INVERT_SCROLL_DIRECTION = booleanPreferencesKey("invert_scroll_direction")
    val SIT_BACK_MODE = booleanPreferencesKey("sit_back_mode")
    val REDUCED_MOTION = booleanPreferencesKey("reduced_motion")
    val CURSOR_GAIN = intPreferencesKey("cursor_gain")
    val EYE_TRACKING_ENABLED = booleanPreferencesKey("eye_tracking_enabled")
    val GAZE_SENSITIVITY = intPreferencesKey("gaze_sensitivity")
    val GAZE_INVERT_X = booleanPreferencesKey("gaze_invert_x")
    val BLINK_CLICK_ENABLED = booleanPreferencesKey("blink_click_enabled")
    val BLINK_WINDOW_MS = intPreferencesKey("blink_window_ms")
    val NATIVE_HID_MOUSE_ENABLED = booleanPreferencesKey("native_hid_mouse_enabled")
    val GAZE_CALIBRATION = stringPreferencesKey("gaze_calibration")
    val PERSONALIZED_GAZE_CALIBRATION = stringPreferencesKey("personalized_gaze_calibration")
    val CURSOR_RESPONSE_PROFILE = stringPreferencesKey("cursor_response_profile")
    val GPU_ACCELERATION_ENABLED = booleanPreferencesKey("gpu_acceleration_enabled")
    val GPU_DEFAULT_MIGRATED_V2 = booleanPreferencesKey("gpu_default_migrated_v2")
    val AUTO_FPS_MATCH = booleanPreferencesKey("auto_fps_match")
}

@Singleton
class SettingsRepositoryImpl @Inject constructor(
    private val dataStore: DataStore<Preferences>,
    // Bug #22 Fix: Application-scoped CoroutineScope for background DataStore
    // write-back operations (e.g., persisting gesture-map migrations). Previously
    // this used GlobalScope.launch, which is an unstructured, leak-prone pattern —
    // GlobalScope coroutines have no parent job and can outlive the application's
    // meaningful lifecycle, making them impossible to cancel or test reliably.
    // The injected scope is provided by AppModule with a SupervisorJob +
    // Dispatchers.Default, so it's properly structured and cancellable.
    @ApplicationScope private val applicationScope: CoroutineScope,
) : SettingsRepository {

    override val userPreferences: Flow<UserPreferences> = dataStore.data
        .catch { exception ->
            if (exception is IOException) {
                Timber.e(exception, "DataStore corruption detected - resetting to defaults")
                // Corruption logged via Timber; UI observes fallback defaults
                emit(emptyPreferences())
            } else {
                throw exception
            }
        }
        .map { preferences ->
            mapPreferences(preferences)
        }

    override val gestureMapConfig: Flow<GestureMapConfig> = dataStore.data
        .catch { exception ->
            if (exception is IOException) {
                Timber.e(exception, "DataStore corruption detected - resetting gesture map to defaults")
                // Corruption logged via Timber; UI observes fallback defaults
                emit(emptyPreferences())
            } else {
                throw exception
            }
        }
        .map { preferences ->
            mapGestureMapConfig(preferences)
        }

    override suspend fun updateGesturesEnabled(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.GESTURES_ENABLED] = enabled
        }
        Timber.d("Updated gesturesEnabled: %s", enabled)
    }

    override suspend fun updateSensitivity(sensitivity: Int) {
        val clamped = sensitivity.coerceIn(0, 100)
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.SENSITIVITY] = clamped
        }
        Timber.d("Updated sensitivity: %d", clamped)
    }

    override suspend fun updateHandPreference(preference: HandPreference) {
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.HAND_PREFERENCE] = preference.name
        }
        Timber.d("Updated handPreference: %s", preference.name)
    }

    override suspend fun updateAnalysisFps(fps: Int) {
        val validFps = if (fps in VALID_FPS_SET) fps else DEFAULT_FPS
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.ANALYSIS_FPS] = validFps
        }
        Timber.d("Updated analysisFps: %d", validFps)
    }

    override suspend fun updateCursorEnabled(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.CURSOR_ENABLED] = enabled
        }
        Timber.d("Updated cursorEnabled: %s", enabled)
    }

    override suspend fun updateHapticFeedback(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.HAPTIC_FEEDBACK] = enabled
        }
        Timber.d("Updated hapticFeedback: %s", enabled)
    }

    override suspend fun updateOnboardingCompleted(completed: Boolean) {
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.ONBOARDING_COMPLETED] = completed
        }
        Timber.d("Updated onboardingCompleted: %s", completed)
    }

    override suspend fun updateCursorSpeed(speed: Int) {
        val clamped = speed.coerceIn(1, 100)
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.CURSOR_SPEED] = clamped
        }
        Timber.d("Updated cursorSpeed: %d", clamped)
    }

    override suspend fun updateHoldDuration(durationMs: Int) {
        val clamped = durationMs.coerceIn(200, 2000)
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.HOLD_DURATION] = clamped
        }
        Timber.d("Updated holdDuration: %d", clamped)
    }

    override suspend fun updateBatterySaver(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.BATTERY_SAVER] = enabled
        }
        Timber.d("Updated batterySaver: %s", enabled)
    }

    override suspend fun updateStartOnBoot(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.START_ON_BOOT] = enabled
        }
        Timber.d("Updated startOnBoot: %s", enabled)
    }

    override suspend fun updateStatusPillEnabled(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.STATUS_PILL_ENABLED] = enabled
        }
        Timber.d("Updated statusPillEnabled: %s", enabled)
    }

    override suspend fun updateCalibrationData(handSizeMm: Float, pinchDistanceMm: Float) {
        require(handSizeMm.isFinite() && handSizeMm > 0f && pinchDistanceMm.isFinite() && pinchDistanceMm > 0f) {
            "Invalid calibration dimensions: handSizeMm=$handSizeMm pinchDistanceMm=$pinchDistanceMm"
        }
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.CALIBRATED_HAND_SIZE_MM] = handSizeMm
            preferences[PreferencesKeys.CALIBRATED_PINCH_DISTANCE_MM] = pinchDistanceMm
            preferences[PreferencesKeys.IS_CALIBRATED] = true
        }
        Timber.d("Updated calibration data: handSize=%.1fmm, pinchDist=%.1fmm", handSizeMm, pinchDistanceMm)
    }

    override suspend fun updateDwellEnabled(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.DWELL_ENABLED] = enabled
        }
        Timber.d("Updated dwellEnabled: %s", enabled)
    }

    override suspend fun updateDwellDuration(durationMs: Int) {
        val clamped = durationMs.coerceIn(400, 3000)
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.DWELL_DURATION_MS] = clamped
        }
        Timber.d("Updated dwellDuration: %d", clamped)
    }

    override suspend fun updateStationaryClickEnabled(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.STATIONARY_CLICK_ENABLED] = enabled
        }
        Timber.d("Updated stationaryClickEnabled: %s", enabled)
    }

    override suspend fun updatePalmHomeEnabled(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.PALM_HOME_ENABLED] = enabled
        }
        Timber.d("Updated palmHomeEnabled: %s", enabled)
    }

    override suspend fun updateInvertScrollDirection(invert: Boolean) {
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.INVERT_SCROLL_DIRECTION] = invert
        }
        Timber.d("Updated invertScrollDirection: %s", invert)
    }

    override suspend fun updateSitBackMode(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.SIT_BACK_MODE] = enabled
        }
        Timber.d("Updated sitBackMode: %s", enabled)
    }

    override suspend fun updateReducedMotion(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.REDUCED_MOTION] = enabled
        }
        Timber.d("Updated reducedMotion: %s", enabled)
    }

    override suspend fun updateCursorGain(gain: Int) {
        val clamped = gain.coerceIn(0, 100)
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.CURSOR_GAIN] = clamped
        }
        Timber.d("Updated cursorGain: %d", clamped)
    }

    override suspend fun updateEyeTrackingEnabled(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.EYE_TRACKING_ENABLED] = enabled
        }
        Timber.d("Updated eyeTrackingEnabled: %s", enabled)
    }

    override suspend fun updateGazeSensitivity(sensitivity: Int) {
        val clamped = sensitivity.coerceIn(0, 100)
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.GAZE_SENSITIVITY] = clamped
        }
        Timber.d("Updated gazeSensitivity: %d", clamped)
    }

    override suspend fun updateGazeInvertX(invert: Boolean) {
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.GAZE_INVERT_X] = invert
        }
        Timber.d("Updated gazeInvertX: %s", invert)
    }

    override suspend fun updateBlinkClickEnabled(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.BLINK_CLICK_ENABLED] = enabled
        }
        Timber.d("Updated blinkClickEnabled: %s", enabled)
    }

    override suspend fun updateBlinkAndEyeTracking(blinkEnabled: Boolean, eyeTrackingEnabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.BLINK_CLICK_ENABLED] = blinkEnabled
            preferences[PreferencesKeys.EYE_TRACKING_ENABLED] = eyeTrackingEnabled
        }
        Timber.d("Updated blinkClickEnabled=%s eyeTrackingEnabled=%s", blinkEnabled, eyeTrackingEnabled)
    }

    override suspend fun updateBlinkWindowMs(durationMs: Int) {
        val clamped = durationMs.coerceIn(150, 500)
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.BLINK_WINDOW_MS] = clamped
        }
        Timber.d("Updated blinkWindowMs: %d", clamped)
    }

    override suspend fun updateNativeHidMouseEnabled(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.NATIVE_HID_MOUSE_ENABLED] = enabled
        }
        Timber.d("Updated nativeHidMouseEnabled: %b", enabled)
    }

    override suspend fun updateGazeCalibration(coeffs: String) {
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.GAZE_CALIBRATION] = coeffs
        }
        Timber.d("Updated gazeCalibration")
    }

    override suspend fun updatePersonalizedGazeCalibration(json: String) {
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.PERSONALIZED_GAZE_CALIBRATION] = json
        }
        Timber.d("Updated personalizedGazeCalibration (length=%d)", json.length)
    }

    override suspend fun updateCursorResponseProfile(profile: CursorResponseProfile) {
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.CURSOR_RESPONSE_PROFILE] = profile.name
        }
        Timber.d("Updated cursorResponseProfile: %s", profile.name)
    }

    override suspend fun updateGpuAccelerationEnabled(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.GPU_ACCELERATION_ENABLED] = enabled
            preferences[PreferencesKeys.GPU_DEFAULT_MIGRATED_V2] = true
        }
        Timber.d("Updated gpuAccelerationEnabled: %b", enabled)
    }

    override suspend fun updateAutoFpsMatch(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.AUTO_FPS_MATCH] = enabled
        }
        Timber.d("Updated autoFpsMatch: %b", enabled)
    }

    override suspend fun updateGestureAction(key: String, action: String) {
        val parsedAction = runCatching { GestureAction.valueOf(action) }
            .getOrElse { exception ->
                Timber.w(exception, "Invalid gesture action '%s'; storing NONE", action)
                GestureAction.NONE
            }

        dataStore.edit { preferences ->
            val currentConfig = mapGestureMapConfig(preferences, scheduleMigration = false)
            val updatedEntries = if (currentConfig.entries.any { it.key == key }) {
                currentConfig.entries.map { entry ->
                    if (entry.key == key) entry.copy(action = parsedAction) else entry
                }
            } else {
                currentConfig.entries
            }
            val updatedConfig = currentConfig.copy(entries = updatedEntries)
            preferences[PreferencesKeys.GESTURE_MAP_JSON] = serializeGestureMap(updatedConfig)
            preferences[PreferencesKeys.GESTURE_MAP_VERSION] = updatedConfig.schemaVersion
        }
        Timber.d("Updated gesture action: %s → %s", key, parsedAction)
    }

    override suspend fun swapGestureActions(keyA: String, keyB: String) {
        if (keyA == keyB) return
        dataStore.edit { preferences ->
            val currentConfig = mapGestureMapConfig(preferences, scheduleMigration = false)
            val entryA = currentConfig.entries.find { it.key == keyA } ?: return@edit
            val entryB = currentConfig.entries.find { it.key == keyB } ?: return@edit
            val updatedEntries = currentConfig.entries.map { entry ->
                when (entry.key) {
                    keyA -> entry.copy(action = entryB.action)
                    keyB -> entry.copy(action = entryA.action)
                    else -> entry
                }
            }
            val updatedConfig = currentConfig.copy(entries = updatedEntries)
            preferences[PreferencesKeys.GESTURE_MAP_JSON] = serializeGestureMap(updatedConfig)
            preferences[PreferencesKeys.GESTURE_MAP_VERSION] = updatedConfig.schemaVersion
        }
        Timber.d("Swapped gesture actions: %s <-> %s", keyA, keyB)
    }

    override suspend fun replaceGestureMap(config: GestureMapConfig) {
        val migrated = GestureMapConfig.migrate(config)
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.GESTURE_MAP_JSON] = serializeGestureMap(migrated)
            preferences[PreferencesKeys.GESTURE_MAP_VERSION] = migrated.schemaVersion
        }
        Timber.d("Replaced gesture map (%d entries)", migrated.entries.size)
    }

    override suspend fun resetGestureMapToDefaults() {
        val defaults = GestureMapConfig()
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.GESTURE_MAP_JSON] = serializeGestureMap(defaults)
            preferences[PreferencesKeys.GESTURE_MAP_VERSION] = defaults.schemaVersion
        }
        Timber.d("Reset gesture map to defaults")
    }

    // ========== Custom gestures ==========

    override val customGestures: Flow<List<CustomGesture>> = dataStore.data
        .catch { exception ->
            if (exception is IOException) {
                Timber.e(exception, "DataStore corruption detected - resetting custom gestures to defaults")
                // Corruption logged via Timber; UI observes fallback defaults
                emit(emptyPreferences())
            } else {
                throw exception
            }
        }
        .map { preferences ->
            val json = preferences[PreferencesKeys.CUSTOM_GESTURES_JSON]
            if (json != null) deserializeCustomGestures(json) else emptyList()
        }

    override suspend fun addCustomGesture(gesture: CustomGesture) {
        dataStore.edit { preferences ->
            val current = (preferences[PreferencesKeys.CUSTOM_GESTURES_JSON]
                ?.let { deserializeCustomGestures(it) } ?: emptyList()).toMutableList()
            val index = current.indexOfFirst { it.id == gesture.id }
            if (index >= 0) {
                Timber.w("Duplicate gesture ID, replacing: %s", gesture.id)
                current[index] = gesture
            } else if (current.size < MAX_CUSTOM_GESTURES) {
                current.add(gesture)
            } else {
                Timber.w("Custom gesture limit reached (%d); ignoring add for %s", MAX_CUSTOM_GESTURES, gesture.id)
                return@edit
            }
            preferences[PreferencesKeys.CUSTOM_GESTURES_JSON] = serializeCustomGestures(current)
        }
        Timber.d("Added custom gesture: %s", gesture.name)
    }

    override suspend fun updateCustomGesture(gesture: CustomGesture) {
        dataStore.edit { preferences ->
            val current = (preferences[PreferencesKeys.CUSTOM_GESTURES_JSON]
                ?.let { deserializeCustomGestures(it) } ?: emptyList()).toMutableList()
            val index = current.indexOfFirst { it.id == gesture.id }
            if (index >= 0) {
                current[index] = gesture
                preferences[PreferencesKeys.CUSTOM_GESTURES_JSON] = serializeCustomGestures(current)
            } else {
                Timber.w("Custom gesture not found for update: %s", gesture.id)
            }
        }
        Timber.d("Updated custom gesture: %s", gesture.name)
    }

    override suspend fun deleteCustomGesture(gestureId: String) {
        dataStore.edit { preferences ->
            val current = (preferences[PreferencesKeys.CUSTOM_GESTURES_JSON]
                ?.let { deserializeCustomGestures(it) } ?: emptyList()).toMutableList()
            current.removeAll { it.id == gestureId }
            preferences[PreferencesKeys.CUSTOM_GESTURES_JSON] = serializeCustomGestures(current)
        }
        Timber.d("Deleted custom gesture: %s", gestureId)
    }

    override suspend fun enableCustomGesture(gestureId: String, enabled: Boolean) {
        dataStore.edit { preferences ->
            val current = (preferences[PreferencesKeys.CUSTOM_GESTURES_JSON]
                ?.let { deserializeCustomGestures(it) } ?: emptyList()).toMutableList()
            val index = current.indexOfFirst { it.id == gestureId }
            if (index >= 0) {
                current[index] = current[index].copy(isEnabled = enabled)
                preferences[PreferencesKeys.CUSTOM_GESTURES_JSON] = serializeCustomGestures(current)
            } else {
                Timber.w("Custom gesture not found for enable/disable: %s", gestureId)
            }
        }
        Timber.d("Custom gesture %s: enabled=%s", gestureId, enabled)
    }

    override suspend fun updateSwipeRequiresOpenHand(enabled: Boolean) {
        dataStore.edit { preferences ->
            preferences[PreferencesKeys.SWIPE_REQUIRES_OPEN_HAND] = enabled
        }
        Timber.d("Updated swipeRequiresOpenHand: %s", enabled)
    }

    private fun mapPreferences(preferences: Preferences): UserPreferences {
        val rawFps = preferences[PreferencesKeys.ANALYSIS_FPS] ?: DEFAULT_FPS
        val handSize = preferences[PreferencesKeys.CALIBRATED_HAND_SIZE_MM] ?: 0f
        val pinchDist = preferences[PreferencesKeys.CALIBRATED_PINCH_DISTANCE_MM] ?: 0f
        val safeHandSize = if (handSize.isFinite() && handSize >= 0f) handSize else 0f
        val safePinchDist = if (pinchDist.isFinite() && pinchDist >= 0f) pinchDist else 0f
        return UserPreferences(
            gesturesEnabled = preferences[PreferencesKeys.GESTURES_ENABLED] ?: true,
            sensitivity = (preferences[PreferencesKeys.SENSITIVITY] ?: 70).coerceIn(0, 100),
            handPreference = preferences[PreferencesKeys.HAND_PREFERENCE]
                ?.let { stored -> runCatching { HandPreference.valueOf(stored) }.getOrNull() }
                ?: HandPreference.ANY,
            analysisFps = if (rawFps in VALID_FPS_SET) rawFps else DEFAULT_FPS,
            cursorEnabled = preferences[PreferencesKeys.CURSOR_ENABLED] ?: true,
            hapticFeedback = preferences[PreferencesKeys.HAPTIC_FEEDBACK] ?: true,
            onboardingCompleted = preferences[PreferencesKeys.ONBOARDING_COMPLETED] ?: false,
            cursorSpeed = (preferences[PreferencesKeys.CURSOR_SPEED] ?: 50).coerceIn(1, 100),
            holdDuration = (preferences[PreferencesKeys.HOLD_DURATION] ?: 600).coerceIn(200, 2000),
            batterySaver = preferences[PreferencesKeys.BATTERY_SAVER] ?: false,
            startOnBoot = preferences[PreferencesKeys.START_ON_BOOT] ?: false,
            statusPillEnabled = preferences[PreferencesKeys.STATUS_PILL_ENABLED] ?: true, // Fix (verified E2): pill defaults ON
            calibratedHandSizeMm = safeHandSize,
            calibratedPinchDistanceMm = safePinchDist,
            isCalibrated = (preferences[PreferencesKeys.IS_CALIBRATED] ?: false) &&
                safeHandSize > 0f && safePinchDist > 0f,
            dwellEnabled = preferences[PreferencesKeys.DWELL_ENABLED] ?: false,
            dwellDurationMs = (preferences[PreferencesKeys.DWELL_DURATION_MS] ?: 800).coerceIn(400, 3000),
            stationaryClickEnabled = preferences[PreferencesKeys.STATIONARY_CLICK_ENABLED] ?: true,
            palmHomeEnabled = preferences[PreferencesKeys.PALM_HOME_ENABLED] ?: false,
            // Fix A-11: on by default. "The page scrolled when I only moved the
            // pointer" was the most common accidental action.
            swipeRequiresOpenHand = preferences[PreferencesKeys.SWIPE_REQUIRES_OPEN_HAND] ?: true,
            invertScrollDirection = preferences[PreferencesKeys.INVERT_SCROLL_DIRECTION] ?: false,
            sitBackMode = preferences[PreferencesKeys.SIT_BACK_MODE] ?: false,
            reducedMotion = preferences[PreferencesKeys.REDUCED_MOTION] ?: false,
            cursorGain = (preferences[PreferencesKeys.CURSOR_GAIN] ?: 50).coerceIn(0, 100),
            eyeTrackingEnabled = preferences[PreferencesKeys.EYE_TRACKING_ENABLED] ?: false,
            gazeSensitivity = (preferences[PreferencesKeys.GAZE_SENSITIVITY] ?: 50).coerceIn(0, 100),
            gazeInvertX = preferences[PreferencesKeys.GAZE_INVERT_X] ?: true,
            blinkClickEnabled = preferences[PreferencesKeys.BLINK_CLICK_ENABLED] ?: false,
            blinkWindowMs = (preferences[PreferencesKeys.BLINK_WINDOW_MS] ?: 250).coerceIn(150, 500),
            nativeHidMouseEnabled = preferences[PreferencesKeys.NATIVE_HID_MOUSE_ENABLED] ?: false,
            gazeCalibration = preferences[PreferencesKeys.GAZE_CALIBRATION] ?: "",
            personalizedGazeCalibration = preferences[PreferencesKeys.PERSONALIZED_GAZE_CALIBRATION] ?: "",
            cursorResponseProfile = preferences[PreferencesKeys.CURSOR_RESPONSE_PROFILE]
                ?.let { stored -> runCatching { CursorResponseProfile.valueOf(stored) }.getOrNull() }
                ?: CursorResponseProfile.BALANCED,
            gpuAccelerationEnabled = resolveGpuAcceleration(preferences),
            autoFpsMatch = preferences[PreferencesKeys.AUTO_FPS_MATCH] ?: false,
        )
    }

    private val gpuMigrationScheduled = AtomicBoolean(false)
    private val gestureMapMigrationScheduled = AtomicBoolean(false)

    private fun resolveGpuAcceleration(preferences: Preferences): Boolean {
        val storedGpu = preferences[PreferencesKeys.GPU_ACCELERATION_ENABLED]
        val migrated = preferences[PreferencesKeys.GPU_DEFAULT_MIGRATED_V2] ?: false
        if (!migrated && storedGpu == true) {
            if (gpuMigrationScheduled.compareAndSet(false, true)) {
                applicationScope.launch {
                    runCatching {
                        dataStore.edit { prefs ->
                            prefs[PreferencesKeys.GPU_ACCELERATION_ENABLED] = false
                            prefs[PreferencesKeys.GPU_DEFAULT_MIGRATED_V2] = true
                        }
                        Timber.i("Migrated legacy gpu_acceleration_enabled=true to safe CPU default")
                    }.onFailure {
                        gpuMigrationScheduled.set(false)
                        Timber.w(it, "Failed to persist GPU default migration")
                    }
                }
            }
            return false
        }
        return storedGpu ?: false
    }

    private fun mapGestureMapConfig(
        preferences: Preferences,
        scheduleMigration: Boolean = true,
    ): GestureMapConfig {
        val json = preferences[PreferencesKeys.GESTURE_MAP_JSON]
        val version = preferences[PreferencesKeys.GESTURE_MAP_VERSION] ?: 1

        return if (json != null) {
            val config = deserializeGestureMap(json, version)
            val migrated = GestureMapConfig.migrate(config)
            if (scheduleMigration && migrated != config && gestureMapMigrationScheduled.compareAndSet(false, true)) {
                applicationScope.launch {
                    runCatching {
                        dataStore.edit { prefs ->
                            prefs[PreferencesKeys.GESTURE_MAP_JSON] = serializeGestureMap(migrated)
                            prefs[PreferencesKeys.GESTURE_MAP_VERSION] = migrated.schemaVersion
                        }
                        Timber.i("Persisted gesture map migration to schema version %d", migrated.schemaVersion)
                    }.onFailure {
                        gestureMapMigrationScheduled.set(false)
                        Timber.w(it, "Failed to persist gesture map migration")
                    }
                }
            }
            migrated
        } else {
            GestureMapConfig()
        }
    }

    /**
     * Serializes the gesture map to JSON format.
     * Robust against labels containing special characters (|, ;).
     */
    @VisibleForTesting
    internal fun serializeGestureMap(config: GestureMapConfig): String {
        val jsonArray = JSONArray()
        for (entry in config.entries) {
            val jsonObj = JSONObject().apply {
                put("key", entry.key)
                put("label", entry.label)
                put("action", entry.action.name)
            }
            jsonArray.put(jsonObj)
        }
        return jsonArray.toString()
    }

    /**
     * Deserializes the gesture map from JSON format.
     * Falls back to legacy pipe-delimited format for backward compatibility.
     */
    @VisibleForTesting
    internal fun deserializeGestureMap(json: String, version: Int): GestureMapConfig {
        // Try JSON format first
        val entries = try {
            val jsonArray = JSONArray(json)
            val count = jsonArray.length().coerceAtMost(MAX_GESTURE_MAP_ENTRIES)
            (0 until count).mapNotNull { i ->
                try {
                    val jsonObj = jsonArray.optJSONObject(i) ?: return@mapNotNull null
                    val key = jsonObj.getString("key").take(MAX_NAME_LEN)
                    val label = jsonObj.getString("label").take(MAX_NAME_LEN)
                    if (key.isBlank()) return@mapNotNull null
                    GestureMapEntry(
                        key = key,
                        label = label,
                        action = GestureAction.valueOf(jsonObj.getString("action")),
                    )
                } catch (e: Exception) {
                    Timber.w(e, "Failed to parse gesture map entry at index %d", i)
                    null
                }
            }
        } catch (e: Exception) {
            // Fallback: try legacy pipe-delimited format for backward compatibility
            Timber.w(e, "JSON parse failed, trying legacy format")
            deserializeGestureMapLegacy(json)
        }

        return GestureMapConfig(
            schemaVersion = version,
            entries = entries,
        )
    }

    /**
     * Legacy deserializer for the old pipe-delimited format.
     * Kept for backward compatibility with existing user data.
     */
    private fun deserializeGestureMapLegacy(json: String): List<GestureMapEntry> {
        return json.split(";").take(MAX_GESTURE_MAP_ENTRIES)
            .map { it.trim() }.filter { it.isNotEmpty() }.mapNotNull { segment ->
                val parts = segment.split("|")
                if (parts.size == 3 && parts[0].isNotBlank()) {
                    try {
                        GestureMapEntry(
                            key = parts[0].take(MAX_NAME_LEN),
                            label = parts[1].take(MAX_NAME_LEN),
                            action = GestureAction.valueOf(parts[2]),
                        )
                    } catch (e: Exception) {
                        Timber.w(e, "Failed to parse legacy gesture map entry: %s", segment)
                        null
                    }
                } else null
            }
    }

    /**
     * Serializes custom gestures to JSON.
     */
    @VisibleForTesting
    internal fun serializeCustomGestures(gestures: List<CustomGesture>): String {
        val jsonArray = JSONArray()
        for (gesture in gestures.take(MAX_CUSTOM_GESTURES)) {
            val jsonObj = JSONObject().apply {
                put("id", gesture.id.take(MAX_ID_LEN))
                put("name", gesture.name.take(MAX_NAME_LEN))
                put("description", gesture.description.take(MAX_DESC_LEN))
                put("action", gesture.action.name)
                put("isEnabled", gesture.isEnabled)
                put("createdAtMs", gesture.createdAtMs)

                // Serialize trigger
                val triggerObj = when (gesture.triggerPose) {
                    is CustomGestureTrigger.PoseWithDirection -> {
                        JSONObject().apply {
                            put("type", "pose_with_direction")
                            put("pose", gesture.triggerPose.pose.name)
                            put("direction", gesture.triggerPose.direction.name)
                        }
                    }
                    is CustomGestureTrigger.FingerCount -> {
                        JSONObject().apply {
                            put("type", "finger_count")
                            put("extendedFingers", gesture.triggerPose.extendedFingers)
                            put("whichFingers", JSONArray().apply {
                                gesture.triggerPose.whichFingers.forEach { put(it.name) }
                            })
                        }
                    }
                    is CustomGestureTrigger.LandmarkTemplateTrigger -> {
                        // Bug: Custom Gestures Not Triggering Fix — Serialize the
                        // landmark template (gestureId, name, normalizedDistances).
                        JSONObject().apply {
                            put("type", "landmark_template")
                            put("templateGestureId", gesture.triggerPose.template.gestureId.take(MAX_ID_LEN))
                            put("templateName", gesture.triggerPose.template.name.take(MAX_NAME_LEN))
                            put("templateDistances", JSONArray().apply {
                                gesture.triggerPose.template.normalizedDistances
                                    .take(MAX_TEMPLATE_DISTANCES)
                                    .filter { it.isFinite() }
                                    .forEach { put(it) }
                            })
                        }
                    }
                }
                put("trigger", triggerObj)
            }
            jsonArray.put(jsonObj)
        }
        return jsonArray.toString()
    }

    /**
     * Deserializes custom gestures from JSON.
     */
    @VisibleForTesting
    internal fun deserializeCustomGestures(json: String): List<CustomGesture> {
        return try {
            val jsonArray = JSONArray(json)
            val count = jsonArray.length().coerceAtMost(MAX_CUSTOM_GESTURES)
            (0 until count).mapNotNull { i ->
                try {
                    val jsonObj = jsonArray.optJSONObject(i) ?: return@mapNotNull null
                    val id = jsonObj.getString("id").take(MAX_ID_LEN)
                    val name = jsonObj.getString("name").take(MAX_NAME_LEN)
                    if (id.isBlank() || name.isBlank()) return@mapNotNull null
                    val triggerObj = jsonObj.getJSONObject("trigger")
                    val trigger = when (triggerObj.getString("type")) {
                        "pose_with_direction" -> CustomGestureTrigger.PoseWithDirection(
                            pose = CustomGesturePose.valueOf(triggerObj.getString("pose")),
                            direction = CustomGestureDirection.valueOf(triggerObj.getString("direction")),
                        )
                        "finger_count" -> {
                            val fingersArray = triggerObj.getJSONArray("whichFingers")
                            val fingerCount = fingersArray.length().coerceAtMost(5)
                            val fingers = (0 until fingerCount).mapTo(mutableSetOf()) {
                                FingerType.valueOf(fingersArray.getString(it))
                            }
                            CustomGestureTrigger.FingerCount(
                                extendedFingers = triggerObj.getInt("extendedFingers").coerceIn(0, 5),
                                whichFingers = fingers,
                            )
                        }
                        "landmark_template" -> {
                            val templateGestureId = triggerObj.getString("templateGestureId").take(MAX_ID_LEN)
                            val templateName = triggerObj.getString("templateName").take(MAX_NAME_LEN)
                            val distancesArray = triggerObj.getJSONArray("templateDistances")
                            if (distancesArray.length() > MAX_TEMPLATE_DISTANCES) return@mapNotNull null
                            val distances = (0 until distancesArray.length()).map {
                                val v = distancesArray.getDouble(it).toFloat()
                                if (!v.isFinite()) return@mapNotNull null
                                v
                            }
                            if (distances.isEmpty()) return@mapNotNull null
                            CustomGestureTrigger.LandmarkTemplateTrigger(
                                template = com.aircontrol.gesture.model.LandmarkTemplate(
                                    gestureId = templateGestureId,
                                    name = templateName,
                                    normalizedDistances = distances,
                                ),
                            )
                        }
                        else -> null
                    } ?: return@mapNotNull null

                    CustomGesture(
                        id = id,
                        name = name,
                        description = jsonObj.optString("description", "").take(MAX_DESC_LEN),
                        triggerPose = trigger,
                        action = GestureAction.valueOf(jsonObj.getString("action")),
                        isEnabled = jsonObj.optBoolean("isEnabled", true),
                        createdAtMs = jsonObj.optLong("createdAtMs", System.currentTimeMillis()),
                    )
                } catch (e: Exception) {
                    Timber.w(e, "Failed to parse custom gesture at index %d", i)
                    null
                }
            }
        } catch (e: Exception) {
            Timber.e(e, "Failed to deserialize custom gestures")
            emptyList()
        }
    }

    companion object {
        private val VALID_FPS_SET = setOf(15, 24, 30, 60) // scan 5 FPS internal only, not user-selectable
        private const val DEFAULT_FPS = 24
        private const val MAX_CUSTOM_GESTURES = 50
        private const val MAX_GESTURE_MAP_ENTRIES = 64
        private const val MAX_ID_LEN = 128
        private const val MAX_NAME_LEN = 80
        private const val MAX_DESC_LEN = 240
        private const val MAX_TEMPLATE_DISTANCES = 512
    }
}
