package com.aircontrol.tracking

import android.app.Application
import android.graphics.Bitmap
import com.google.mediapipe.framework.image.BitmapImageBuilder
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PooledBitmapReuseTest {

    @Test
    fun `isRecycledBitmapImage flags live vs recycled and closed MPImage`() {
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        val mpImage = BitmapImageBuilder(bitmap).build()

        assertFalse("live bitmap MPImage must pass guard", isRecycledBitmapImage(mpImage))

        // MediaPipe's BitmapImageContainer.close() calls Bitmap.recycle() directly.
        mpImage.close()
        assertTrue("MPImage.close() recycles backing bitmap", bitmap.isRecycled)
        assertTrue("guard must catch recycled bitmap MPImage", isRecycledBitmapImage(mpImage))
    }

    @Test
    fun `isRecycledBitmapImage flags externally recycled bitmap`() {
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        val mpImage = BitmapImageBuilder(bitmap).build()

        bitmap.recycle()
        assertTrue(isRecycledBitmapImage(mpImage))
    }

    @Test
    fun `pooled bitmap stays live across reuse and recycles only after drain and last consumer`() {
        val pool = SlotPool<Bitmap>(
            capacity = 2,
            create = { Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888) },
            destroy = { if (!it.isRecycled) it.recycle() },
        )

        val first = checkNotNull(pool.acquire())
        val mp1 = BitmapImageBuilder(first).build()
        assertFalse(isRecycledBitmapImage(mp1))

        // Releasing without closing MPImage returns a live bitmap for reuse.
        val ownership1 = FrameOwnership(
            frameId = 1L,
            generation = 1L,
            bitmapId = System.identityHashCode(first),
            createdAtMs = 100L,
            consumerCount = 2,
            onReleased = { if (first.isRecycled) pool.discard(first) else pool.release(first) },
        )
        ownership1.markSubmitted(FrameOwnership.Consumer.HAND)
        ownership1.markSubmitted(FrameOwnership.Consumer.FACE)
        ownership1.markCompleted(FrameOwnership.Consumer.HAND)
        assertFalse("bitmap must stay live while FACE is active", first.isRecycled)
        ownership1.markCompleted(FrameOwnership.Consumer.FACE)
        assertFalse("released pooled bitmap must remain live", first.isRecycled)

        val reused = checkNotNull(pool.acquire())
        assertSame(first, reused)
        assertFalse(reused.isRecycled)

        val ownership2 = FrameOwnership(
            frameId = 2L,
            generation = 1L,
            bitmapId = System.identityHashCode(reused),
            createdAtMs = 133L,
            consumerCount = 1,
            onReleased = { if (reused.isRecycled) pool.discard(reused) else pool.release(reused) },
        )
        ownership2.markSubmitted(FrameOwnership.Consumer.HAND)
        pool.drain()
        assertFalse("drain must not recycle a busy bitmap", reused.isRecycled)

        ownership2.markCompleted(FrameOwnership.Consumer.HAND)
        assertTrue("retired bitmap must recycle on final release", reused.isRecycled)
    }
}
