package com.aircontrol.gesture

import com.aircontrol.gesture.config.GestureEngineConfig
import com.aircontrol.gesture.detection.DynamicGestureDetector
import com.aircontrol.gesture.model.GestureEngineState
import com.aircontrol.gesture.model.GestureEvent
import com.aircontrol.gesture.model.HandInput
import com.aircontrol.gesture.model.Handedness
import com.aircontrol.gesture.model.Landmark3D
import com.aircontrol.gesture.model.PinchPhase
import com.aircontrol.gesture.model.Pose
import com.aircontrol.gesture.model.SwipeDirection
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AuditHardeningRegressionTest {

    private fun hand(
        timestampMs: Long,
        offsetX: Float = 0f,
        offsetY: Float = 0f,
        scale: Float = 0.35f,
        index: Boolean = true,
        middle: Boolean = true,
        ring: Boolean = true,
        pinky: Boolean = true,
        thumbOut: Boolean = true,
        pinchGap: Float? = null,
    ): HandInput {
        val wx = 0.5f + offsetX
        val wy = 0.75f + offsetY
        val s = scale

        fun finger(xOffset: Float, extended: Boolean): List<Landmark3D> {
            val mcp = Landmark3D(wx + xOffset * s, wy - 1.0f * s, 0f)
            val pipY = if (extended) wy - 1.5f * s else wy - 1.3f * s
            val dipY = if (extended) wy - 1.8f * s else wy - 1.1f * s
            val tipY = if (extended) wy - 2.1f * s else wy - 0.95f * s
            val x = wx + xOffset * s
            return listOf(mcp, Landmark3D(x, pipY, 0f), Landmark3D(x, dipY, 0f), Landmark3D(x, tipY, 0f))
        }

        val wrist = Landmark3D(wx, wy, 0f)
        val thumbTip = when {
            pinchGap != null -> Landmark3D(wx - 0.15f * s + pinchGap * s, wy - 2.1f * s, 0f)
            thumbOut -> Landmark3D(wx - 0.68f * s, wy - 0.68f * s, 0f)
            else -> Landmark3D(wx - 0.35f * s, wy - 0.45f * s, 0f)
        }

        val landmarks = mutableListOf(
            wrist,
            Landmark3D(wx - 0.2f * s, wy - 0.2f * s, 0f),
            Landmark3D(wx - 0.3f * s, wy - 0.3f * s, 0f),
            Landmark3D(wx - 0.5f * s, wy - 0.5f * s, 0f),
            thumbTip,
        )
        landmarks += finger(-0.15f, index)
        landmarks += finger(0f, middle)
        landmarks += finger(0.15f, ring)
        landmarks += finger(0.30f, pinky)
        return HandInput(
            landmarks = landmarks,
            handedness = Handedness.RIGHT,
            timestampMs = timestampMs,
            confidence = 0.95f,
        )
    }

    private fun arm(engine: GestureEngine, startTs: Long = 1000L): Long {
        var ts = startTs
        repeat(12) {
            engine.processFrame(hand(ts))
            ts += 40L
            if (engine.engineState.value == GestureEngineState.ARMED) return ts
        }
        throw AssertionError("engine did not arm")
    }

    @Test
    fun `partial NaN landmark never emits NaN cursor or crashes`() = runTest {
        val engine = GestureEngine()
        val events = mutableListOf<GestureEvent>()
        val job = launch { engine.gestureEvents.toList(events) }
        runCurrent()

        val ts = arm(engine)
        val valid = hand(ts)
        val poisoned = valid.copy(
            landmarks = valid.landmarks.toMutableList().apply {
                this[8] = Landmark3D(Float.NaN, 0.3f, 0f)
            },
        )
        engine.processFrame(poisoned)
        runCurrent()

        assertTrue(
            "CursorMoved must remain finite after a partial NaN frame",
            events.filterIsInstance<GestureEvent.CursorMoved>().all {
                it.cursorX.isFinite() && it.cursorY.isFinite()
            },
        )
        job.cancel()
    }

    @Test
    fun `thumb up fires under default config before fist disarm`() = runTest {
        val engine = GestureEngine(GestureEngineConfig())
        val events = mutableListOf<GestureEvent>()
        val job = launch { engine.gestureEvents.toList(events) }
        runCurrent()

        var ts = arm(engine)
        repeat(18) { i ->
            engine.processFrame(
                hand(ts, index = false, middle = false, ring = false, pinky = false, thumbOut = true),
            )
            ts += 40L
            if (i % 3 == 0) runCurrent()
        }
        runCurrent()

        assertTrue(
            "still THUMB_UP held past thumbGestureHoldMs must fire under default config",
            events.any { it is GestureEvent.PoseTriggered && it.pose == Pose.THUMB_UP },
        )
        job.cancel()
    }

    @Test
    fun `arming state suppresses pinch and swipe events`() = runTest {
        val engine = GestureEngine(
            GestureEngineConfig(
                armingDurationMs = 500L,
                poseDebounceFrames = 2,
                swipeRequiresOpenHand = false,
            ),
        )
        val events = mutableListOf<GestureEvent>()
        val job = launch { engine.gestureEvents.toList(events) }
        runCurrent()

        var ts = 100L
        repeat(3) {
            engine.processFrame(hand(ts))
            ts += 33L
        }
        assertEquals(GestureEngineState.ARMING, engine.engineState.value)

        // Attempt a pinch during ARMING.
        repeat(4) {
            engine.processFrame(hand(ts, pinchGap = 0.12f))
            ts += 33L
        }
        runCurrent()

        assertFalse(
            "Pinch START must not fire while ARMING",
            events.any { it is GestureEvent.Pinch && it.phase == PinchPhase.START },
        )
        assertFalse(
            "Swipe must not fire while ARMING",
            events.any { it is GestureEvent.Swipe },
        )
        job.cancel()
    }

    @Test
    fun `pre-swipe tremor does not block a deliberate swipe`() {
        val detector = DynamicGestureDetector(GestureEngineConfig())
        var ts = 1000L
        // Small jitter around center before the swipe begins.
        val jitter = floatArrayOf(0f, 0.006f, -0.005f, 0.004f, -0.003f, 0.002f)
        for (dx in jitter) {
            assertFalse(detector.process(hand(ts, offsetX = dx)).detected)
            ts += 40L
        }
        var committed: SwipeDirection? = null
        var x = 0f
        repeat(10) {
            val r = detector.process(hand(ts, offsetX = x))
            if (r.detected) committed = r.direction
            x += 0.08f
            ts += 40L
        }
        assertEquals(SwipeDirection.RIGHT, committed)
    }
}
