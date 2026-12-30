package com.aircontrol.tracking

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Deterministic 9-point calibration layout, independent from the UI. */
enum class CalibrationTarget(val x: Float, val y: Float) {
    TOP_LEFT(0.1f, 0.1f), TOP_CENTER(0.5f, 0.1f), TOP_RIGHT(0.9f, 0.1f),
    MIDDLE_LEFT(0.1f, 0.5f), CENTER(0.5f, 0.5f), MIDDLE_RIGHT(0.9f, 0.5f),
    BOTTOM_LEFT(0.1f, 0.9f), BOTTOM_CENTER(0.5f, 0.9f), BOTTOM_RIGHT(0.9f, 0.9f),
}

object CalibrationTargets {
    val ALL: List<CalibrationTarget> = CalibrationTarget.entries.toList()
}

data class CalibrationSample(
    val target: CalibrationTarget,
    val targetX: Float,
    val targetY: Float,
    val features: CalibrationFeatureVector,
    val timestampMs: Long,
    val quality: Float,
) {
    init {
        require(targetX in 0f..1f && targetY in 0f..1f)
        require(timestampMs >= 0L)
        require(quality.isFinite() && quality in 0f..1f)
        require(features.values.all { it.isFinite() })
        require(target.x == targetX && target.y == targetY)
    }

    // Fix (compile): nested-in-COMPANION types cannot be named as
    // `CalibrationSample.Result` from other files (only via `.Companion.`),
    // which broke every external consumer including this class's own tests.
    // Class-level nesting keeps the natural `CalibrationSample.Result.X`
    // path working everywhere.
    sealed class Result {
        data class Accepted(val sample: CalibrationSample) : Result()
        data class Rejected(val reason: RejectionReason) : Result()
    }

    companion object {
        enum class RejectionReason {
            INVALID_FEATURES, INVALID_POSE, NON_FINITE, LOW_QUALITY, INVALID_TARGET, INVALID_TIMESTAMP, EYES_CLOSED,
        }

        fun create(
            target: CalibrationTarget,
            featureVector: CalibrationFeatureVector?,
            timestampMs: Long,
            quality: Float,
            poseValid: Boolean,
        ): Result {
            if (featureVector == null) return Result.Rejected(RejectionReason.INVALID_FEATURES)
            if (!poseValid) return Result.Rejected(RejectionReason.INVALID_POSE)
            if (timestampMs < 0L) return Result.Rejected(RejectionReason.INVALID_TIMESTAMP)
            if (!quality.isFinite()) return Result.Rejected(RejectionReason.NON_FINITE)
            // Fix (audit #4): calibration used to accept quality >= 0.20 while
            // the runtime cursor pipeline treats anything below 0.45 as "no
            // reliable gaze" — the model was trained on frames the cursor path
            // itself would have thrown away. Align the floors.
            if (quality < MIN_SAMPLE_QUALITY) return Result.Rejected(RejectionReason.LOW_QUALITY)
            if (featureVector.values.any { !it.isFinite() }) return Result.Rejected(RejectionReason.NON_FINITE)
            // Fix (audit #3): blinks during calibration changed iris/eyelid
            // geometry and were happily learned as "this is what looking at
            // the top-right looks like". Reject near-closed eyes outright.
            val leftEar = featureVector.values.getOrNull(LEFT_EAR_INDEX) ?: 1f
            val rightEar = featureVector.values.getOrNull(RIGHT_EAR_INDEX) ?: 1f
            if ((leftEar + rightEar) * 0.5f < MIN_OPEN_EAR) return Result.Rejected(RejectionReason.EYES_CLOSED)
            return Result.Accepted(CalibrationSample(target, target.x, target.y, featureVector, timestampMs, quality))
        }

        /**
         * Fix (compile): `Result` is nested inside this companion object, which
         * makes it awkward to name from other files. This plain companion
         * function exposes the outcome without the caller having to spell the
         * nested type out.
         */
        fun acceptOrNull(
            target: CalibrationTarget,
            featureVector: CalibrationFeatureVector?,
            timestampMs: Long,
            quality: Float,
            poseValid: Boolean,
        ): CalibrationSample? = when (val result = create(target, featureVector, timestampMs, quality, poseValid)) {
            is Result.Accepted -> result.sample
            is Result.Rejected -> null
        }

        // Feature-schema indices for the closed-eye check (audit #3).
        private val LEFT_EAR_INDEX: Int = GazeCalibrationFeatureSchema.NAMES.indexOf("left_ear")
        private val RIGHT_EAR_INDEX: Int = GazeCalibrationFeatureSchema.NAMES.indexOf("right_ear")

        /** Matches FaceTracker's runtime detection floor (audit #4). */
        private const val MIN_SAMPLE_QUALITY = 0.45f

        /** Open eyes keep aspect-correct EAR well above 0.2; closed drop to ~0.1. */
        private const val MIN_OPEN_EAR = 0.16f
    }
}

