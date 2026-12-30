package com.aircontrol.tracking

import com.google.mediapipe.framework.image.BitmapExtractor
import com.google.mediapipe.framework.image.MPImage

/**
 * Returns true when [mpImage] is backed by a recycled [android.graphics.Bitmap].
 *
 * MediaPipe's `BitmapImageContainer.close()` calls `Bitmap.recycle()` directly, and
 * passing a recycled bitmap into `AndroidPacketCreator.createImage()` triggers a native
 * `SIGSEGV` inside `Graph.nativeMovePacketToInputStream` after `AndroidBitmap_lockPixels()`
 * fails with `-2`.
 */
internal fun isRecycledBitmapImage(mpImage: MPImage): Boolean {
    val storageType = runCatching {
        mpImage.containedImageProperties.firstOrNull()?.storageType
    }.getOrNull() ?: return false
    if (storageType != MPImage.STORAGE_TYPE_BITMAP) return false
    return runCatching { BitmapExtractor.extract(mpImage).isRecycled }.getOrDefault(false)
}
