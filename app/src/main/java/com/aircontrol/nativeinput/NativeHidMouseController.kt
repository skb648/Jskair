package com.aircontrol.nativeinput

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppQosSettings
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.Locale
import java.util.concurrent.Executor
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber

/**
 * Experimental Bluetooth HID mouse path. Public BluetoothHidDevice APIs are
 * available from Android 9 / API 28. Every public operation therefore exits
 * before touching an API-28 symbol on older devices.
 */
private const val TAG = "NativeHidController"
private const val PERMISSION_CACHE_MS = 500L

@Singleton
class NativeHidMouseController @Inject constructor(
    @ApplicationContext private val context: Context,
) : NativeMouseInput {
    private val _status = MutableStateFlow(NativeHidMouseStatus(state = NativeHidMouseState.OFF))
    val status: StateFlow<NativeHidMouseStatus> = _status.asStateFlow()

    @Volatile private var adapter: BluetoothAdapter? = null
    @Volatile private var hidDevice: BluetoothHidDevice? = null
    @Volatile private var connectedHost: BluetoothDevice? = null
    @Volatile private var wantActive = false
    @Volatile private var sessionGen = 0L
    @Volatile private var cachedBtPermission = false
    @Volatile private var cachedBtPermissionAtMs = 0L
    private var isReceiverRegistered = false
    private val reportBuffer = ByteArray(HidMouseDescriptor.REPORT_SIZE)
    private val callbackExecutor: Executor = Executor { it.run() }
    private val mainHandler = Handler(Looper.getMainLooper())

    private fun hasBluetoothConnectPermission(useCache: Boolean = false): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val now = SystemClock.elapsedRealtime()
        if (useCache && now - cachedBtPermissionAtMs in 0L until PERMISSION_CACHE_MS) {
            return cachedBtPermission
        }
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
        cachedBtPermission = granted
        cachedBtPermissionAtMs = now
        return granted
    }

    /**
     * Keep the API-28-only constructor inside an explicitly API-gated method.
     *
     * A property/getter annotation does not make the constructor invocation in
     * the lazy initializer safe from Android Lint's NewApi analysis.
     */
    @RequiresApi(Build.VERSION_CODES.P)
    private fun createSdpSettings(): BluetoothHidDeviceAppSdpSettings =
        BluetoothHidDeviceAppSdpSettings(
            "AirControl Mouse",
            "AirControl hand-tracking mouse (experimental)",
            "AirControl",
            BluetoothHidDevice.SUBCLASS1_MOUSE,
            HidMouseDescriptor.DESCRIPTOR,
        )

    @RequiresApi(Build.VERSION_CODES.P)
    private fun createHidCallback(gen: Long): BluetoothHidDevice.Callback = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, registered: Boolean) {
            synchronized(this@NativeHidMouseController) {
                if (gen != sessionGen || !wantActive) return
                Timber.tag(TAG).i("HID app status: registered=$registered hostPresent=${pluggedDevice != null}")
                if (registered) {
                    val isHostConnected = pluggedDevice != null && try {
                        hidDevice?.getConnectionState(pluggedDevice) == BluetoothProfile.STATE_CONNECTED
                    } catch (_: SecurityException) {
                        false
                    }
                    if (isHostConnected) {
                        connectedHost = pluggedDevice
                        setState(NativeHidMouseState.CONNECTED, host = pluggedDevice)
                    } else {
                        setState(NativeHidMouseState.REGISTERED)
                    }
                } else {
                    connectedHost = null
                    wantActive = false
                    setState(NativeHidMouseState.ERROR, "HID app unregistered (OEM/profile limitation)")
                }
            }
        }

        override fun onConnectionStateChanged(device: BluetoothDevice, state: Int) {
            synchronized(this@NativeHidMouseController) {
                if (gen != sessionGen) return
                Timber.tag(TAG).i("HID connection state ${stateName(state)}")
                when (state) {
                    BluetoothProfile.STATE_CONNECTED -> {
                        if (!wantActive) return
                        connectedHost = device
                        setState(NativeHidMouseState.CONNECTED, host = device)
                    }
                    BluetoothProfile.STATE_CONNECTING -> {
                        if (!wantActive) return
                        setState(NativeHidMouseState.CONNECTING, host = device)
                    }
                    BluetoothProfile.STATE_DISCONNECTING -> {
                        connectedHost = null
                        if (wantActive) {
                            setState(NativeHidMouseState.REGISTERED, "Disconnecting…", host = device)
                        } else {
                            setState(NativeHidMouseState.OFF)
                        }
                    }
                    else -> {
                        connectedHost = null
                        if (wantActive) setState(NativeHidMouseState.REGISTERED) else setState(NativeHidMouseState.OFF)
                    }
                }
            }
        }

        override fun onGetReport(device: BluetoothDevice, type: Byte, id: Byte, bufferSize: Int) {
            Timber.tag(TAG).d("onGetReport type=$type id=$id")
            reportUnsupported(device)
        }

        override fun onSetReport(device: BluetoothDevice, type: Byte, id: Byte, data: ByteArray?) {
            Timber.tag(TAG).d("onSetReport type=$type id=$id")
            reportUnsupported(device)
        }

        override fun onSetProtocol(device: BluetoothDevice, protocol: Byte) {
            Timber.tag(TAG).d("onSetProtocol protocol=$protocol")
            try {
                hidDevice?.reportError(device, BluetoothHidDevice.ERROR_RSP_SUCCESS)
            } catch (_: SecurityException) {
                Timber.tag(TAG).w("onSetProtocol ack permission denied")
            } catch (t: Throwable) {
                Timber.tag(TAG).w("onSetProtocol ack failed: ${t.message}")
            }
        }

        override fun onInterruptData(device: BluetoothDevice, reportId: Byte, data: ByteArray?) {
            Timber.tag(TAG).d("onInterruptData reportId=$reportId")
        }

        override fun onVirtualCableUnplug(device: BluetoothDevice) {
            synchronized(this@NativeHidMouseController) {
                if (gen != sessionGen) return
                Timber.tag(TAG).i("Virtual cable unplugged")
                connectedHost = null
                if (wantActive) setState(NativeHidMouseState.REGISTERED) else setState(NativeHidMouseState.OFF)
            }
        }

        private fun reportUnsupported(device: BluetoothDevice) {
            try {
                hidDevice?.reportError(device, BluetoothHidDevice.ERROR_RSP_UNSUPPORTED_REQ)
            } catch (_: SecurityException) {
                Timber.tag(TAG).w("reportError permission denied")
            } catch (t: Throwable) {
                Timber.tag(TAG).w("reportError failed: ${t.message}")
            }
        }
    }

    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_ON -> {
                    Timber.tag(TAG).i("Bluetooth on — trying HID registration")
                    synchronized(this@NativeHidMouseController) {
                        if (wantActive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) registerProxy()
                    }
                }
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                    Timber.tag(TAG).w("Bluetooth off — HID path suspended")
                    synchronized(this@NativeHidMouseController) {
                        sessionGen++
                        mainHandler.removeCallbacksAndMessages(null)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                            closeProxyLocked()
                        } else {
                            hidDevice = null
                            connectedHost = null
                        }
                        if (wantActive) setState(NativeHidMouseState.AVAILABLE, "Bluetooth is off")
                    }
                }
            }
        }
    }

    val isHidApiAvailable: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P

    @Synchronized
    fun start() {
        if (wantActive) return
        wantActive = true
        sessionGen++
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            wantActive = false
            setState(NativeHidMouseState.UNSUPPORTED, "BluetoothHidDevice requires Android 9+ (API 28)")
            return
        }
        val manager = context.getSystemService(BluetoothManager::class.java)
        adapter = manager?.adapter
        if (adapter == null) {
            wantActive = false
            setState(NativeHidMouseState.UNSUPPORTED, "No Bluetooth adapter on this device")
            return
        }
        if (!isReceiverRegistered) {
            try {
                ContextCompat.registerReceiver(
                    context,
                    bluetoothStateReceiver,
                    IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
                isReceiverRegistered = true
            } catch (e: Exception) {
                Timber.tag(TAG).w("Failed to register Bluetooth state receiver: ${e.message}")
            }
        }
        if (!hasBluetoothConnectPermission()) {
            wantActive = false
            setState(NativeHidMouseState.ERROR, "Missing BLUETOOTH_CONNECT permission")
            return
        }
        if (adapter?.isEnabled != true) {
            setState(NativeHidMouseState.AVAILABLE, "Bluetooth is off — turn it on to register the HID mouse")
            return
        }
        registerProxyIfSupported()
    }

    @Synchronized
    fun stop() {
        wantActive = false
        sessionGen++
        cachedBtPermissionAtMs = 0L
        mainHandler.removeCallbacksAndMessages(null)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            hidDevice = null
            connectedHost = null
            setState(NativeHidMouseState.OFF)
            return
        }
        closeProxyLocked()
        if (isReceiverRegistered) {
            try {
                context.unregisterReceiver(bluetoothStateReceiver)
            } catch (_: Exception) {
            }
            isReceiverRegistered = false
        }
        setState(NativeHidMouseState.OFF)
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun closeProxyLocked() {
        val hid = hidDevice
        val host = connectedHost
        hidDevice = null
        connectedHost = null
        if (hid != null) {
            if (host != null) {
                try {
                    hid.disconnect(host)
                } catch (_: SecurityException) {
                    Timber.tag(TAG).w("disconnect permission denied during stop")
                } catch (t: Throwable) {
                    Timber.tag(TAG).w("disconnect failed during stop: ${t.message}")
                }
            }
            try {
                hid.unregisterApp()
            } catch (_: SecurityException) {
                Timber.tag(TAG).w("unregisterApp permission")
            } catch (t: Throwable) {
                Timber.tag(TAG).w("unregisterApp failed: ${t.message}")
            }
            try {
                adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, hid)
            } catch (_: Throwable) {
            }
        }
    }

    @SuppressLint("MissingPermission")
    @Synchronized
    fun bondedHosts(): List<HidHostInfo> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return emptyList()
        if (!hasBluetoothConnectPermission()) return emptyList()
        val adapter = this.adapter ?: context.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null) return emptyList()
        return try {
            adapter.bondedDevices.orEmpty()
                .map { HidHostInfo(name = it.name ?: "Bluetooth device", address = it.address) }
                .sortedBy { it.name.lowercase(Locale.ROOT) }
        } catch (se: SecurityException) {
            cachedBtPermission = false
            cachedBtPermissionAtMs = 0L
            Timber.tag(TAG).w("bondedDevices permission denied")
            emptyList()
        }
    }

    @Synchronized
    fun connectHost(address: String) {
        val gen = sessionGen
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) {
            setStateSafe(gen, NativeHidMouseState.UNSUPPORTED, "Bluetooth HID requires Android 9+")
            return
        }
        if (!hasBluetoothConnectPermission()) {
            setStateSafe(gen, NativeHidMouseState.ERROR, "Missing BLUETOOTH_CONNECT permission")
            return
        }
        if (!BluetoothAdapter.checkBluetoothAddress(address)) {
            setStateSafe(gen, NativeHidMouseState.ERROR, "Invalid host address")
            return
        }
        val adapter = this.adapter ?: return setStateSafe(gen, NativeHidMouseState.ERROR, "Bluetooth adapter unavailable")
        val hid = hidDevice ?: return setStateSafe(gen, NativeHidMouseState.ERROR, "HID device not registered yet")
        val device = try {
            adapter.getRemoteDevice(address)
        } catch (_: Throwable) {
            return setStateSafe(gen, NativeHidMouseState.ERROR, "Invalid host address")
        }
        try {
            if (device.bondState != BluetoothDevice.BOND_BONDED) {
                setStateSafe(gen, NativeHidMouseState.ERROR, "Host device is not paired")
                return
            }
            setState(NativeHidMouseState.CONNECTING, host = device)
            val ok = hid.connect(device)
            if (!ok) setStateSafe(gen, NativeHidMouseState.ERROR, "HID connect() returned false (OEM may refuse HID Device role)")
        } catch (_: SecurityException) {
            cachedBtPermission = false
            cachedBtPermissionAtMs = 0L
            setStateSafe(gen, NativeHidMouseState.ERROR, "Missing BLUETOOTH_CONNECT permission")
        } catch (t: Throwable) {
            setStateSafe(gen, NativeHidMouseState.ERROR, "HID connect failed: ${t.message}")
        }
    }

    @Synchronized
    fun disconnectHost() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        if (!hasBluetoothConnectPermission()) return
        val hid = hidDevice ?: return
        val host = connectedHost ?: return
        try {
            hid.disconnect(host)
        } catch (_: SecurityException) {
            cachedBtPermission = false
            cachedBtPermissionAtMs = 0L
            Timber.tag(TAG).w("disconnect permission denied")
        } catch (t: Throwable) {
            Timber.tag(TAG).w("disconnect failed: ${t.message}")
        }
    }

    @Synchronized
    override fun move(dx: Int, dy: Int): Boolean {
        if (dx == 0 && dy == 0) return true
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
        if (!hasBluetoothConnectPermission(useCache = true)) return false
        val hid = hidDevice ?: return false
        val host = connectedHost ?: return false
        if (_status.value.state != NativeHidMouseState.CONNECTED) return false
        HidMouseReport.writeMovement(reportBuffer, dx, dy)
        return try {
            hid.sendReport(host, HidMouseDescriptor.REPORT_ID, reportBuffer)
        } catch (_: SecurityException) {
            cachedBtPermission = false
            cachedBtPermissionAtMs = 0L
            setStateSafe(sessionGen, NativeHidMouseState.ERROR, "Missing BLUETOOTH_CONNECT permission")
            false
        } catch (t: Throwable) {
            Timber.tag(TAG).w("sendReport failed: ${t.message}")
            false
        }
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun registerProxyIfSupported() = registerProxy()

    @RequiresApi(Build.VERSION_CODES.P)
    private fun registerProxy() {
        if (hidDevice != null) return
        if (!hasBluetoothConnectPermission()) {
            wantActive = false
            setState(NativeHidMouseState.ERROR, "Missing BLUETOOTH_CONNECT permission")
            return
        }
        val gen = sessionGen
        setState(NativeHidMouseState.REGISTERING)
        val listener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                val hid = proxy as? BluetoothHidDevice ?: run {
                    runCatching { adapter?.closeProfileProxy(profile, proxy) }
                    synchronized(this@NativeHidMouseController) {
                        if (gen == sessionGen) {
                            wantActive = false
                            setStateSafe(gen, NativeHidMouseState.ERROR, "HID_DEVICE proxy unavailable")
                        }
                    }
                    return
                }
                synchronized(this@NativeHidMouseController) {
                    if (!wantActive || gen != sessionGen) {
                        runCatching { adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, hid) }
                        return
                    }
                    // Assign before registerApp() so a synchronous onAppStatusChanged callback sees hidDevice.
                    hidDevice = hid
                    try {
                        val registeredOk = hid.registerApp(
                            createSdpSettings(),
                            qosSettings(),
                            qosSettings(),
                            callbackExecutor,
                            createHidCallback(gen),
                        )
                        if (!registeredOk) {
                            hidDevice = null
                            wantActive = false
                            runCatching { adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, hid) }
                            setStateSafe(
                                gen,
                                NativeHidMouseState.ERROR,
                                "registerApp returned false (OEM may block HID Device role)",
                            )
                        }
                    } catch (_: SecurityException) {
                        hidDevice = null
                        wantActive = false
                        cachedBtPermission = false
                        cachedBtPermissionAtMs = 0L
                        runCatching { adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, hid) }
                        setStateSafe(gen, NativeHidMouseState.ERROR, "Missing BLUETOOTH_CONNECT permission")
                    } catch (t: Throwable) {
                        hidDevice = null
                        wantActive = false
                        runCatching { adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, hid) }
                        setStateSafe(gen, NativeHidMouseState.ERROR, "registerApp failed: ${t.message}")
                    }
                }
            }

            override fun onServiceDisconnected(profile: Int) {
                synchronized(this@NativeHidMouseController) {
                    if (gen != sessionGen) return
                    Timber.tag(TAG).w("HID profile service disconnected")
                    hidDevice = null
                    connectedHost = null
                    if (wantActive) {
                        setStateSafe(
                            gen,
                            NativeHidMouseState.AVAILABLE,
                            "Bluetooth HID service disconnected — toggle the feature to retry",
                        )
                    }
                }
            }
        }
        try {
            if (adapter?.getProfileProxy(context, listener, BluetoothProfile.HID_DEVICE) != true) {
                wantActive = false
                setState(NativeHidMouseState.ERROR, "getProfileProxy failed (HID Device role unavailable on this build)")
            }
        } catch (_: SecurityException) {
            wantActive = false
            setState(NativeHidMouseState.ERROR, "Missing Bluetooth permission")
        } catch (t: Throwable) {
            wantActive = false
            setState(NativeHidMouseState.ERROR, "getProfileProxy failed: ${t.message}")
        }
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun qosSettings(): BluetoothHidDeviceAppQosSettings? = try {
        BluetoothHidDeviceAppQosSettings(
            BluetoothHidDeviceAppQosSettings.SERVICE_BEST_EFFORT,
            0, 0, 0, 0, 0,
        )
    } catch (t: Throwable) {
        Timber.tag(TAG).w("QoS settings unavailable: ${t.message}")
        null
    }

    @Synchronized
    private fun setState(state: NativeHidMouseState, reason: String? = null, host: BluetoothDevice? = null) {
        _status.value = NativeHidMouseStatus(
            state = state,
            reason = reason,
            hostName = try {
                host?.name
            } catch (_: SecurityException) {
                "Bluetooth device"
            },
            hostAddress = host?.address,
        )
        Timber.tag(TAG).i("state=$state reason=$reason hostPresent=${host != null}")
    }

    private fun setStateSafe(gen: Long, state: NativeHidMouseState, reason: String? = null, host: BluetoothDevice? = null) {
        mainHandler.post {
            synchronized(this@NativeHidMouseController) {
                if (gen != sessionGen) return@post
                setState(state, reason, host)
            }
        }
    }

    private fun stateName(state: Int): String = when (state) {
        BluetoothProfile.STATE_CONNECTED -> "CONNECTED"
        BluetoothProfile.STATE_CONNECTING -> "CONNECTING"
        BluetoothProfile.STATE_DISCONNECTING -> "DISCONNECTING"
        BluetoothProfile.STATE_DISCONNECTED -> "DISCONNECTED"
        else -> "UNKNOWN($state)"
    }
}

data class HidHostInfo(val name: String, val address: String)