data class RobustCalibrationSamples(
    val retained: List<CalibrationSample>,
    val rejected: List<CalibrationSample>,
)

/** Deterministic per-target robust filtering using median/MAD of complete feature vectors. */
object RobustCalibrationSampleAggregator {
    fun filter(samples: List<CalibrationSample>): RobustCalibrationSamples {
        val retained = ArrayList<CalibrationSample>()
        val rejected = ArrayList<CalibrationSample>()
        samples.groupBy { it.target }.toSortedMap(compareBy { it.ordinal }).forEach { (_, targetSamples) ->
            val ordered = targetSamples.sortedWith(sampleComparator)
            if (ordered.size <= 2) {
                retained += ordered
                return@forEach
            }
            val medians = componentMedian(ordered.map { it.features.values })
            val scales = FloatArray(GazeCalibrationFeatureSchema.DIMENSION) { dimension ->
                val absoluteDeviations = ordered.map { abs(it.features.values[dimension] - medians[dimension]) }
                val floor = if (dimension in 17..19) 1e-2f else 2e-3f
                max(floor, median(absoluteDeviations) * 1.4826f)
            }
            val distances = ordered.map { sample -> robustDistance(sample.features.values, medians, scales) }
            val medianDistance = median(distances)
            val mad = max(1e-4, median(distances.map { abs(it - medianDistance) }) * 1.4826)
            val limit = max(3.5, medianDistance + 3.5 * mad)
            ordered.forEachIndexed { index, sample ->
                if (sample.quality >= MIN_ROBUST_QUALITY && distances[index] <= limit) retained += sample else rejected += sample
            }
        }
        return RobustCalibrationSamples(retained.sortedWith(sampleComparator), rejected.sortedWith(sampleComparator))
    }

    private const val MIN_ROBUST_QUALITY = 0.45f
    private val sampleComparator = compareBy<CalibrationSample>({ it.target.ordinal }, { it.timestampMs }, { stableHash(it) })

    private fun stableHash(sample: CalibrationSample): Long = sample.features.values.fold(sample.timestampMs) { acc, value ->
        acc * 31L + value.toBits().toLong()
    }

    private fun componentMedian(vectors: List<FloatArray>): FloatArray = FloatArray(GazeCalibrationFeatureSchema.DIMENSION) { d ->
        median(vectors.map { it[d] })
    }

    private fun robustDistance(values: FloatArray, center: FloatArray, scales: FloatArray): Double {
        var sum = 0.0
        for (i in values.indices) {
            val z = (values[i] - center[i]).toDouble() / scales[i]
            sum += z * z
        }
        return sqrt(sum)
    }

    private fun median(values: List<Float>): Float {
        if (values.isEmpty()) return 0f
        val sorted = values.sorted()
        return if (sorted.size % 2 == 1) sorted[sorted.size / 2]
        else (sorted[sorted.size / 2 - 1] + sorted[sorted.size / 2]) * 0.5f
    }

