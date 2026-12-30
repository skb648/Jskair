package com.aircontrol.ui.customgesture

import android.app.Application
import com.aircontrol.accessibility.GestureAction
import com.aircontrol.data.model.CursorResponseProfile
import com.aircontrol.data.model.CustomGesture
import com.aircontrol.data.model.CustomGestureTrigger
import com.aircontrol.data.model.GestureMapConfig
import com.aircontrol.data.model.HandPreference
import com.aircontrol.data.model.UserPreferences
import com.aircontrol.data.repository.SettingsRepository
import com.aircontrol.gesture.model.LandmarkTemplate
import com.aircontrol.service.CameraServiceManager
import com.aircontrol.tracking.HandFrame
import com.aircontrol.tracking.HandTracker
import com.aircontrol.tracking.Handedness
import com.aircontrol.tracking.InFlightStats
import com.aircontrol.ui.Suppression
import com.google.mediapipe.framework.image.MPImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CustomGestureViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    private class FakeSettingsRepository(
        initialGestures: List<CustomGesture> = emptyList(),
    ) : SettingsRepository {
        val gesturesFlow = MutableStateFlow(initialGestures)
        override val userPreferences: Flow<UserPreferences> = MutableStateFlow(UserPreferences())
        override val gestureMapConfig: Flow<GestureMapConfig> = MutableStateFlow(GestureMapConfig())
        override val customGestures: Flow<List<CustomGesture>> = gesturesFlow
        val added = mutableListOf<CustomGesture>()
        val updated = mutableListOf<CustomGesture>()

        override suspend fun updateGesturesEnabled(enabled: Boolean) {}
        override suspend fun updateSensitivity(sensitivity: Int) {}
        override suspend fun updateHandPreference(preference: HandPreference) {}
        override suspend fun updateAnalysisFps(fps: Int) {}
        override suspend fun updateCursorEnabled(enabled: Boolean) {}
        override suspend fun updateHapticFeedback(enabled: Boolean) {}
        override suspend fun updateOnboardingCompleted(completed: Boolean) {}
        override suspend fun updateCursorSpeed(speed: Int) {}
        override suspend fun updateHoldDuration(durationMs: Int) {}
        override suspend fun updateBatterySaver(enabled: Boolean) {}
        override suspend fun updateStartOnBoot(enabled: Boolean) {}
        override suspend fun updateStatusPillEnabled(enabled: Boolean) {}
        override suspend fun updateCalibrationData(handSizeMm: Float, pinchDistanceMm: Float) {}
        override suspend fun updateDwellEnabled(enabled: Boolean) {}
        override suspend fun updateDwellDuration(durationMs: Int) {}
        override suspend fun updateStationaryClickEnabled(enabled: Boolean) {}
        override suspend fun updatePalmHomeEnabled(enabled: Boolean) {}
        override suspend fun updateSwipeRequiresOpenHand(enabled: Boolean) {}
        override suspend fun updateInvertScrollDirection(invert: Boolean) {}
        override suspend fun updateSitBackMode(enabled: Boolean) {}
        override suspend fun updateReducedMotion(enabled: Boolean) {}
        override suspend fun updateCursorGain(gain: Int) {}
        override suspend fun updateEyeTrackingEnabled(enabled: Boolean) {}
        override suspend fun updateGazeSensitivity(sensitivity: Int) {}
        override suspend fun updateGazeInvertX(invert: Boolean) {}
        override suspend fun updateBlinkClickEnabled(enabled: Boolean) {}
        override suspend fun updateBlinkWindowMs(durationMs: Int) {}
        override suspend fun updateNativeHidMouseEnabled(enabled: Boolean) {}
        override suspend fun updateGazeCalibration(coeffs: String) {}
        override suspend fun updatePersonalizedGazeCalibration(json: String) {}
        override suspend fun updateCursorResponseProfile(profile: CursorResponseProfile) {}
        override suspend fun updateGpuAccelerationEnabled(enabled: Boolean) {}
        override suspend fun updateGestureAction(key: String, action: String) {}
        override suspend fun resetGestureMapToDefaults() {}
        override suspend fun addCustomGesture(gesture: CustomGesture) {
            added += gesture
            gesturesFlow.value = gesturesFlow.value + gesture
        }
        override suspend fun updateCustomGesture(gesture: CustomGesture) {
            updated += gesture
            gesturesFlow.value = gesturesFlow.value.map { if (it.id == gesture.id) gesture else it }
        }
        override suspend fun deleteCustomGesture(gestureId: String) {
            gesturesFlow.value = gesturesFlow.value.filterNot { it.id == gestureId }
        }
        override suspend fun enableCustomGesture(gestureId: String, enabled: Boolean) {}
    }

    private class FakeHandTracker : HandTracker {
        override val handFrames: SharedFlow<HandFrame> = MutableSharedFlow()
        override fun initialize() {}
        override fun setPreferredHand(preference: Handedness) {}
        override fun processFrame(mpImage: MPImage, timestampMs: Long, onConsumed: (() -> Unit)?): Boolean = false
        override fun close() {}
        override fun isInitialized(): Boolean = true
        override fun inFlightStats(nowMs: Long): InFlightStats = InFlightStats(false, 0, 0, 0)
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        Suppression.resetForTest()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        Suppression.resetForTest()
    }

    @Test
    fun `editing a landmark template gesture reconciles template gestureId and trimmed name`() = runTest {
        val mismatchedTemplate = LandmarkTemplate(
            gestureId = "legacy-stale-uuid",
            name = "Old Name",
            normalizedDistances = List(LandmarkTemplate.EXPECTED_DISTANCE_COUNT) { 0.5f },
        )
        val existing = CustomGesture(
            id = "gesture-canonical-id",
            name = "Old Name",
            description = "",
            triggerPose = CustomGestureTrigger.LandmarkTemplateTrigger(mismatchedTemplate),
            action = GestureAction.BACK,
            isEnabled = true,
        )
        val repo = FakeSettingsRepository(listOf(existing))
        val vm = CustomGestureViewModel(
            repo,
            FakeHandTracker(),
            CameraServiceManager(RuntimeEnvironment.getApplication()),
        )

        vm.startEditing(existing)
        assertTrue("startEditing must mark existing non-blank name valid", vm.creatorState.value.isValid)
        vm.updateName("  Peace Sign  ")
        vm.saveGesture()
        advanceUntilIdle()

        assertEquals(1, repo.updated.size)
        val saved = repo.updated.single()
        val savedTrigger = saved.triggerPose as CustomGestureTrigger.LandmarkTemplateTrigger
        assertEquals("gesture-canonical-id", saved.id)
        assertEquals("C1: template gestureId must match CustomGesture.id", saved.id, savedTrigger.template.gestureId)
        assertEquals("Peace Sign", savedTrigger.template.name)
        assertTrue(vm.creatorState.value.isSaved)
    }

    @Test
    fun `saveGesture enforces max custom gesture limit of 50`() = runTest {
        val fifty = List(50) { idx ->
            CustomGesture(
                id = "id-$idx",
                name = "Gesture $idx",
                description = "",
                triggerPose = CustomGestureTrigger.PoseWithDirection(
                    com.aircontrol.data.model.CustomGesturePose.PINCH,
                    com.aircontrol.data.model.CustomGestureDirection.NONE,
                ),
                action = GestureAction.TAP,
                isEnabled = true,
            )
        }
        val repo = FakeSettingsRepository(fifty)
        val vm = CustomGestureViewModel(
            repo,
            FakeHandTracker(),
            CameraServiceManager(RuntimeEnvironment.getApplication()),
        )

        // Start collecting customGestures (WhileSubscribed).
        val collector = kotlinx.coroutines.launch { vm.customGestures.collect {} }
        advanceUntilIdle()

        vm.updateName("Gesture 51")
        vm.saveGesture()
        advanceUntilIdle()

        assertEquals("51st gesture must not be added", 0, repo.added.size)
        assertTrue(vm.creatorState.value.limitReached)
        assertFalse(vm.creatorState.value.isSaved)
        collector.cancel()
    }
}
