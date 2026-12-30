package com.aircontrol.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.Application
import com.aircontrol.data.model.CursorResponseProfile
import com.aircontrol.data.model.CustomGesture
import com.aircontrol.data.model.GestureMapConfig
import com.aircontrol.data.model.HandPreference
import com.aircontrol.data.model.UserPreferences
import com.aircontrol.data.repository.SettingsRepository
import com.aircontrol.gesture.model.GestureEngineState
import com.aircontrol.gesture.model.GestureEvent
import com.aircontrol.gesture.model.PinchPhase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ActionDispatcherDragRegressionTest {

    private class FakeSettingsRepository(
        override val userPreferences: Flow<UserPreferences> = MutableStateFlow(UserPreferences()),
        override val gestureMapConfig: Flow<GestureMapConfig> = MutableStateFlow(GestureMapConfig()),
        override val customGestures: Flow<List<CustomGesture>> = MutableStateFlow(emptyList()),
    ) : SettingsRepository {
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
        override suspend fun addCustomGesture(gesture: CustomGesture) {}
        override suspend fun updateCustomGesture(gesture: CustomGesture) {}
        override suspend fun deleteCustomGesture(gestureId: String) {}
        override suspend fun enableCustomGesture(gestureId: String, enabled: Boolean) {}
    }

    private lateinit var dispatcher: ActionDispatcher
    private lateinit var mockService: AccessibilityService
    private val capturedCallbacks = mutableListOf<AccessibilityService.GestureResultCallback?>()
    private var dispatchCalls = 0

    @Before
    fun setUp() {
        capturedCallbacks.clear()
        dispatchCalls = 0
        mockService = mock()
        whenever(mockService.dispatchGesture(any<GestureDescription>(), anyOrNull(), anyOrNull()))
            .thenAnswer { inv ->
                dispatchCalls++
                capturedCallbacks.add(inv.getArgument(1))
                true
            }
        dispatcher = ActionDispatcher(FakeSettingsRepository())
        dispatcher.attachService(mockService)
    }

    @Test
    fun `drag onCancelled blocks starting a second drag mid-pinch until END`() {
        assertTrue(
            dispatcher.dispatch(
                GestureEvent.Pinch(PinchPhase.START, 0.5f, 0.5f, 1_000L),
                GestureEngineState.ARMED,
                0.5f,
                0.5f,
                1080,
                2400,
            ),
        )
        // Move well past drag start slop to begin drag stroke.
        assertTrue(
            dispatcher.dispatch(
                GestureEvent.Pinch(PinchPhase.MOVE, 0.5f, 0.65f, 1_050L),
                GestureEngineState.ARMED,
                0.5f,
                0.65f,
                1080,
                2400,
            ),
        )
        assertEquals(1, dispatchCalls)

        // System cancels active drag mid-pinch.
        capturedCallbacks.last()?.onCancelled(null)

        // Subsequent MOVE during the same pinch must NOT start a second drag.
        assertFalse(
            dispatcher.dispatch(
                GestureEvent.Pinch(PinchPhase.MOVE, 0.5f, 0.75f, 1_100L),
                GestureEngineState.ARMED,
                0.5f,
                0.75f,
                1080,
                2400,
            ),
        )
        assertEquals(1, dispatchCalls)

        // END clears the cancelled latch so a fresh pinch can drag again.
        assertTrue(
            dispatcher.dispatch(
                GestureEvent.Pinch(PinchPhase.END, 0.5f, 0.75f, 1_150L),
                GestureEngineState.ARMED,
                0.5f,
                0.75f,
                1080,
                2400,
            ),
        )
        assertTrue(
            dispatcher.dispatch(
                GestureEvent.Pinch(PinchPhase.START, 0.5f, 0.5f, 1_400L),
                GestureEngineState.ARMED,
                0.5f,
                0.5f,
                1080,
                2400,
            ),
        )
        assertTrue(
            dispatcher.dispatch(
                GestureEvent.Pinch(PinchPhase.MOVE, 0.5f, 0.65f, 1_450L),
                GestureEngineState.ARMED,
                0.5f,
                0.65f,
                1080,
                2400,
            ),
        )
        assertEquals(2, dispatchCalls)
    }

    @Test
    fun `COOLDOWN state allows Pinch MOVE and END to continue and finish drag`() {
        dispatcher.dispatch(
            GestureEvent.Pinch(PinchPhase.START, 0.5f, 0.5f, 1_000L),
            GestureEngineState.ARMED,
            0.5f,
            0.5f,
            1080,
            2400,
        )
        assertTrue(
            dispatcher.dispatch(
                GestureEvent.Pinch(PinchPhase.MOVE, 0.5f, 0.65f, 1_050L),
                GestureEngineState.COOLDOWN,
                0.5f,
                0.65f,
                1080,
                2400,
            ),
        )
        assertEquals(1, dispatchCalls)
        assertTrue(
            dispatcher.dispatch(
                GestureEvent.Pinch(PinchPhase.END, 0.5f, 0.65f, 1_100L),
                GestureEngineState.COOLDOWN,
                0.5f,
                0.65f,
                1080,
                2400,
            ),
        )
        // Finish stroke dispatched.
        assertEquals(2, dispatchCalls)
    }
}