    private fun median(values: List<Double>): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        return if (sorted.size % 2 == 1) sorted[sorted.size / 2]
        else (sorted[sorted.size / 2 - 1] + sorted[sorted.size / 2]) * 0.5
    }
}

/** Symmetric quadratic basis: 1, x_i, and x_i*x_j for i <= j. */
object QuadraticPolynomialFeatures {
    fun expand(input: DoubleArray): DoubleArray {
        val n = input.size
        val output = DoubleArray(size(n))
        output[0] = 1.0
        input.copyInto(output, destinationOffset = 1)
        var cursor = 1 + n
        for (i in 0 until n) for (j in i until n) output[cursor++] = input[i] * input[j]
        return output
    }

    fun size(inputDimension: Int): Int = 1 + inputDimension + inputDimension * (inputDimension + 1) / 2
}

/**
 * Fix (audit #1/#32): linear basis — 1, x_i. The quadratic basis over 23
 * features has 300 coefficients; a default calibration session supplies only
 * ~80–140 training observations, which is a textbook over-fit ("center is
 * fine, corners drift"). The fitter now chooses this basis when the training
 * set is too small to support the quadratic one.
 */
object LinearPolynomialFeatures {
    fun expand(input: DoubleArray): DoubleArray = DoubleArray(size(input.size)) { if (it == 0) 1.0 else input[it - 1] }

    fun size(inputDimension: Int): Int = 1 + inputDimension
}

data class CalibrationMetrics(
    val meanNormalizedError: Double,
    val medianNormalizedError: Double,
    val p95NormalizedError: Double,
    val maxNormalizedError: Double,
    val horizontalMae: Double,
    val verticalMae: Double,
    val sampleCount: Int,
    val validationSampleCount: Int,
    val meanPixelError: Double? = null,
    val medianPixelError: Double? = null,
    val p95PixelError: Double? = null,
    val maxPixelError: Double? = null,
) {
    init {
        require(meanNormalizedError.isFinite() && medianNormalizedError.isFinite() && p95NormalizedError.isFinite() && maxNormalizedError.isFinite())
        require(horizontalMae.isFinite() && verticalMae.isFinite())
        require(meanNormalizedError >= 0.0 && medianNormalizedError >= 0.0 && p95NormalizedError >= 0.0 && maxNormalizedError >= 0.0)
        require(horizontalMae >= 0.0 && verticalMae >= 0.0)
        require(medianNormalizedError <= p95NormalizedError + 1e-9 && p95NormalizedError <= maxNormalizedError + 1e-9)
        require(meanNormalizedError <= maxNormalizedError + 1e-9)
        require(sampleCount >= 0 && validationSampleCount in 0..sampleCount)
        val pixelFields = listOf(meanPixelError, medianPixelError, p95PixelError, maxPixelError)
        val presentCount = pixelFields.count { it != null }
        require(presentCount == 0 || presentCount == 4) { "pixel error metrics must be all present or all null" }
        if (presentCount == 4) {
            val nonNull = pixelFields.filterNotNull()
            require(nonNull.all { it.isFinite() && it >= 0.0 })
            require(medianPixelError!! <= p95PixelError!! + 1e-6 && p95PixelError <= maxPixelError!! + 1e-6)
        }
    }

    /**
     * Estimates mean and p95 visual-angle error in degrees for a physical display size
     * and viewing distance (defaults to the 11-inch Galaxy Tab A9+ active panel at 40 cm).
     */
    fun estimateAngularErrorDeg(
        viewingDistanceMm: Double = DEFAULT_TABLET_VIEWING_DISTANCE_MM,
        screenWidthMm: Double = DEFAULT_TABLET_WIDTH_MM,
        screenHeightMm: Double = DEFAULT_TABLET_HEIGHT_MM,
    ): Pair<Double, Double> {
        require(viewingDistanceMm > 0.0 && screenWidthMm > 0.0 && screenHeightMm > 0.0)
        // Use geometric mean display scale for radial normalized error instead of combining
        // marginal MAEs (which underestimates diagonal errors).
        val effectivePanelMm = sqrt(screenWidthMm * screenHeightMm)
        val axisMm = sqrt(
            (horizontalMae * screenWidthMm) * (horizontalMae * screenWidthMm) +
                (verticalMae * screenHeightMm) * (verticalMae * screenHeightMm),
        )
        val meanMm = max(axisMm, meanNormalizedError * effectivePanelMm)
        val p95Mm = if (meanNormalizedError > 1e-6) {
            max(meanMm * (p95NormalizedError / meanNormalizedError), p95NormalizedError * effectivePanelMm)
        } else {
            p95NormalizedError * effectivePanelMm
        }
        val meanDeg = Math.toDegrees(kotlin.math.atan2(meanMm, viewingDistanceMm))
        val p95Deg = Math.toDegrees(kotlin.math.atan2(p95Mm, viewingDistanceMm))
        return meanDeg to p95Deg
    }

    companion object {
        const val DEFAULT_TABLET_VIEWING_DISTANCE_MM = 400.0
        const val DEFAULT_TABLET_WIDTH_MM = 236.9
        const val DEFAULT_TABLET_HEIGHT_MM = 148.0
    }
}

