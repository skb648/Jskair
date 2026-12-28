package com.aircontrol.accessibility

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CursorSpringAndScrollPhysicsTest {

    @Test
    fun `critically damped spring converges smoothly with zero overshoot at 60 90 and 120 Hz`() {
        val frameDts = listOf(1f / 60f, 1f / 90f, 1f / 120f, 0.050f)
        for (dt in frameDts) {
            var pos = 0f
            var vel = 0f
            val target = 500f
            repeat(60) {
                val (nextPos, nextVel) = CursorOverlay.stepCriticallyDampedSpring(
                    current = pos,
                    velocity = vel,
                    target = target,
                    omega = 68f,
                    dtSec = dt,
                )
                assertTrue("pos must be finite (dt=$dt)", nextPos.isFinite())
                assertTrue("spring must not overshoot target (dt=$dt, pos=$nextPos)", nextPos <= target + 0.01f)
                assertTrue("spring must move monotonically toward target (dt=$dt)", nextPos >= pos - 0.01f)
                pos = nextPos
                vel = nextVel
            }
            assertTrue("spring must settle close to target (dt=$dt, pos=$pos)", target - pos < 1f)
        }
    }

    @Test
    fun `computeScrollPhysics returns default for invalid or zero velocity`() {
        assertEquals(1f to 180L, ActionDispatcher.computeScrollPhysics(0f))
        assertEquals(1f to 180L, ActionDispatcher.computeScrollPhysics(-2f))
        assertEquals(1f to 180L, ActionDispatcher.computeScrollPhysics(Float.NaN))
        assertEquals(1f to 180L, ActionDispatcher.computeScrollPhysics(Float.POSITIVE_INFINITY))
    }

    @Test
    fun `computeScrollPhysics scales distance up and duration down with faster swipes`() {
        val (gentleScale, gentleMs) = ActionDispatcher.computeScrollPhysics(1.5f)
        val (fastScale, fastMs) = ActionDispatcher.computeScrollPhysics(6.5f)
        assertTrue("fast flick must scroll further than gentle flick", fastScale > gentleScale)
        assertTrue("fast flick must be brisker than gentle flick", fastMs < gentleMs)
        assertTrue("duration stays bounded", fastMs in 120L..240L && gentleMs in 120L..240L)
        assertTrue("distance scale stays bounded", fastScale in 0.65f..1.55f && gentleScale in 0.65f..1.55f)
    }

    @Test
    fun `safeScrollPath honors distanceScale and stays safely within screen bounds`() {
        val normal = ActionDispatcher.safeScrollPath(500f, 1000f, 0f, -1f, 1000, 2000, distanceScale = 1f)
        val fast = ActionDispatcher.safeScrollPath(500f, 1000f, 0f, -1f, 1000, 2000, distanceScale = 1.45f)
        assertTrue("fast scroll moves further up", fast[3] < normal[3])
        assertTrue("fast scroll stays above top edge margin", fast[3] >= 200f)
    }
}
