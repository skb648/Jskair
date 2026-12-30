package com.aircontrol.tracking

import com.aircontrol.ui.debug.mapLandmarkToFillCenter
import org.junit.Assert.assertEquals
import org.junit.Test

class HandednessMirrorMappingTest {

    @Test
    fun `mirrored front-camera input swaps Left and Right labels back to user hand`() {
        assertEquals(Handedness.RIGHT, mapHandednessCategory("Left", inputMirrored = true))
        assertEquals(Handedness.RIGHT, mapHandednessCategory("LEFT", inputMirrored = true))
        assertEquals(Handedness.LEFT, mapHandednessCategory("Right", inputMirrored = true))
        assertEquals(Handedness.LEFT, mapHandednessCategory("right", inputMirrored = true))
        assertEquals(Handedness.UNKNOWN, mapHandednessCategory("", inputMirrored = true))
        assertEquals(Handedness.UNKNOWN, mapHandednessCategory("Other", inputMirrored = true))
    }

    @Test
    fun `unmirrored input preserves raw MediaPipe handedness labels`() {
        assertEquals(Handedness.LEFT, mapHandednessCategory("Left", inputMirrored = false))
        assertEquals(Handedness.RIGHT, mapHandednessCategory("Right", inputMirrored = false))
        assertEquals(Handedness.UNKNOWN, mapHandednessCategory("Unknown", inputMirrored = false))
    }

    @Test
    fun `fill center maps matching aspect ratio identically`() {
        val (x, y) = mapLandmarkToFillCenter(0.25f, 0.75f, frameAspect = 0.75f, viewWidth = 600f, viewHeight = 800f)
        assertEquals(150f, x, 0.01f)
        assertEquals(600f, y, 0.01f)
    }

    @Test
    fun `fill center center-crops wider frame horizontally`() {
        // Frame 4:3 (1.333) in square view 400x400 -> displayed 533.33x400, offsetX = -66.67
        val (cx, cy) = mapLandmarkToFillCenter(0.5f, 0.5f, frameAspect = 4f / 3f, viewWidth = 400f, viewHeight = 400f)
        assertEquals(200f, cx, 0.01f)
        assertEquals(200f, cy, 0.01f)

        val (lx, ly) = mapLandmarkToFillCenter(0f, 0f, frameAspect = 4f / 3f, viewWidth = 400f, viewHeight = 400f)
        assertEquals(-66.67f, lx, 0.1f)
        assertEquals(0f, ly, 0.01f)
    }

    @Test
    fun `fill center center-crops taller frame vertically`() {
        // Frame 3:4 (0.75) in square view 300x300 -> displayed 300x400, offsetY = -50
        val (cx, cy) = mapLandmarkToFillCenter(0.5f, 0.5f, frameAspect = 0.75f, viewWidth = 300f, viewHeight = 300f)
        assertEquals(150f, cx, 0.01f)
        assertEquals(150f, cy, 0.01f)

        val (tx, ty) = mapLandmarkToFillCenter(0f, 0f, frameAspect = 0.75f, viewWidth = 300f, viewHeight = 300f)
        assertEquals(0f, tx, 0.01f)
        assertEquals(-50f, ty, 0.01f)
    }

    @Test
    fun `fill center handles invalid aspect safely`() {
        val (x, y) = mapLandmarkToFillCenter(0.5f, 0.5f, frameAspect = Float.NaN, viewWidth = 400f, viewHeight = 800f)
        assertEquals(200f, x, 0.01f)
        assertEquals(400f, y, 0.01f)
    }
}