data class CalibrationDatasetSplit(val training: List<CalibrationSample>, val validation: List<CalibrationSample>) {
    val isValid: Boolean get() = training.isNotEmpty() && validation.isNotEmpty()
}

object TargetBalancedValidationSplit {
    fun split(samples: List<CalibrationSample>, validationFraction: Double = 0.20): CalibrationDatasetSplit {
        require(validationFraction in 0.05..0.50)
        val train = ArrayList<CalibrationSample>()
        val validation = ArrayList<CalibrationSample>()
        samples.groupBy { it.target }.toSortedMap(compareBy { it.ordinal }).forEach { (_, group) ->
            val ordered = group.sortedWith(compareBy({ it.timestampMs }, { it.features.values.contentHashCode() }))
            if (ordered.size < 2) train += ordered else {
                val n = ordered.size
                val validationCount = min(n - 1, max(1, ceil(n * validationFraction).toInt()))
                // Bresenham-style evenly spaced selection guarantees exactly validationCount
                // samples spread across the entire fixation window for every (n, validationCount).
                for (i in 0 until n) {
                    val isVal = ((i + 1) * validationCount) / n > (i * validationCount) / n
                    if (isVal) validation += ordered[i] else train += ordered[i]
                }
            }
        }
        return CalibrationDatasetSplit(train, validation)
    }
}

class CalibrationFitException(message: String) : Exception(message)

data class Standardization(val means: DoubleArray, val stdDevs: DoubleArray) {
    init {
        require(means.size == stdDevs.size)
        require(means.all { it.isFinite() } && stdDevs.all { it.isFinite() && it > 0.0 })
    }

    fun transform(input: FloatArray): DoubleArray {
        require(input.size == means.size)
        return DoubleArray(input.size) { i ->
            ((input[i].toDouble() - means[i]) / stdDevs[i]).coerceIn(-4.0, 4.0)
        }
    }
}

