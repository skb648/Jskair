package com.aircontrol.bench

import com.aircontrol.tracking.BinocularEyeFeatures
import com.aircontrol.tracking.CanonicalEyes
import com.aircontrol.tracking.EyeLandmarkDefinition
import com.aircontrol.tracking.EyeFeatureExtractor
import com.aircontrol.tracking.FaceLandmark
import com.aircontrol.tracking.FaceLandmarkFrame
import com.aircontrol.tracking.GazeCalibrationFeatureVectorBuilder
import com.aircontrol.tracking.GazeEligibility
import com.aircontrol.tracking.GazeEligibilityPolicy
import com.aircontrol.tracking.GazeJumpPolicy
import com.aircontrol.tracking.GazeUncertainty
import com.aircontrol.tracking.LandmarkReader
import com.aircontrol.tracking.FaceLandmarkSlots
import com.aircontrol.tracking.HeadPoseEstimate
import com.aircontrol.tracking.HeadPoseEstimator
import com.aircontrol.tracking.HeadPoseNormalizer
import com.aircontrol.tracking.RawIrisGazeExtractor
import java.lang.management.ManagementFactory
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * Host-side measurement of the pure-Kotlin half of the eye pipeline (the stage cost and the
 * allocation cost of the code that runs per tracked frame between "MediaPipe handed us
 * landmarks" and "there is a cursor target").
 *
 * It exists because a claim like "the extraction is allocation-heavy" has to be a number, not an
 * impression, and because after changing the representation the numbers have to be comparable.
 * This is NOT an Android profile: no MediaPipe inference, no image conversion, no GC behaviour of
 * ART, no thermal throttling. Device numbers still have to come from a device (see
 * PERF-EYE-AUDIT.md, "measurement environment").
 *
 * Run with tools/eye-bench/run.sh.
 */
private const val FRAMES = 64
private const val REPEATS = 7
private const val WARMUP = 2_000

/** Allocated bytes on the current thread, when the JVM exposes it (HotSpot does). */
private val threadAlloc: com.sun.management.ThreadMXBean? =
    ManagementFactory.getThreadMXBean().let { it as? com.sun.management.ThreadMXBean }

private fun allocBytes(): Long = threadAlloc?.getThreadAllocatedBytes(Thread.currentThread().id) ?: -1L

private fun gcCount(): Long =
    ManagementFactory.getGarbageCollectorMXBeans().sumOf { it.collectionCount }

/** Median ns/frame and bytes/frame over [REPEATS] passes, after warming the JIT. */
private class Measured(val nsPerFrame: Double, val bytesPerFrame: Long, val gcDuring: Long)

private fun measure(name: String, frames: Int = FRAMES, body: (Int) -> Unit): Measured {
    repeat(WARMUP) { body(it) }
    var gc0 = gcCount()
    val ns = DoubleArray(REPEATS)
    val bytes = LongArray(REPEATS)
    for (r in 0 until REPEATS) {
        val a0 = allocBytes()
        val t0 = System.nanoTime()
        repeat(frames) { body(it) }
        ns[r] = (System.nanoTime() - t0) / frames.toDouble()
        bytes[r] = ((allocBytes() - a0) / frames).coerceAtLeast(0L)
    }
    val gcDuring = gcCount() - gc0
    val m = Measured(ns.sortedArray()[REPEATS / 2], bytes.sortedArray()[REPEATS / 2], gcDuring)
    val kbPer1000 = (m.bytesPerFrame * 1000L) / 1024L
    println(
        "%-46s %10.1f ns/frame  %8d B/frame  %6.2f ms/1000f  %6d KB/1000f  gc+%d"
            .format(name, m.nsPerFrame, m.bytesPerFrame, m.nsPerFrame / 1_000.0, kbPer1000, gcDuring)
    )
    return m
}

/**
 * A synthetic but geometrically valid 478-landmark frame: eye patches laid out with the same
 * construction the repository's own eye tests use, plus the nose/forehead/chin landmarks head-pose
 * estimation needs, all on a slightly breathing face so every stage takes its normal branch.
 */
/** The 478 landmarks MediaPipe would hand the tracker, for this fixture step. */
private fun sourceLandmarksAt(step: Int): List<FaceLandmark> {
    val shift = (0.010f + 0.004f * sin(step * 0.11)).toFloat()
    val landmarks = MutableList(478) { i ->
        val row = i / 32
        val col = i % 32
        val u = (col / 31f - 0.5f) * 0.62f
        val v = (row / 14f - 0.5f) * 0.66f
        FaceLandmark(0.5f + u, 0.5f + v, -(u * u + v * v) * 0.3f)
    }
    // Both eyes shift together toward viewer right (+x in canonical frame, mirrored below).
    fillEye(landmarks, CanonicalEyes.LEFT, (0.80f to 0.50f) to (0.68f to 0.50f), -shift)
    fillEye(landmarks, CanonicalEyes.RIGHT, (0.20f to 0.50f) to (0.32f to 0.50f), shift)
    landmarks[1] = FaceLandmark(0.50f, 0.50f, 0f)
    landmarks[10] = FaceLandmark(0.50f, 0.25f, 0f)
    landmarks[152] = FaceLandmark(0.50f, 0.75f, 0f)
    return landmarks
}

private class ListReader(private val src: List<FaceLandmark>) : LandmarkReader {
    override val size: Int get() = src.size
    override fun x(index: Int) = src[index].x
    override fun y(index: Int) = src[index].y
    override fun z(index: Int) = src[index].z
}

/**
 * The frame exactly as the production pipeline now builds it: 25 slot reads out of a 478-landmark
 * source (audit P0-5). Before, this function *was* the `landmarks.map { FaceLandmark(...) }` copy.
 */
private fun frameAt(step: Int): FaceLandmarkFrame = checkNotNull(
    FaceLandmarkFrame.fromReader(
        frameId = step.toLong(),
        timestampNs = step * 41_000_000L,
        timestampMs = step * 41L,
        trackerWidthPx = 640,
        trackerHeightPx = 480,
        isFrontCameraMirrored = true,
        facialTransformationMatrix = null,
        reader = ListReader(sourceLandmarksAt(step)),
    ),
)

/** The retired per-frame work, kept so the AFTER table can be compared against the same source. */
private fun legacyMaterialise(src: List<FaceLandmark>): List<FaceLandmark> =
    src.map { FaceLandmark(it.x, it.y, it.z) }

private fun fillEye(
    lm: MutableList<FaceLandmark>,
    d: EyeLandmarkDefinition,
    corners: Pair<Pair<Float, Float>, Pair<Float, Float>>,
    irisShift: Float,
) {
    val (outer, inner) = corners
    val dx = inner.first - outer.first
    val dy = inner.second - outer.second
    val len = kotlin.math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
    val nx = if (len > 0f) -dy / len else 0f
    val ny = if (len > 0f) dx / len else 1f
    val halfLid = len * 0.18f
    fun point(t: Float, n: Float) = FaceLandmark(outer.first + dx * t + nx * n, outer.second + dy * t + ny * n, 0f)
    lm[d.outerCorner] = FaceLandmark(outer.first, outer.second, 0f)
    lm[d.innerCorner] = FaceLandmark(inner.first, inner.second, 0f)
    lm[d.upperOuter] = point(0.18f, -halfLid)
    lm[d.upperInner] = point(0.82f, -halfLid)
    lm[d.lowerInner] = point(0.82f, halfLid)
    lm[d.lowerOuter] = point(0.18f, halfLid)
    val irisT = (0.50f + irisShift).coerceIn(0.10f, 0.90f)
    val irisCenter = point(irisT, 0f)
    lm[d.irisCenter] = irisCenter
    lm[d.irisRing[0]] = FaceLandmark(irisCenter.x + 0.018f, irisCenter.y, 0f)
    lm[d.irisRing[1]] = FaceLandmark(irisCenter.x, irisCenter.y - 0.018f, 0f)
    lm[d.irisRing[2]] = FaceLandmark(irisCenter.x - 0.018f, irisCenter.y, 0f)
    lm[d.irisRing[3]] = FaceLandmark(irisCenter.x, irisCenter.y + 0.018f, 0f)
}

private fun poseOf(frame: FaceLandmarkFrame, features: BinocularEyeFeatures?): HeadPoseEstimate? =
    features?.let { HeadPoseEstimator.estimate(frame, it) }

fun main() {
    println("Jskair eye-pipeline stage cost (host JVM, pure Kotlin, no MediaPipe)")
    println("frames per cycle=$FRAMES repeats=$REPEATS warmup=$WARMUP  java=${System.getProperty("java.version")}")
    println()

    // One shared set of inputs so every stage is measured on the same data the next one consumes.
    val frames = Array(FRAMES) { frameAt(it) }
    val extracted = Array(FRAMES) { EyeFeatureExtractor.extract(frames[it]) }
    val poses = Array(FRAMES) { poseOf(frames[it], extracted[it]) }
    val normalized = Array(FRAMES) { i ->
        val p = poses[i]
        extracted[i]?.let { e -> p?.let { HeadPoseNormalizer.normalize(e, it) } }
    }
    var sink = 0.0

    run {
        val f = frames[0]
        val ex = EyeFeatureExtractor.extract(f)
        val po = poseOf(f, ex)
        val raw = ex?.let(RawIrisGazeExtractor::from)
        println(
            "fixture check: features=${ex != null} valid=${ex?.isValid} " +
                "leftEye=${ex?.left != null} rightEye=${ex?.right != null} " +
                "pose=${po?.source} poseValid=${po?.isValid} eyeScale=${po?.faceScalePx} " +
                "raw=${raw != null} eyesUsed=${raw?.eyesUsed} h=${raw?.h} v=${raw?.v} eyeQ=${raw?.eyeQuality} ear=${raw?.eyeOpenness}"
        )
        println()
    }

    val sources = Array(FRAMES) { sourceLandmarksAt(it) }
    measure("frame materialisation (legacy: 478-object copy)") { i ->
        val mapped = legacyMaterialise(sources[i % FRAMES])
        sink += mapped.size.toDouble() + mapped[i % 478].x
    }
    measure("frame materialisation (slot fill: 25 used)") { i ->
        val f = checkNotNull(
            FaceLandmarkFrame.fromReader(
                frameId = i.toLong(),
                timestampNs = i * 41_000_000L,
                timestampMs = i * 41L,
                trackerWidthPx = 640,
                trackerHeightPx = 480,
                isFrontCameraMirrored = true,
                facialTransformationMatrix = null,
                reader = ListReader(sources[i % FRAMES]),
            ),
        )
        sink += f.trackerWidthPx.toDouble() + f.xOf(CanonicalEyes.LEFT.irisCenter) +
            FaceLandmarkSlots.USED_INDICES.size.toDouble()
    }
    measure("EyeFeatureExtractor.extract") { i ->
        val f = EyeFeatureExtractor.extract(frames[i % FRAMES])
        sink += abs(f.left?.irisAlongAxis?.toDouble() ?: 0.0) + abs(f.right?.irisAlongAxis?.toDouble() ?: 0.0)
    }
    measure("HeadPoseEstimator.estimate") { i ->
        val k = i % FRAMES
        val p = poseOf(frames[k], extracted[k])
        sink += p?.let { abs(it.yawDeg.toDouble()) + abs(it.pitchDeg.toDouble()) } ?: 0.0
    }
    measure("HeadPoseNormalizer.normalize") { i ->
        val k = i % FRAMES
        val e = extracted[k]
        val p = poses[k]
        val n = if (e != null && p != null) HeadPoseNormalizer.normalize(e, p) else null
        sink += n?.let { abs(it.pose.faceScalePx.toDouble()) } ?: 0.0
    }
    measure("feature vector builder") { i ->
        val v = normalized[i % FRAMES]?.let(GazeCalibrationFeatureVectorBuilder::from)
        sink += v?.let { vec -> (0 until vec.values.size).sumOf { vec.values[it].toDouble() } } ?: 0.0
    }
    measure("RawIrisGazeExtractor.from") { i ->
        val r = extracted[i % FRAMES]?.let(RawIrisGazeExtractor::from)
        sink += r?.let { abs(it.h.toDouble()) + abs(it.v.toDouble()) } ?: 0.0
    }

    val uncertainty = GazeUncertainty(
        faceDetected = true,
        eyeQuality = 0.8f,
        binocularAgreement = 0.7f,
        poseConfidence = 0.75f,
        headAngleDeg = 12f,
        poseValid = true,
        modelQuality = 0.9f,
        modelAbsent = false,
        eyesUsed = 2,
    )
    measure("GazeEligibilityPolicy.evaluate") { _ ->
        val d = GazeEligibilityPolicy.evaluate(uncertainty)
        sink += if (d.eligibility == GazeEligibility.ACTIONABLE) 1.0 else 0.0
    }

    val jump = GazeJumpPolicy()
    var ts = 1L
    measure("GazeJumpPolicy.evaluate") { i ->
        ts += 41L
        val x = 0.5f + 0.02f * sin(i * 0.3f)
        val d = jump.evaluate(x, 0.5f, x - 0.5f, 0.001f, timestampMs = ts)
        sink += abs(d.x.toDouble())
    }

    println()
    measure("whole eye stage (extract->target)") { i ->
        ts += 41L
        val k = i % FRAMES
        val f = frames[k]
        val ex = EyeFeatureExtractor.extract(f)
        val po = poseOf(f, ex)
        val nv = po?.let { HeadPoseNormalizer.normalize(ex, it) }
        val fv = nv?.let(GazeCalibrationFeatureVectorBuilder::from)
        val raw = RawIrisGazeExtractor.from(ex)
        val u = GazeUncertainty(
            faceDetected = true,
            eyeQuality = raw?.eyeQuality ?: 0f,
            binocularAgreement = raw?.binocularAgreement ?: 0f,
            poseConfidence = po?.confidence,
            headAngleDeg = po?.let { max(abs(it.yawDeg), abs(it.pitchDeg)) },
            poseValid = po?.isValid == true,
            modelQuality = 0.9f,
            modelAbsent = fv == null,
            eyesUsed = raw?.eyesUsed ?: 0,
            rollDeg = po?.rollDeg,
        )
        val el = GazeEligibilityPolicy.evaluate(u)
        val j = raw?.let { jump.evaluate(0.5f, 0.5f, it.signedTravelX, it.signedTravelY, timestampMs = ts) }
        sink += (raw?.h ?: 0f).toDouble() + (j?.y ?: 0f).toDouble() +
            (fv?.values?.firstOrNull()?.toDouble() ?: 0.0) +
            (if (el.eligibility == GazeEligibility.NOTHING) 1.0 else 0.0)
    }
    println()
    val heap = ManagementFactory.getMemoryMXBean().heapMemoryUsage
    println("heap after run: used=%d MB  committed=%d MB".format(heap.used / 1048576, heap.committed / 1048576))
    println("sink=$sink")
}
