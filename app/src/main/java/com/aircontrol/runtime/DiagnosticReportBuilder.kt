package com.aircontrol.runtime

import android.content.Context
import android.content.Intent
import android.os.Build
import com.aircontrol.BuildConfig
import com.aircontrol.R
import com.aircontrol.util.OemBatteryGuard
import java.util.Locale

/**
 * Offline-first diagnostic report builder for troubleshooting device-specific
 * camera, delegate, thermal, or FPS behavior via the system ShareSheet.
 * Requires zero network permissions.
 */
object DiagnosticReportBuilder {

    fun buildTextReport(
        context: Context,
        snapshot: PerfTelemetry.Snapshot = PerfTelemetry.snapshot(),
        stageRecords: List<StageLog.Record> = StageLog.recentRecords,
    ): String {
        val batteryUnrestricted = OemBatteryGuard.isIgnoringBatteryOptimizations(context)
        val oem = OemBatteryGuard.detectOem()
        return buildReport(
            versionName = BuildConfig.VERSION_NAME,
            versionCode = BuildConfig.VERSION_CODE,
            packageName = context.packageName,
            manufacturer = Build.MANUFACTURER ?: "unknown",
            model = Build.MODEL ?: "unknown",
            androidRelease = Build.VERSION.RELEASE ?: "unknown",
            sdkInt = Build.VERSION.SDK_INT,
            abis = Build.SUPPORTED_ABIS?.joinToString(",") ?: "unknown",
            oemFamily = oem.name,
            batteryUnrestricted = batteryUnrestricted,
            snapshot = snapshot,
            stageRecords = stageRecords,
        )
    }

    internal fun buildReport(
        versionName: String,
        versionCode: Int,
        packageName: String,
        manufacturer: String,
        model: String,
        androidRelease: String,
        sdkInt: Int,
        abis: String,
        oemFamily: String,
        batteryUnrestricted: Boolean,
        snapshot: PerfTelemetry.Snapshot,
        stageRecords: List<StageLog.Record>,
    ): String = buildString {
        appendLine("AirControl Diagnostic Report (offline)")
        appendLine("Version: $versionName ($versionCode) | pkg=$packageName")
        appendLine("Device: $manufacturer $model | OEM=$oemFamily")
        appendLine("OS: Android $androidRelease (API $sdkInt) | ABIs=$abis")
        appendLine("Battery unrestricted: $batteryUnrestricted")
        appendLine()
        appendLine("--- Pipeline Telemetry ---")
        appendLine(
            String.format(
                Locale.US,
                "FPS: actual=%.1f configured=%d handResult=%.1f faceResult=%.1f",
                snapshot.actualFps,
                snapshot.configuredFps,
                snapshot.handResultFps,
                snapshot.faceResultFps,
            ),
        )
        appendLine("Delegates: hand=${snapshot.handDelegate} face=${snapshot.faceDelegate}")
        appendLine("Interval ms: min=${snapshot.intervalMinMs} p50=${snapshot.intervalP50Ms} p95=${snapshot.intervalP95Ms} max=${snapshot.intervalMaxMs}")
        appendLine("Hand infer ms: avg=${snapshot.handInferAvgMs} max=${snapshot.handInferMaxMs} ageP50=${snapshot.handResultAgeP50Ms} ageP95=${snapshot.handResultAgeP95Ms} ageP99=${snapshot.handResultAgeP99Ms} gateBusy=${snapshot.handGateBusy}")
        appendLine("Face infer ms: avg=${snapshot.faceInferAvgMs} max=${snapshot.faceInferMaxMs} ageP50=${snapshot.faceResultAgeP50Ms} ageP95=${snapshot.faceResultAgeP95Ms} ageP99=${snapshot.faceResultAgeP99Ms} gateBusy=${snapshot.faceGateBusy}")
        appendLine("Conversion ms: avg=${snapshot.conversionAvgMs} max=${snapshot.conversionMaxMs} | Analyzer avg=${snapshot.analyzerAvgMs} max=${snapshot.analyzerMaxMs}")
        appendLine("Cursor age ms: p50=${snapshot.cursorDispatchAgeP50Ms} p95=${snapshot.cursorDispatchAgeP95Ms}")
        appendLine("Frames: processed=${snapshot.framesProcessed} dropThrottle=${snapshot.framesDroppedThrottle} dropBackpressure=${snapshot.framesDroppedBackpressure} dropConv=${snapshot.framesDroppedConversion} shedStale=${snapshot.handFramesShedStale}")
        appendLine("Health: handRefusals=${snapshot.handRefusals} faceRefusals=${snapshot.faceRefusals} expiredRes=${snapshot.expiredReservations} ownViol=${snapshot.frameOwnershipViolations} camUnavail=${snapshot.cameraUnavailable} watchdog=${snapshot.watchdogActions} camRestarts=${snapshot.cameraRestarts} camFail=${snapshot.cameraOpenFailures} exceptions=${snapshot.pipelineExceptions}")
        appendLine()
        val latestEvents = snapshot.events.takeLast(20).asReversed()
        appendLine("--- Recent Telemetry Events (latest ${latestEvents.size}) ---")
        if (latestEvents.isEmpty()) {
            appendLine("(empty)")
        } else {
            latestEvents.forEach { appendLine(it) }
        }
        appendLine()
        val latestStages = stageRecords.take(20)
        appendLine("--- Recent StageLog (latest ${latestStages.size}) ---")
        if (latestStages.isEmpty()) {
            appendLine("(empty)")
        } else {
            latestStages.forEach { appendLine(it.format()) }
        }
    }

    fun shareReport(context: Context): Boolean {
        val report = buildTextReport(context)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, context.getString(R.string.settings_export_diagnostics))
            putExtra(Intent.EXTRA_TEXT, report)
        }
        val chooser = Intent.createChooser(send, context.getString(R.string.settings_export_diagnostics)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(chooser); true }.getOrDefault(false)
    }
}