data class PersonalizedGazeCalibrationModel(
    val modelVersion: Int,
    val featureSchemaVersion: Int,
    val modelType: String,
    val regularization: Double,
    val transformSignature: String,
    val standardization: Standardization,
    val coefficientsX: DoubleArray,
    val coefficientsY: DoubleArray,
    val trainingMetrics: CalibrationMetrics,
    val validationMetrics: CalibrationMetrics,
    val screenWidthPx: Int? = null,
    val screenHeightPx: Int? = null,
    val createdAtMs: Long,
) {
    init {
        require(modelVersion == MODEL_VERSION)
        require(featureSchemaVersion == GazeCalibrationFeatureSchema.VERSION)
        // Fix (audit #1): both bases are valid model types (see LinearPolynomialFeatures).
        require(modelType == MODEL_TYPE || modelType == LINEAR_MODEL_TYPE)
        require(regularization.isFinite() && regularization > 0.0)
        require(transformSignature.isNotBlank())
        require(coefficientsX.size == coefficientsY.size)
        require(coefficientsX.size == basisSize(modelType, standardization.means.size))
        require(coefficientsX.all { it.isFinite() } && coefficientsY.all { it.isFinite() })
        require(createdAtMs >= 0L)
    }

    fun predict(features: CalibrationFeatureVector): Pair<Float, Float> {
        if (features.schemaVersion != featureSchemaVersion) throw CalibrationFitException("incompatible feature schema")
        val basis = expandBasis(modelType, standardization.transform(features.values))
        val x = dot(coefficientsX, basis)
        val y = dot(coefficientsY, basis)
        if (!x.isFinite() || !y.isFinite()) throw CalibrationFitException("non-finite prediction")
        return x.toFloat() to y.toFloat()
    }

    fun toSerialized(): String = PersonalizedGazeCalibrationSerializer.serialize(this)

    companion object {
        const val MODEL_VERSION = 1
        const val MODEL_TYPE = "quadratic-ridge-v1"
        const val LINEAR_MODEL_TYPE = "linear-ridge-v1"

        fun basisSize(modelType: String, inputDimension: Int): Int =
            if (modelType == LINEAR_MODEL_TYPE) LinearPolynomialFeatures.size(inputDimension)
            else QuadraticPolynomialFeatures.size(inputDimension)

        /** Fix (audit #10/#11): exposed for the fitter's per-target quality gate. */
        fun dotPublic(a: DoubleArray, b: DoubleArray): Double = dot(a, b)

        fun expandBasis(modelType: String, input: DoubleArray): DoubleArray =
            if (modelType == LINEAR_MODEL_TYPE) LinearPolynomialFeatures.expand(input)
            else QuadraticPolynomialFeatures.expand(input)

        private fun dot(a: DoubleArray, b: DoubleArray): Double {
            if (a.size != b.size) throw CalibrationFitException("coefficient size mismatch")
            var sum = 0.0
            for (i in a.indices) sum += a[i] * b[i]
            return sum
        }
    }
}

data class CalibrationFitResult(val model: PersonalizedGazeCalibrationModel?, val failure: String? = null) {
    val isSuccess: Boolean get() = model != null && failure == null
}

