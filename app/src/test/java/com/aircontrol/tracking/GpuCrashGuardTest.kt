package com.aircontrol.tracking

import android.app.Application
import android.content.Context
import com.aircontrol.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class GpuCrashGuardTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("aircontrol_gpu_guard", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun `missing blocked_version defaults to -1 and clears legacy block`() {
        val prefs = context.getSharedPreferences("aircontrol_gpu_guard", Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean("hand_blocked", true)
            .remove("hand_blocked_version")
            .commit()

        val guard = GpuCrashGuard(context, "hand")
        assertFalse("legacy entry with missing blocked_version must not stay blocked", guard.isBlocked)
        assertTrue("beforeGpuAttempt must clear legacy entry and allow attempt", guard.beforeGpuAttempt())
        assertFalse(prefs.getBoolean("hand_blocked", true))
        assertTrue(prefs.getBoolean("hand_pending", false))
    }

    @Test
    fun `markFailed blocks current version code`() {
        val prefs = context.getSharedPreferences("aircontrol_gpu_guard", Context.MODE_PRIVATE)
        val guard = GpuCrashGuard(context, "face")
        guard.markFailed()

        assertTrue(guard.isBlocked)
        assertEquals(BuildConfig.VERSION_CODE, prefs.getInt("face_blocked_version", -1))
        assertFalse(guard.beforeGpuAttempt())
    }

    @Test
    fun `pending flag left behind by native crash blocks next attempt`() {
        val first = GpuCrashGuard(context, "hand")
        assertTrue(first.beforeGpuAttempt())
        // Simulate process death before onGracefulClose() or STABLE_RESULTS.
        val second = GpuCrashGuard(context, "hand")
        assertFalse(second.beforeGpuAttempt())
        assertTrue(second.isBlocked)
    }
}
