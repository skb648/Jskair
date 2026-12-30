package com.aircontrol.tracking

import org.json.JSONArray
import org.json.JSONObject

sealed class CalibrationLoadResult {
    data class Loaded(val model: PersonalizedGazeCalibrationModel) : CalibrationLoadResult()
    data class Invalid(val reason: String) : CalibrationLoadResult()
}

object PersonalizedGazeCalibrationSerializer {
    fun serialize(model: PersonalizedGazeCalibrationModel): String = JSONObject()
        .put("modelVersion", model.modelVersion)
        .put("featureSchemaVersion", model.featureSchemaVersion)
        .put("modelType", model.modelType)
        .put("regularization", model.regularization)
        .put("transformSignature", model.transformSignature)
        .put("means", JSONArray(model.standardization.means.toList()))
        .put("stdDevs", JSONArray(model.standardization.stdDevs.toList()))
        .put("coefficientsX", JSONArray(model.coefficientsX.toList()))
        .put("coefficientsY", JSONArray(model.coefficientsY.toList()))
        .put("trainingMetrics", metricsToJson(model.trainingMetrics))
        .put("validationMetrics", metricsToJson(model.validationMetrics))
        .put("screenWidthPx", model.screenWidthPx ?: JSONObject.NULL)
        .put("screenHeightPx", model.screenHeightPx ?: JSONObject.NULL)
        .put("createdAtMs", model.createdAtMs)
        .toString()

    fun deserialize(
        raw: String?,
        expectedModelVersion: Int = PersonalizedGazeCalibrationModel.MODEL_VERSION,
        expectedFeatureSchemaVersion: Int = GazeCalibrationFeatureSchema.VERSION,
        expectedTransformSignature: String,
    ): CalibrationLoadResult {
        if (raw.isNullOrBlank()) return CalibrationLoadResult.Invalid("serialized model is empty")
        return try {
            val root = JSONObject(raw)
            val modelVersion = root.getInt("modelVersion")
            val featureVersion = root.getInt("featureSchemaVersion")
            val modelType = root.getString("modelType")
            val signature = root.getString("transformSignature")
            if (modelVersion != expectedModelVersion) return CalibrationLoadResult.Invalid("incompatible model version")
            if (featureVersion != expectedFeatureSchemaVersion) return CalibrationLoadResult.Invalid("incompatible feature schema version")
            if (modelType != PersonalizedGazeCalibrationModel.MODEL_TYPE &&
                modelType != PersonalizedGazeCalibrationModel.LINEAR_MODEL_TYPE
            ) return CalibrationLoadResult.Invalid("incompatible model type")
            if (signature != expectedTransformSignature) return CalibrationLoadResult.Invalid("incompatible transform signature")

            val means = root.getJSONArray("means").toDoubleArrayStrict(GazeCalibrationFeatureSchema.DIMENSION)
            val stds = root.getJSONArray("stdDevs").toDoubleArrayStrict(GazeCalibrationFeatureSchema.DIMENSION)
            if (stds.any { it < MIN_STD_DEV || it > MAX_STD_DEV }) {
                return CalibrationLoadResult.Invalid("invalid standardization stdDev")
            }
            if (means.any { kotlin.math.abs(it) > MAX_MEAN_ABS }) {
                return CalibrationLoadResult.Invalid("invalid standardization mean")
            }
            val expectedCoefficientCount = PersonalizedGazeCalibrationModel.basisSize(modelType, means.size)
            val cx = root.getJSONArray("coefficientsX").toDoubleArrayStrict(expectedCoefficientCount)
            val cy = root.getJSONArray("coefficientsY").toDoubleArrayStrict(expectedCoefficientCount)
            if (cx.any { kotlin.math.abs(it) > MAX_COEFFICIENT_ABS } ||
                cy.any { kotlin.math.abs(it) > MAX_COEFFICIENT_ABS }
            ) {
                return CalibrationLoadResult.Invalid("coefficient magnitude out of bounds")
            }

            val width = root.optIntNullableStrict("screenWidthPx")
            val height = root.optIntNullableStrict("screenHeightPx")
            if ((width == null) != (height == null) || (width != null && (width <= 0 || height!! <= 0))) {
                return CalibrationLoadResult.Invalid("invalid stored screen dimensions")
            }
            val createdAt = root.getLong("createdAtMs")
            if (createdAt < 0L) return CalibrationLoadResult.Invalid("invalid creation timestamp")

            CalibrationLoadResult.Loaded(
                PersonalizedGazeCalibrationModel(
                    modelVersion = modelVersion,
                    featureSchemaVersion = featureVersion,
                    modelType = modelType,
                    regularization = root.getDouble("regularization"),
                    transformSignature = signature,
                    standardization = Standardization(means, stds),
                    coefficientsX = cx,
                    coefficientsY = cy,
                    trainingMetrics = metricsFromJson(root.getJSONObject("trainingMetrics")),
                    validationMetrics = metricsFromJson(root.getJSONObject("validationMetrics")),
                    screenWidthPx = width,
                    screenHeightPx = height,
                    createdAtMs = createdAt,
                ),
            )
        } catch (e: Exception) {
            CalibrationLoadResult.Invalid(e.message ?: "corrupt or invalid serialized model")
        }
    }