object PersonalizedGazeCalibrationFitter {
    fun fit(
        rawSamples: List<CalibrationSample>,
        regularization: Double = 1e-2,
        transformSignature: String,
        screenWidthPx: Int? = null,
        screenHeightPx: Int? = null,
        validationFraction: Double = 0.20,
        createdAtMs: Long,
    ): CalibrationFitResult = try {
        if (!regularization.isFinite() || regularization <= 0.0) throw CalibrationFitException("regularization must be finite and > 0")
        if (transformSignature.isBlank()) throw CalibrationFitException("transform signature is required")
        val robust = RobustCalibrationSampleAggregator.filter(rawSamples)
        val samples = robust.retained
        if (samples.size < MIN_TOTAL_SAMPLES) throw CalibrationFitException("insufficient robust calibration samples")
        if (samples.map { it.target }.toSet().size != CalibrationTarget.entries.size) throw CalibrationFitException("all 9 targets require retained samples")
        val split = TargetBalancedValidationSplit.split(samples, validationFraction)
        if (!split.isValid) throw CalibrationFitException("validation split is empty")
        val modelType = if (split.training.size >= QUADRATIC_MIN_TRAINING_SAMPLES) {
            PersonalizedGazeCalibrationModel.MODEL_TYPE
        } else {
            PersonalizedGazeCalibrationModel.LINEAR_MODEL_TYPE
        }
        val standardization = computeStandardization(split.training)
        val basis = split.training.map {
            PersonalizedGazeCalibrationModel.expandBasis(modelType, standardization.transform(it.features.values))
        }
        val (betaX, betaY) = solveRidgePair(
            basis = basis,
            targetX = split.training.map { it.targetX.toDouble() },
            targetY = split.training.map { it.targetY.toDouble() },
            lambda = regularization,
        )
        val trainingMetrics = metrics(split.training, modelType, standardization, betaX, betaY, screenWidthPx, screenHeightPx, false)
        val validationMetrics = metrics(split.validation, modelType, standardization, betaX, betaY, screenWidthPx, screenHeightPx, true)
        require(validationMetrics.validationSampleCount > 0) { "validation metrics unavailable" }

        if (!validationMetrics.p95NormalizedError.isFinite() ||
            validationMetrics.p95NormalizedError > WORST_TARGET_MAX_NORMALIZED_ERROR
        ) {
            throw CalibrationFitException(
                "validation p95 error too high (${java.util.Locale.US.let { String.format(it, "%.3f", validationMetrics.p95NormalizedError) }}) — recalibrate",
            )
        }

        // Gate on held-out validation samples per target so an overfit training fit cannot hide a bad corner.
        val valByTarget = split.validation.groupBy { it.target }
        var worstTarget: CalibrationTarget? = null
        var worstTargetError = 0.0
        for ((target, targetSamples) in valByTarget) {
            var sum = 0.0
            for (sample in targetSamples) {
                val sampleBasis = PersonalizedGazeCalibrationModel.expandBasis(modelType, standardization.transform(sample.features.values))
                val dx = PersonalizedGazeCalibrationModel.dotPublic(betaX, sampleBasis) - sample.targetX
                val dy = PersonalizedGazeCalibrationModel.dotPublic(betaY, sampleBasis) - sample.targetY
                sum += sqrt(dx * dx + dy * dy)
            }
            val meanErr = sum / targetSamples.size
            if (!meanErr.isFinite() || meanErr > worstTargetError) {
                worstTargetError = if (meanErr.isFinite()) meanErr else Double.POSITIVE_INFINITY
                worstTarget = target
            }
        }
        if (!worstTargetError.isFinite() || worstTargetError > WORST_TARGET_MAX_NORMALIZED_ERROR) {
            throw CalibrationFitException(
                "screen region '${worstTarget}' validation error too high (${String.format(java.util.Locale.US, "%.3f", worstTargetError)}) — recalibrate",
            )
        }

        CalibrationFitResult(
            PersonalizedGazeCalibrationModel(
                modelVersion = PersonalizedGazeCalibrationModel.MODEL_VERSION,
                featureSchemaVersion = GazeCalibrationFeatureSchema.VERSION,
                modelType = modelType,
                regularization = regularization,
                transformSignature = transformSignature,
                standardization = standardization,
                coefficientsX = betaX,
                coefficientsY = betaY,
                trainingMetrics = trainingMetrics,
                validationMetrics = validationMetrics,
                screenWidthPx = screenWidthPx,
                screenHeightPx = screenHeightPx,
                createdAtMs = createdAtMs,
            ),
        )
    } catch (e: Exception) {
        CalibrationFitResult(null, e.message ?: "calibration fit failed")
    }

