package com.aircontrol.camera

import android.app.Application
import android.util.Range
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CameraFpsRangeSelectionTest {

    @Test
    fun `empty range list returns null`() {
        assertNull(CameraService.selectPreferredFpsRange(emptyArray(), desiredFps = 24))
    }

    @Test
    fun `desired 24 picks 30-30 over 15-15 and 15-30`() {
        val ranges = arrayOf(
            Range(7, 15),
            Range(15, 15),
            Range(15, 30),
            Range(30, 30),
        )
        assertEquals(Range(30, 30), CameraService.selectPreferredFpsRange(ranges, desiredFps = 24))
    }

    @Test
    fun `desired 24 picks 15-30 when no fixed 30 range exists instead of locking to 15-15`() {
        val ranges = arrayOf(
            Range(7, 15),
            Range(15, 15),
            Range(15, 30),
        )
        assertEquals(Range(15, 30), CameraService.selectPreferredFpsRange(ranges, desiredFps = 24))
    }

    @Test
    fun `exact upper match 24-24 beats 30-30 for desired 24`() {
        val ranges = arrayOf(
            Range(15, 24),
            Range(24, 24),
            Range(30, 30),
        )
        assertEquals(Range(24, 24), CameraService.selectPreferredFpsRange(ranges, desiredFps = 24))
    }

    @Test
    fun `desired 15 prefers fixed 15-15`() {
        val ranges = arrayOf(
            Range(7, 15),
            Range(15, 15),
            Range(15, 30),
            Range(30, 30),
        )
        assertEquals(Range(15, 15), CameraService.selectPreferredFpsRange(ranges, desiredFps = 15))
    }

    @Test
    fun `desired 60 picks 30-60 when available`() {
        val ranges = arrayOf(
            Range(15, 30),
            Range(30, 30),
            Range(30, 60),
        )
        assertEquals(Range(30, 60), CameraService.selectPreferredFpsRange(ranges, desiredFps = 60))
    }

    @Test
    fun `falls back to highest available upper range when device cannot reach desired fps`() {
        val ranges = arrayOf(
            Range(7, 15),
            Range(15, 15),
        )
        assertEquals(Range(15, 15), CameraService.selectPreferredFpsRange(ranges, desiredFps = 24))
    }
}
