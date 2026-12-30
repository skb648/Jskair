package com.aircontrol.tracking

/** Inputs used by the gaze eligibility policy. */
data class GazeUncertainty(
    val faceDetected: Boolean,
    val eyeQuality: Float,
    val binocularAgreement: Float,
    val poseConfidence: Float?,
    val headAngleDeg: Float?,
    val poseValid: Boolean,
    val modelQuality: Float?,
    val modelAbsent: Boolean,
    /** Number of usable eyes that contributed to the current gaze sample. */
    val eyesUsed: Int = 0,
    /** Optional head roll angle in degrees for roll-tilt gating. */
    val rollDeg: Float? = null,
) {
    val eyesCorrupted: Boolean get() = !eyeQuality.isFinite() || eyeQuality < GazeEligibilityPolicy.SEVERE_EYE_CORRUPTION
}

enum class GazeEligibility {
    NOTHING,
    UPDATE_ONLY,
    VISIBLE,
    ACTIONABLE,
    ;

    val updatesCursor: Boolean get() = this != NOTHING
    val showsCursor: Boolean get() = this == VISIBLE || this == ACTIONABLE
    val canAct: Boolean get() = this == ACTIONABLE
}

/**
 * Separates cursor visibility from action safety.
 *
 * This policy is deliberately fail-closed for action eligibility: missing,
 * malformed, non-finite, monocular, stale, or otherwise insufficient evidence
 * can never be promoted to ACTIONABLE by a default or an invalid number.
 */
object GazeEligibilityPolicy {
    const val ACTION_QUALITY = 0.45f
    const val VISIBLE_QUALITY = ACTION_QUALITY * 2f / 3f
    const val SEVERE_EYE_CORRUPTION = 0.15f
    const val ACTION_HEAD_LIMIT_DEG = 45f
    const val VISIBLE_HEAD_LIMIT_DEG = 60f
    const val ACTION_ROLL_LIMIT_DEG = 45f
    const val VISIBLE_ROLL_LIMIT_DEG = 60f
    // 0.14f accommodates IEEE-754 rounding at p95=0.085 (0.14999998f) while rejecting <=0.10f models.
    const val MODEL_QUALITY_FLOOR = 0.14f
    const val BINOCULAR_DISAGREEMENT_FLOOR = 0.25f
    const val CALIBRATION_MIN_EAR = 0.16f
    const val CALIBRATION_AGREEMENT = 0.5f
    const val ACTION_POSE_CONFIDENCE_FLOOR = 0.55f

    fun evaluate(u: GazeUncertainty): Decision {
        if (!u.faceDetected) {
            return Decision(GazeEligibility.NOTHING, GazeDiagnostics.RejectionReason.FACE_LOST)
        }

        if (!u.eyeQuality.isFinite() || !u.binocularAgreement.isFinite() ||
            u.poseConfidence?.isFinite() == false || u.headAngleDeg?.isFinite() == false ||
            u.rollDeg?.isFinite() == false || u.modelQuality?.isFinite() == false
        ) {
            return Decision(GazeEligibility.NOTHING, GazeDiagnostics.RejectionReason.INVALID_FEATURE_VECTOR)
        }

        if (u.eyesUsed !in 1..2) {
            return Decision(GazeEligibility.NOTHING, GazeDiagnostics.RejectionReason.LOW_EYE_QUALITY)
        }

        if (u.eyesCorrupted) {
            return Decision(GazeEligibility.NOTHING, GazeDiagnostics.RejectionReason.LOW_EYE_QUALITY)
        }

        val absHeadAngle = u.headAngleDeg?.let { kotlin.math.abs(it) }
        val absRoll = u.rollDeg?.let { kotlin.math.abs(it) }
        val headTooTurnedToShow = absHeadAngle != null && absHeadAngle > VISIBLE_HEAD_LIMIT_DEG
        val rollTooTiltedToShow = absRoll != null && absRoll > VISIBLE_ROLL_LIMIT_DEG
        val canShow = u.eyeQuality >= VISIBLE_QUALITY && !headTooTurnedToShow && !rollTooTiltedToShow
        if (!canShow) {
            return Decision(
                GazeEligibility.UPDATE_ONLY,
                if (u.eyeQuality < VISIBLE_QUALITY) {
                    GazeDiagnostics.RejectionReason.LOW_EYE_QUALITY
                } else {
                    GazeDiagnostics.RejectionReason.LOW_POSE_QUALITY
                },
            )
        }

        val headTooTurnedToAct = absHeadAngle != null && absHeadAngle > ACTION_HEAD_LIMIT_DEG
        val rollTooTiltedToAct = absRoll != null && absRoll > ACTION_ROLL_LIMIT_DEG
        val modelUnreliable = !u.modelAbsent && (u.modelQuality ?: 0f) < MODEL_QUALITY_FLOOR
        val disagreement = u.binocularAgreement < BINOCULAR_DISAGREEMENT_FLOOR
        val poseUnreliable = !u.poseValid || (u.poseConfidence ?: 0f) < ACTION_POSE_CONFIDENCE_FLOOR
        val notBilateral = u.eyesUsed != 2

        val canAct = u.eyeQuality >= ACTION_QUALITY &&
            !headTooTurnedToAct &&
            !rollTooTiltedToAct &&
            !modelUnreliable &&
            !disagreement &&
            !poseUnreliable &&
            !notBilateral

        return if (canAct) {
            Decision(GazeEligibility.ACTIONABLE, null)
        } else {
            Decision(
                GazeEligibility.VISIBLE,
                when {
                    u.eyeQuality < ACTION_QUALITY -> GazeDiagnostics.RejectionReason.CONFIDENCE_REJECTED
                    poseUnreliable || headTooTurnedToAct || rollTooTiltedToAct -> GazeDiagnostics.RejectionReason.LOW_POSE_QUALITY
                    modelUnreliable -> GazeDiagnostics.RejectionReason.MODEL_REJECTED
                    else -> GazeDiagnostics.RejectionReason.INVALID_FEATURE_VECTOR
                },
            )
        }
    }

    fun calibrationEligible(u: GazeUncertainty, eyeOpenness: Float): Boolean {
        if (!u.faceDetected || u.eyesUsed != 2 || !u.poseValid) return false
        if (!u.eyeQuality.isFinite() || !u.binocularAgreement.isFinite() || !eyeOpenness.isFinite()) return false
        if (u.poseConfidence?.isFinite() == false || u.headAngleDeg?.isFinite() == false || u.rollDeg?.isFinite() == false) {
            return false
        }
        val poseOk = (u.poseConfidence ?: 0f) >= ACTION_POSE_CONFIDENCE_FLOOR
        val headOk = u.headAngleDeg == null || kotlin.math.abs(u.headAngleDeg) <= ACTION_HEAD_LIMIT_DEG
        val rollOk = u.rollDeg == null || kotlin.math.abs(u.rollDeg) <= ACTION_ROLL_LIMIT_DEG
        return poseOk && headOk && rollOk &&
            u.eyeQuality >= ACTION_QUALITY &&
            eyeOpenness > CALIBRATION_MIN_EAR &&
            u.binocularAgreement >= CALIBRATION_AGREEMENT
    }

    data class Decision(
        val eligibility: GazeEligibility,
        val rejectionReason: GazeDiagnostics.RejectionReason?,
    ) {
        val updatesCursor: Boolean get() = eligibility.updatesCursor
        val showsCursor: Boolean get() = eligibility.showsCursor
        val canAct: Boolean get() = eligibility.canAct
    }
}
