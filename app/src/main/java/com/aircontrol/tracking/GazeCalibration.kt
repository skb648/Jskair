package com.aircontrol.tracking

/**
 * 2D affine gaze calibration: camera-space raw gaze ([RawIrisGaze], neutral 0.5,
 * viewer-frame) → normalized display-space coordinates.
 *
 * ## Persisted format
 *
 * `v<schema>:c0,c1,c2,c3,c4,c5`
 *
 * The prefix exists because this mapping is only valid for the raw gaze
 * DEFINITION it was fitted from. The historical raw signal averaged two
 * opposite-signed per-eye ratios (so its horizontal axis was ≈ constant), and an
 * affine fit built on that is not merely inaccurate, it is meaningless: it maps a
 * channel that never moved. [RAW_SCHEMA_V2] makes any such fit unusable instead of
 * silently re-applying it, so an old install degrades to the (now correct) gain
 * map rather than to garbage, and the next calibration overwrites it.
 */
class GazeCalibration(
    private val coeffs: FloatArray,
) {
    val isCalibrated: Boolean
        get() = coeffs.size == 6 && coeffs.all { it.isFinite() && kotlin.math.abs(it) <= MAX_COEFF_MAGNITUDE }

    fun map(gx: Float, gy: Float): Pair<Float, Float> {
        val safeGx = if (gx.isFinite()) gx.coerceIn(0f, 1f) else 0.5f
        val safeGy = if (gy.isFinite()) gy.coerceIn(0f, 1f) else 0.5f
        if (!isCalibrated) return safeGx to safeGy
        val sx = coeffs[0] * safeGx + coeffs[1] * safeGy + coeffs[2]
        val sy = coeffs[3] * safeGx + coeffs[4] * safeGy + coeffs[5]
        if (!sx.isFinite() || !sy.isFinite()) return safeGx to safeGy
        return sx.coerceIn(0f, 1f) to sy.coerceIn(0f, 1f)
    }

    fun toFloatArray(): FloatArray = coeffs.copyOf()

    /**
     * Per-point error of the fit: for every calibrated target, how far (in
     * normalized display units) the mapping sends the averaged gaze from where the
     * user was actually looking. Used to refuse a fit that is mathematically valid
     * but built from a sample the user missed.
     */
    fun residuals(
        gaze: List<Pair<Float, Float>>,
        screen: List<Pair<Float, Float>>,
    ): List<Float> {
        require(gaze.size == screen.size) { "gaze and screen sample counts must match" }
        return gaze.indices.map { i ->
            val (mx, my) = map(gaze[i].first, gaze[i].second)
            val dx = mx - screen[i].first
            val dy = my - screen[i].second
            kotlin.math.sqrt(dx * dx + dy * dy)
        }
    }

    companion object {
        val UNAVAILABLE = GazeCalibration(FloatArray(0))
        private const val MAX_COEFF_MAGNITUDE = 1e4f
        private const val MAX_AFFINE_GAIN = 25f
        private const val V2_PREFIX = "v2:"

        fun fromFloatArray(coeffs: FloatArray?): GazeCalibration =
            if (coeffs != null && coeffs.size == 6 && coeffs.all { it.isFinite() && kotlin.math.abs(it) <= MAX_COEFF_MAGNITUDE }) {
                GazeCalibration(coeffs.copyOf())
            } else {
                UNAVAILABLE
            }

        /**
         * Raw-gaze schema this affine mapping is valid for. v1 (the un-prefixed
         * 6-number form) predates the viewer-frame raw gaze and is rejected.
         */
        const val RAW_SCHEMA_V2 = 2

        /** Serializes in the versioned form [fromString] expects. */
        fun toStringV2(coeffs: FloatArray): String {
            require(coeffs.size == 6 && coeffs.all { it.isFinite() && kotlin.math.abs(it) <= MAX_COEFF_MAGNITUDE }) {
                "affine calibration requires 6 finite bounded coefficients"
            }
            return V2_PREFIX + coeffs.joinToString(",")
        }

        fun fromString(raw: String?): GazeCalibration {
            if (raw.isNullOrBlank()) return UNAVAILABLE
            val trimmed = raw.trim()
            if (!trimmed.startsWith(V2_PREFIX)) return UNAVAILABLE
            val payload = trimmed.removePrefix(V2_PREFIX)
            val parts = payload.split(",").map { it.trim() }
            if (parts.size != 6) return UNAVAILABLE
            val coeffs = parts.map { it.toFloatOrNull() ?: return UNAVAILABLE }.toFloatArray()
            return fromFloatArray(coeffs)
        }

        fun fit(
            gaze: List<Pair<Float, Float>>,
            screen: List<Pair<Float, Float>>,
        ): GazeCalibration {
            require(gaze.size == screen.size) { "gaze and screen sample counts must match" }
            require(gaze.size >= 3) { "at least 3 points are required for an affine fit" }
            require(gaze.all { it.first.isFinite() && it.second.isFinite() }) {
                "gaze samples must be finite"
            }
            require(screen.all { it.first.isFinite() && it.second.isFinite() }) {
                "screen samples must be finite"
            }

            val src = gaze.map { floatArrayOf(it.first, it.second) }
            val xRow = solveAxis(src, screen.map { it.first })
            val yRow = solveAxis(src, screen.map { it.second })

            val fitted = floatArrayOf(
                xRow[0], xRow[1], xRow[2],
                yRow[0], yRow[1], yRow[2],
            )
            require(fitted.all { it.isFinite() && kotlin.math.abs(it) <= MAX_COEFF_MAGNITUDE }) {
                "gaze calibration produced invalid coefficients"
            }
            require(
                kotlin.math.abs(fitted[0]) <= MAX_AFFINE_GAIN &&
                    kotlin.math.abs(fitted[1]) <= MAX_AFFINE_GAIN &&
                    kotlin.math.abs(fitted[3]) <= MAX_AFFINE_GAIN &&
                    kotlin.math.abs(fitted[4]) <= MAX_AFFINE_GAIN,
            ) {
                "gaze calibration gain out of plausible range"
            }
            return GazeCalibration(fitted)
        }

        private fun solveAxis(src: List<FloatArray>, dst: List<Float>): FloatArray {
            val n = src.size.toDouble()
            var meanX = 0.0; var meanY = 0.0; var meanD = 0.0
            for (i in src.indices) {
                meanX += src[i][0].toDouble()
                meanY += src[i][1].toDouble()
                meanD += dst[i].toDouble()
            }
            meanX /= n; meanY /= n; meanD /= n

            // Center inputs before forming the normal equations to avoid catastrophic cancellation.
            var sxx = 0.0; var sxy = 0.0; var syy = 0.0
            var sxd = 0.0; var syd = 0.0
            for (i in src.indices) {
                val x = src[i][0].toDouble() - meanX
                val y = src[i][1].toDouble() - meanY
                val d = dst[i].toDouble() - meanD
                sxx += x * x; sxy += x * y; syy += y * y
                sxd += x * d; syd += y * d
            }

            val det = sxx * syy - sxy * sxy
            val scale = kotlin.math.max(1.0, kotlin.math.max(sxx, syy) * kotlin.math.max(sxx, syy))
            require(det.isFinite() && kotlin.math.abs(det) >= scale * 1e-12) {
                "Gaze calibration samples are singular or ill-conditioned"
            }
            val a = (syy * sxd - sxy * syd) / det
            val b = (sxx * syd - sxy * sxd) / det
            val c = meanD - a * meanX - b * meanY
            return floatArrayOf(a.toFloat(), b.toFloat(), c.toFloat())
        }
    }
}