    private fun metricsToJson(m: CalibrationMetrics): JSONObject = JSONObject()
        .put("meanNormalizedError", m.meanNormalizedError)
        .put("medianNormalizedError", m.medianNormalizedError)
        .put("p95NormalizedError", m.p95NormalizedError)
        .put("maxNormalizedError", m.maxNormalizedError)
        .put("horizontalMae", m.horizontalMae)
        .put("verticalMae", m.verticalMae)
        .put("sampleCount", m.sampleCount)
        .put("validationSampleCount", m.validationSampleCount)
        .put("meanPixelError", m.meanPixelError ?: JSONObject.NULL)
        .put("medianPixelError", m.medianPixelError ?: JSONObject.NULL)
        .put("p95PixelError", m.p95PixelError ?: JSONObject.NULL)
        .put("maxPixelError", m.maxPixelError ?: JSONObject.NULL)

    private fun metricsFromJson(j: JSONObject): CalibrationMetrics = CalibrationMetrics(
        meanNormalizedError = j.getDouble("meanNormalizedError"),
        medianNormalizedError = j.getDouble("medianNormalizedError"),
        p95NormalizedError = j.getDouble("p95NormalizedError"),
        maxNormalizedError = j.getDouble("maxNormalizedError"),
        horizontalMae = j.getDouble("horizontalMae"),
        verticalMae = j.getDouble("verticalMae"),
        sampleCount = j.getInt("sampleCount"),
        validationSampleCount = j.getInt("validationSampleCount"),
        meanPixelError = j.optDoubleNullableStrict("meanPixelError"),
        medianPixelError = j.optDoubleNullableStrict("medianPixelError"),
        p95PixelError = j.optDoubleNullableStrict("p95PixelError"),
        maxPixelError = j.optDoubleNullableStrict("maxPixelError"),
    )

    private fun JSONArray.toDoubleArrayStrict(expectedLength: Int): DoubleArray {
        val len = length()
        require(len == expectedLength) { "array length $len != expected $expectedLength" }
        return DoubleArray(len) { i ->
            val raw = get(i)
            require(raw is Number) { "non-numeric array element at $i" }
            val value = raw.toDouble()
            require(value.isFinite()) { "non-finite array element at $i" }
            value
        }
    }

    private fun JSONObject.optDoubleNullableStrict(key: String): Double? {
        if (!has(key) || isNull(key)) return null
        val raw = get(key)
        require(raw is Number) { "metric '$key' must be numeric" }
        val value = raw.toDouble()
        require(value.isFinite()) { "metric '$key' must be finite" }
        return value
    }

    private fun JSONObject.optIntNullableStrict(key: String): Int? {
        if (!has(key) || isNull(key)) return null
        val raw = get(key)
        require(raw is Number) { "field '$key' must be numeric" }
        val asDouble = raw.toDouble()
        require(asDouble.isFinite() && asDouble == kotlin.math.floor(asDouble)) { "field '$key' must be an integer" }
        return getInt(key)
    }

    private const val MAX_MEAN_ABS = 1e4
    private const val MIN_STD_DEV = 1e-4
    private const val MAX_STD_DEV = 1e4
    private const val MAX_COEFFICIENT_ABS = 1e4
}
