package com.aircontrol.tracking

import android.app.Application
import com.aircontrol.accessibility.cursor.CursorNodeSnapshot
import com.aircontrol.data.model.CursorResponseProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class EyeCursorHardeningRegressionTest {

    @Test
    fun `nonFinite iris hold is bounded and reprimes after maxHoldFrames`() {
        val policy = GazeJumpPolicy(maxHoldFrames = 3)
        val prime = policy.evaluate(0.3f, 0.5f, irisX = 0f, irisY = 0f, timestampMs = 100L)
        assertEquals(GazeJumpPolicy.JumpOutcome.ACCEPT, prime.outcome)

        repeat(3) { i ->
            val held = policy.evaluate(0.6f, 0.5f, irisX = Float.NaN, irisY = 0f, timestampMs = 133L + i * 33L)
            assertEquals(GazeJumpPolicy.JumpOutcome.HOLD, held.outcome)
        }
        val repriced = policy.evaluate(0.6f, 0.5f, irisX = Float.NaN, irisY = 0f, timestampMs = 266L)
        assertEquals(GazeJumpPolicy.JumpOutcome.REPRIME, repriced.outcome)
        assertEquals(0.6f, repriced.x, 1e-6f)
    }

    @Test
    fun `screen travel per iris unit accepts realistic pure eye horizontal saccade`() {
        val policy = GazeJumpPolicy()
        assertEquals(1.2f, GazeJumpPolicy.SCREEN_TRAVEL_PER_IRIS_UNIT, 1e-5f)
        policy.evaluate(0.3f, 0.5f, irisX = -0.1f, irisY = 0f, timestampMs = 100L)
        val moved = policy.evaluate(0.75f, 0.5f, irisX = 0.25f, irisY = 0f, timestampMs = 133L)
        assertEquals(GazeJumpPolicy.JumpOutcome.ACCEPT, moved.outcome)
    }

    @Test
    fun `raw iris extractor maps tightened horizontal reach and stable vertical denominator`() {
        val wideOpen = eyeFixture(irisViewerX = 0.08f, irisViewerY = 0.07f, eyelidOpening = 0.28f)
        val drooping = eyeFixture(irisViewerX = 0.08f, irisViewerY = 0.07f, eyelidOpening = 0.08f)

        val rawWide = RawIrisGazeExtractor.from(BinocularEyeFeatures(wideOpen, wideOpen, null))!!
        val rawDroop = RawIrisGazeExtractor.from(BinocularEyeFeatures(drooping, drooping, null))!!

        // 0.08 / 0.16 = 0.5 signed horizontal travel -> h = 0.5 + 0.5 * 0.5 = 0.75
        assertEquals(0.5f, rawWide.signedTravelX, 1e-4f)
        assertEquals(0.75f, rawWide.h, 1e-4f)
        // Vertical travel uses stable VERTICAL_HALF_APERTURE=0.14 instead of collapsing eyelidOpening.
        assertEquals(0.5f, rawWide.signedTravelY, 1e-4f)
        assertEquals(rawWide.signedTravelY, rawDroop.signedTravelY, 1e-4f)
        assertEquals(rawWide.v, rawDroop.v, 1e-4f)
    }

    @Test
    fun `standardization clamps extreme z scores to four sigma`() {
        val std = Standardization(
            means = DoubleArray(GazeCalibrationFeatureSchema.DIMENSION) { 0.0 },
            stdDevs = DoubleArray(GazeCalibrationFeatureSchema.DIMENSION) { 1.0 },
        )
        val extreme = FloatArray(GazeCalibrationFeatureSchema.DIMENSION) { if (it % 2 == 0) 50f else -50f }
        val z = std.transform(extreme)
        assertTrue(z.indices.all { i -> if (i % 2 == 0) z[i] == 4.0 else z[i] == -4.0 })
    }

    @Test
    fun `serializer rejects tiny stdDev below physical floor and non integer dimension`() {
        val model = dummyPersonalizedModel()
        val json = org.json.JSONObject(model.toSerialized())
        val stds = json.getJSONArray("stdDevs")
        stds.put(0, 1e-6)
        assertTrue(
            PersonalizedGazeCalibrationSerializer.deserialize(
                json.toString(),
                expectedTransformSignature = "sig-v1",
            ) is CalibrationLoadResult.Invalid,
        )

        val floatIntJson = org.json.JSONObject(model.toSerialized())
        floatIntJson.put("screenWidthPx", 1080.5)
        assertTrue(
            PersonalizedGazeCalibrationSerializer.deserialize(
                floatIntJson.toString(),
                expectedTransformSignature = "sig-v1",
            ) is CalibrationLoadResult.Invalid,
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun `affine calibration fit rejects implausible gain above cap`() {
        val tinySpreadGaze = listOf(
            0.500f to 0.500f,
            0.505f to 0.500f,
            0.500f to 0.505f,
            0.505f to 0.505f,
        )
        val fullScreen = listOf(
            0.1f to 0.1f,
            0.9f to 0.1f,
            0.1f to 0.9f,
            0.9f to 0.9f,
        )
        GazeCalibration.fit(tinySpreadGaze, fullScreen)
    }

    @Test
    fun `cursor smoother scales gap reset for low fps and keeps alternating noise unboosted`() {
        val lowFpsSmoother = CursorSmoother(minCutoff = 1.0f, beta = 0.0f, leadMs = 0f, expectedFrameIntervalMs = 200L)
        val defaultSmoother = CursorSmoother(minCutoff = 1.0f, beta = 0.0f, leadMs = 0f, expectedFrameIntervalMs = 33L)
        for (smoother in listOf(lowFpsSmoother, defaultSmoother)) {
            smoother.filter(0.2f, 0.5f, 0L)
            smoother.filter(0.3f, 0.5f, 200L)
        }
        // 300ms gap exceeds default 250ms reset threshold (snaps to 0.8),
        // but stays inside 200ms * 2.5 = 500ms low-FPS threshold (remains smoothed).
        val lowFpsOut = lowFpsSmoother.filter(0.8f, 0.5f, 500L).first
        val defaultOut = defaultSmoother.filter(0.8f, 0.5f, 500L).first
        assertEquals(0.8f, defaultOut, 1e-4f)
        assertTrue("Expected low-FPS smoother to preserve state (< 0.78), got $lowFpsOut", lowFpsOut < 0.78f)

        val axisSmoother = CursorSmoother(minCutoff = 0.8f, beta = 0.0f, leadMs = 0f)
        var t = 0L
        repeat(12) { i ->
            val x = if (i % 2 == 0) 0.3f else 0.5f
            val (_, y) = axisSmoother.filter(x, 0.5f, t)
            assertEquals(0.5f, y, 1e-5f)
            t += 33L
        }
    }

    @Test
    fun `blink detector requires closureDebounceFrames and lowers threshold on downward gaze`() {
        val debounced = BlinkDetector(closureDebounceFrames = 2)
        debounced.update(0.35f, 0L)
        debounced.update(0.10f, 33L)
        assertFalse(debounced.isClosed())
        debounced.update(0.10f, 66L)
        assertTrue(debounced.isClosed())

        val down = BlinkDetector(earThreshold = 0.17f, closureDebounceFrames = 1)
        down.update(0.30f, 0L, gazeY = 0.5f) // baseline 0.30 -> closeAt=0.216 center, 0.1836 bottom
        down.update(0.195f, 33L, gazeY = 1.0f)
        assertFalse("Expected downward droop EAR 0.195 to stay open at bottom edge", down.isClosed())
        down.update(0.195f, 66L, gazeY = 0.5f)
        assertTrue("Expected EAR 0.195 to close when looking straight ahead", down.isClosed())
    }

    @Test
    fun `gaze diagnostics does not double count placeholder zero delta records`() {
        val diagnostics = GazeDiagnostics(capacity = 4)
        diagnostics.record(
            GazeDiagnostics.Sample(
                timestampMs = 100L,
                faceDetected = true,
                leftEyeValid = true,
                rightEyeValid = true,
                leftEyeQuality = 0.9f,
                rightEyeQuality = 0.9f,
                ear = 0.3f,
                rawIrisX = 0.5f,
                rawIrisY = 0.5f,
                headYawDeg = 0f,
                headPitchDeg = 0f,
                headPoseValid = true,
                headPoseConfidence = 0.9f,
                calibrationActive = false,
                personalizedModelActive = false,
                personalizedPredictionX = 0.5f,
                personalizedPredictionY = 0.5f,
                rawConfidence = 0.9f,
                finalConfidence = 0.9f,
                smoothingInputX = 0f,
                smoothingInputY = 0f,
                smoothingOutputX = 0f,
                smoothingOutputY = 0f,
                rejectionReason = GazeDiagnostics.RejectionReason.CURSOR_UPDATED,
                gazeCursorX = 0.5f,
                gazeCursorY = 0.5f,
            ),
        )
        assertTrue(
            diagnostics.completeCursorSample(
                timestampMs = 100L,
                smoothingInputX = 0.2f,
                smoothingInputY = 0.2f,
                smoothingOutputX = 0.3f,
                smoothingOutputY = 0.2f,
                reason = GazeDiagnostics.RejectionReason.CURSOR_UPDATED,
            ),
        )
        val snap = diagnostics.maybeSnapshot(1_000L)
        assertNotNull(snap)
        assertTrue("Expected smoothAvg=0.1000 without double counting, got: $snap", snap!!.contains("smoothAvg=0.1000"))
    }

    @Test
    fun `cursor snapshot bounds validity and response profile ordering hold`() {
        assertFalse(CursorNodeSnapshot().hasValidBounds)
        assertTrue(CursorNodeSnapshot(boundsLeft = 10, boundsTop = 20, boundsRight = 100, boundsBottom = 80).hasValidBounds)
        assertTrue(CursorResponseProfile.INSTANT.gazeMinCutoff > CursorResponseProfile.BALANCED.gazeMinCutoff)
        assertTrue(CursorResponseProfile.BALANCED.gazeMinCutoff > CursorResponseProfile.PRECISION.gazeMinCutoff)
        assertTrue(CursorResponseProfile.INSTANT.gazeDirectVsyncSnap)
        assertTrue(CursorResponseProfile.BALANCED.gazeDirectVsyncSnap)
    }

    private fun eyeFixture(irisViewerX: Float, irisViewerY: Float, eyelidOpening: Float) = EyeFeatures(
        eyeCenterX = 0.4f,
        eyeCenterY = 0.4f,
        irisCenterX = 0.4f + irisViewerX * 0.05f,
        irisCenterY = 0.4f + irisViewerY * 0.05f,
        irisAlongAxis = 0.5f + irisViewerX,
        irisPerpendicular = -irisViewerY,
        axisSign = 1f,
        irisViewerX = irisViewerX,
        irisViewerY = irisViewerY,
        irisDiameterOverEyeWidth = 0.3f,
        eyeWidthPx = 40f,
        eyelidOpening = eyelidOpening,
        ear = eyelidOpening,
        eyeCenterFromFaceCenterX = 0.1f,
        eyeCenterFromFaceCenterY = 0f,
        quality = 0.9f,
    )

    private fun dummyPersonalizedModel(): PersonalizedGazeCalibrationModel {
        val size = QuadraticPolynomialFeatures.size(GazeCalibrationFeatureSchema.DIMENSION)
        val m = CalibrationMetrics(0.01, 0.01, 0.02, 0.03, 0.01, 0.01, 144, 0, 10.0, 10.0, 20.0, 30.0)
        return PersonalizedGazeCalibrationModel(
            modelVersion = 1,
            featureSchemaVersion = GazeCalibrationFeatureSchema.VERSION,
            modelType = PersonalizedGazeCalibrationModel.MODEL_TYPE,
            regularization = 0.5,
            transformSignature = "sig-v1",
            standardization = Standardization(
                DoubleArray(GazeCalibrationFeatureSchema.DIMENSION),
                DoubleArray(GazeCalibrationFeatureSchema.DIMENSION) { 1.0 },
            ),
            coefficientsX = DoubleArray(size),
            coefficientsY = DoubleArray(size),
            trainingMetrics = m,
            validationMetrics = m,
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            createdAtMs = 1L,
        )
    }
}
