package com.aircontrol.runtime

import com.aircontrol.R
import com.aircontrol.util.OemBatteryGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OemBatteryGuardAndDiagnosticsTest {

    @Test
    fun `detectOem maps major OEM manufacturers accurately`() {
        assertEquals(OemBatteryGuard.OemFamily.SAMSUNG, OemBatteryGuard.detectOem("samsung"))
        assertEquals(OemBatteryGuard.OemFamily.XIAOMI, OemBatteryGuard.detectOem("Xiaomi"))
        assertEquals(OemBatteryGuard.OemFamily.XIAOMI, OemBatteryGuard.detectOem("POCO"))
        assertEquals(OemBatteryGuard.OemFamily.VIVO, OemBatteryGuard.detectOem("vivo"))
        assertEquals(OemBatteryGuard.OemFamily.OPPO_REALME, OemBatteryGuard.detectOem("realme"))
        assertEquals(OemBatteryGuard.OemFamily.ONEPLUS, OemBatteryGuard.detectOem("OnePlus"))
        assertEquals(OemBatteryGuard.OemFamily.GENERIC, OemBatteryGuard.detectOem("Google"))
    }

    @Test
    fun `guidanceBodyRes returns distinct vendor hint resources`() {
        assertEquals(R.string.oem_battery_hint_samsung, OemBatteryGuard.guidanceBodyRes(OemBatteryGuard.OemFamily.SAMSUNG))
        assertEquals(R.string.oem_battery_hint_xiaomi, OemBatteryGuard.guidanceBodyRes(OemBatteryGuard.OemFamily.XIAOMI))
        assertEquals(R.string.oem_battery_hint_generic, OemBatteryGuard.guidanceBodyRes(OemBatteryGuard.OemFamily.GENERIC))
    }

    @Test
    fun `buildReport includes device telemetry delegates and StageLog offline`() {
        val snap = PerfTelemetry.Snapshot(
            framesProcessed = 1200,
            framesDroppedThrottle = 12,
            framesDroppedNoTracker = 0,
            intervalMinMs = 30,
            intervalP50Ms = 33,
            intervalP95Ms = 42,
            intervalMaxMs = 68,
            actualFps = 30.3f,
            configuredFps = 30,
            analyzerAvgMs = 4,
            analyzerMaxMs = 12,
            handInferAvgMs = 18,
            handInferMaxMs = 31,
            faceInferAvgMs = 0,
            faceInferMaxMs = 0,
            conversionAvgMs = 2,
            conversionMaxMs = 6,
            framesDroppedBackpressure = 1,
            framesDroppedConversion = 0,
            handFramesShedStale = 0,
            handGateBusy = false,
            faceGateBusy = false,
            handRefusals = 0,
            faceRefusals = 0,
            expiredReservations = 0,
            watchdogActions = 0,
            events = emptyList(),
            handDelegate = "CPU",
            faceDelegate = "UNINITIALIZED",
        )
        val stage = listOf(
            StageLog.Record(
                stage = StageLog.Stage.CAMERA_INIT_RUNNING,
                component = "CameraService",
                ok = true,
                detail = "fps=30",
                errorClass = null,
                errorMessage = null,
                elapsedRealtimeMs = 1000L,
            ),
        )
        val text = DiagnosticReportBuilder.buildReport(
            versionName = "1.0.0",
            versionCode = 10,
            packageName = "com.aircontrol",
            manufacturer = "samsung",
            model = "SM-X216B",
            androidRelease = "16",
            sdkInt = 36,
            abis = "arm64-v8a",
            oemFamily = "SAMSUNG",
            batteryUnrestricted = true,
            snapshot = snap,
            stageRecords = stage,
        )
        assertTrue(text.contains("AirControl Diagnostic Report (offline)"))
        assertTrue(text.contains("samsung SM-X216B"))
        assertTrue(text.contains("actual=30.3"))
        assertTrue(text.contains("hand=CPU"))
        assertTrue(text.contains("CAMERA_INIT_RUNNING OK"))
        assertTrue(text.contains("Battery unrestricted: true"))
    }
}
