package com.aircontrol.tracking

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Monitors device thermal status and reports it as a flow.
 *
 * On API 29+ uses [PowerManager.currentThermalStatus].
 * On API 26–28 (where the thermal-status API is unavailable), falls back to
 * temperature heuristics from [BatteryManager] so thermal protection isn't dead
 * on those devices (fix #23).
 */
enum class ThermalStatus {
    NONE,
    LIGHT,
    MODERATE,
    SEVERE,
    CRITICAL,
}

class ThermalMonitor(
    private val context: Context,
    private val scope: CoroutineScope,
    // Fix #41: default interval 5s; callers that want desync pass an explicit value.
    private val pollingIntervalMs: Long = 5000L,
) {
    private val powerManager: PowerManager? =
        context.getSystemService(Context.POWER_SERVICE) as? PowerManager

    private val _thermalStatus = MutableStateFlow(ThermalStatus.NONE)
    val thermalStatus: StateFlow<ThermalStatus> = _thermalStatus.asStateFlow()

    // Perf audit P5: every poll emits here — even when the status is unchanged
    // — so a downstream ThermalGovernor can count *consecutive samples* for
    // hysteresis. The StateFlow above only re-emits on change, which cannot
    // distinguish "steady SEVERE" from "flapping into SEVERE".
    private val _thermalSamples = MutableSharedFlow<ThermalStatus>(
        extraBufferCapacity = 4,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val thermalSamples: SharedFlow<ThermalStatus> = _thermalSamples.asSharedFlow()

    @Volatile
    private var monitoringJob: Job? = null

    // Battery-temperature based fallback receiver for API < 29.
    @Volatile
    private var batteryTempReceiver: BroadcastReceiver? = null
    private val statusLock = Any()

    fun startMonitoring() {
        synchronized(statusLock) {
            if (monitoringJob?.isActive == true) return
            monitoringJob = scope.launch(Dispatchers.Default) {
                while (true) {
                    checkThermalStatus(null)
                    delay(pollingIntervalMs)
                }
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                registerBatteryTempFallback()
            }
        }
        Timber.i("Thermal monitoring started (interval=%dms, API=%d)", pollingIntervalMs, Build.VERSION.SDK_INT)
    }

    fun stopMonitoring(resetStatus: Boolean = true) {
        synchronized(statusLock) {
            monitoringJob?.cancel()
            monitoringJob = null
            unregisterBatteryTempFallback()
            if (resetStatus) {
                _thermalStatus.value = ThermalStatus.NONE
            }
        }
        Timber.i("Thermal monitoring stopped")
    }

    private fun checkThermalStatus(batteryIntent: Intent?) {
        val thermalStatus = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val status = try {
                powerManager?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
            } catch (e: Exception) {
                Timber.w(e, "Failed to read thermal status")
                PowerManager.THERMAL_STATUS_NONE
            }
            when (status) {
                PowerManager.THERMAL_STATUS_NONE -> ThermalStatus.NONE
                PowerManager.THERMAL_STATUS_LIGHT -> ThermalStatus.LIGHT
                PowerManager.THERMAL_STATUS_MODERATE -> ThermalStatus.MODERATE
                PowerManager.THERMAL_STATUS_SEVERE -> ThermalStatus.SEVERE
                PowerManager.THERMAL_STATUS_CRITICAL,
                PowerManager.THERMAL_STATUS_EMERGENCY,
                PowerManager.THERMAL_STATUS_SHUTDOWN -> ThermalStatus.CRITICAL
                else -> ThermalStatus.NONE
            }
        } else {
            readBatteryTempStatus(batteryIntent)
        }

        synchronized(statusLock) {
            val prev = _thermalStatus.value
            if (prev != thermalStatus) {
                Timber.i("Thermal status changed: %s → %s", prev, thermalStatus)
                _thermalStatus.value = thermalStatus
            }
        }
        _thermalSamples.tryEmit(thermalStatus)
    }

    private fun readBatteryTempStatus(deliveredIntent: Intent?): ThermalStatus {
        return try {
            val intent = deliveredIntent
                ?: context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val tempTenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
            val tempC = tempTenths / 10f
            when {
                tempC >= 50f -> ThermalStatus.CRITICAL
                tempC >= 45f -> ThermalStatus.SEVERE
                tempC >= 40f -> ThermalStatus.MODERATE
                tempC >= 35f -> ThermalStatus.LIGHT
                else -> ThermalStatus.NONE
            }
        } catch (e: Exception) {
            Timber.w(e, "Failed to read battery temp on API<29")
            ThermalStatus.NONE
        }
    }

    private fun registerBatteryTempFallback() {
        if (batteryTempReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_BATTERY_CHANGED) checkThermalStatus(intent)
            }
        }
        batteryTempReceiver = receiver
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        context.registerReceiver(receiver, filter)
    }

    private fun unregisterBatteryTempFallback() {
        batteryTempReceiver?.let {
            runCatching { context.unregisterReceiver(it) }
        }
        batteryTempReceiver = null
    }
}