    private fun computeStandardization(samples: List<CalibrationSample>): Standardization {
        val d = GazeCalibrationFeatureSchema.DIMENSION
        if (samples.isEmpty()) throw CalibrationFitException("no training samples")
        val means = DoubleArray(d)
        for (sample in samples) for (i in 0 until d) means[i] += sample.features.values[i].toDouble()
        for (i in 0 until d) means[i] /= samples.size
        val stds = DoubleArray(d)
        for (sample in samples) for (i in 0 until d) {
            val delta = sample.features.values[i].toDouble() - means[i]
            stds[i] += delta * delta
        }
        for (i in 0 until d) {
            stds[i] = sqrt(stds[i] / max(1, samples.size - 1))
            val physicalFloor = if (i in 17..19) 0.5 else 0.005
            if (!stds[i].isFinite() || stds[i] < MIN_FEATURE_STD) {
                stds[i] = 1.0
            } else if (stds[i] < physicalFloor) {
                stds[i] = physicalFloor
            }
        }
        return Standardization(means, stds)
    }

    /**
     * Solves (X'X + lambda * D) [betaX | betaY] = [X'x | X'y] in a single pivoted elimination pass.
     * D = diag(0, 1, ..., 1) leaves the intercept beta[0] unpenalized.
     */
    private fun solveRidgePair(
        basis: List<DoubleArray>,
        targetX: List<Double>,
        targetY: List<Double>,
        lambda: Double,
    ): Pair<DoubleArray, DoubleArray> {
        if (basis.isEmpty() || basis.size != targetX.size || basis.size != targetY.size) {
            throw CalibrationFitException("invalid regression dataset")
        }
        val p = basis.first().size
        if (basis.any { it.size != p || it.any { value -> !value.isFinite() } }) {
            throw CalibrationFitException("invalid polynomial basis")
        }
        val a = Array(p) { DoubleArray(p) }
        val bx = DoubleArray(p)
        val by = DoubleArray(p)
        for (r in basis.indices) {
            val row = basis[r]
            val yx = targetX[r]
            val yy = targetY[r]
            if (!yx.isFinite() || !yy.isFinite()) throw CalibrationFitException("non-finite regression target")
            for (i in 0 until p) {
                bx[i] += row[i] * yx
                by[i] += row[i] * yy
                for (j in i until p) a[i][j] += row[i] * row[j]
            }
        }
        for (i in 0 until p) {
            for (j in 0 until i) a[i][j] = a[j][i]
            if (i >= 1) a[i][i] += lambda
        }
        return gaussianSolvePair(a, bx, by)
    }

    private fun gaussianSolvePair(
        matrix: Array<DoubleArray>,
        rhsX: DoubleArray,
        rhsY: DoubleArray,
    ): Pair<DoubleArray, DoubleArray> {
        val n = rhsX.size
        val a = Array(n) { matrix[it].copyOf() }
        val bx = rhsX.copyOf()
        val by = rhsY.copyOf()
        var maxDiag = 1.0
        for (i in 0 until n) {
            val d = abs(a[i][i])
            if (d.isFinite() && d > maxDiag) maxDiag = d
        }
        val pivotTolerance = max(1e-12, maxDiag * 1e-12)
        for (col in 0 until n) {
            var pivot = col
            for (row in col + 1 until n) if (abs(a[row][col]) > abs(a[pivot][col])) pivot = row
            val pivotAbs = abs(a[pivot][col])
            if (!pivotAbs.isFinite() || pivotAbs < pivotTolerance) {
                throw CalibrationFitException("singular or ill-conditioned ridge system")
            }
            if (pivot != col) {
                val row = a[pivot]; a[pivot] = a[col]; a[col] = row
                val tmpX = bx[pivot]; bx[pivot] = bx[col]; bx[col] = tmpX
                val tmpY = by[pivot]; by[pivot] = by[col]; by[col] = tmpY
            }
            for (row in col + 1 until n) {
                val factor = a[row][col] / a[col][col]
                if (!factor.isFinite()) throw CalibrationFitException("numerical failure during ridge solve")
                a[row][col] = 0.0
                for (j in col + 1 until n) a[row][j] -= factor * a[col][j]
                bx[row] -= factor * bx[col]
                by[row] -= factor * by[col]
            }
        }
        val solX = DoubleArray(n)
        val solY = DoubleArray(n)
        for (i in n - 1 downTo 0) {
            var sumX = bx[i]
            var sumY = by[i]
            for (j in i + 1 until n) {
                sumX -= a[i][j] * solX[j]
                sumY -= a[i][j] * solY[j]
            }
            solX[i] = sumX / a[i][i]
            solY[i] = sumY / a[i][i]
            if (!solX[i].isFinite() || !solY[i].isFinite()) {
                throw CalibrationFitException("non-finite regression coefficient")
            }
        }
        return solX to solY
    }

    private fun metrics(
        samples: List<CalibrationSample>,
        modelType: String,
        standardization: Standardization,
        betaX: DoubleArray,
        betaY: DoubleArray,
        screenWidthPx: Int?,
        screenHeightPx: Int?,
        validation: Boolean,
    ): CalibrationMetrics {
        if (samples.isEmpty()) throw CalibrationFitException("cannot compute empty metrics")
        val errors = samples.map { sample ->
            val basis = PersonalizedGazeCalibrationModel.expandBasis(modelType, standardization.transform(sample.features.values))
            val dx = dot(betaX, basis) - sample.targetX
            val dy = dot(betaY, basis) - sample.targetY
            MetricPoint(abs(dx), abs(dy), sqrt(dx * dx + dy * dy))
        }
        val scalarErrors = errors.map { it.distance }
        val pixelErrors = if (screenWidthPx != null && screenHeightPx != null && screenWidthPx > 0 && screenHeightPx > 0) {
            val w = screenWidthPx.toDouble()
            val h = screenHeightPx.toDouble()
            errors.map { pt -> sqrt((pt.dx * w) * (pt.dx * w) + (pt.dy * h) * (pt.dy * h)) }
        } else null
        return CalibrationMetrics(
            meanNormalizedError = scalarErrors.average(), medianNormalizedError = quantileFrom(scalarErrors, 0.50),
            p95NormalizedError = quantileFrom(scalarErrors, 0.95), maxNormalizedError = scalarErrors.maxOrNull() ?: 0.0,
            horizontalMae = errors.map { it.dx }.average(), verticalMae = errors.map { it.dy }.average(),
            sampleCount = samples.size, validationSampleCount = if (validation) samples.size else 0,
            meanPixelError = pixelErrors?.average(), medianPixelError = pixelErrors?.let { quantileFrom(it, 0.50) },
            p95PixelError = pixelErrors?.let { quantileFrom(it, 0.95) }, maxPixelError = pixelErrors?.maxOrNull(),
        )
    }

    private data class MetricPoint(val dx: Double, val dy: Double, val distance: Double)
    private fun dot(a: DoubleArray, b: DoubleArray): Double { if (a.size != b.size) throw CalibrationFitException("coefficient size mismatch"); var sum = 0.0; for (i in a.indices) sum += a[i] * b[i]; return sum }
    private fun quantileFrom(values: List<Double>, q: Double): Double { val sorted = values.sorted(); val index = q * (sorted.size - 1); val low = index.toInt(); val high = min(sorted.lastIndex, low + 1); val weight = index - low; return sorted[low] * (1 - weight) + sorted[high] * weight }
    private const val MIN_TOTAL_SAMPLES = 90
    private const val MIN_FEATURE_STD = 1e-4

    // Fix (audit #1): the quadratic basis over 23 features has 300 coefficients;
    // require >1.3 training observations per parameter before using it.
    private const val QUADRATIC_MIN_TRAINING_SAMPLES = 400

    // Fix (audit #10/#11): aligned with GazeEligibilityPolicy.MODEL_QUALITY_FLOOR (0.15)
    // against FaceTracker's 0.10 scale so saved calibrations always remain actionable.
    private const val WORST_TARGET_MAX_NORMALIZED_ERROR = 0.085
}
