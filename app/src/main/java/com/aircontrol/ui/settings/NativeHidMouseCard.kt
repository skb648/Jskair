package com.aircontrol.ui.settings

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aircontrol.R
import com.aircontrol.nativeinput.HidHostInfo
import com.aircontrol.nativeinput.NativeHidMouseState
import com.aircontrol.ui.Dimens

/**
 * HID POC (Phase 1): experimental Native HID Mouse card. Opt-in switch, live
 * controller status, and a bonded-host picker for the receiver device.
 * Completely isolated from the existing control-path settings — flipping
 * anything here can never change the accessibility control behavior while the
 * switch is OFF (default).
 */
@OptIn(ExperimentalLayoutApi::class)
@androidx.compose.runtime.Composable
internal fun NativeHidMouseCard(viewModel: SettingsViewModel, enabled: Boolean) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val status by viewModel.nativeHidStatus.collectAsStateWithLifecycle()
    var hosts by remember { mutableStateOf(emptyList<HidHostInfo>()) }

    fun hasBtConnectPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    var hasBtPermission by remember { mutableStateOf(hasBtConnectPermission()) }
    DisposableEffect(lifecycleOwner, context, enabled) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val grantedNow = hasBtConnectPermission()
                hasBtPermission = grantedNow
                if (enabled && grantedNow) {
                    hosts = viewModel.bondedHidHosts()
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Android 12+ requires the runtime BLUETOOTH_CONNECT permission before any
    // HID registration / host listing; older versions grant it at install.
    val btPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasBtPermission = granted
        if (granted) {
            viewModel.updateNativeHidMouseEnabled(true)
            hosts = viewModel.bondedHidHosts()
        }
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        shape = RoundedCornerShape(Dimens.cardCornerRadius),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(Dimens.paddingMedium),
        ) {
            val hidTitle = stringResource(R.string.settings_native_hid_title)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = hidTitle,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                Switch(
                    checked = enabled,
                    onCheckedChange = { want ->
                        val grantedNow = hasBtConnectPermission()
                        hasBtPermission = grantedNow
                        if (want && !grantedNow) {
                            btPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
                        } else {
                            viewModel.updateNativeHidMouseEnabled(want)
                        }
                    },
                    // Fix (verified U9): labelled switch for screen readers.
                    modifier = Modifier.semantics {
                        contentDescription = hidTitle
                    },
                )
            }
            Text(
                text = stringResource(R.string.settings_native_hid_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // Environment line: what THIS device reports (requirement: expose
            // API level + HID API availability for field testing).
            Text(
                text = stringResource(
                    R.string.settings_native_hid_env,
                    Build.VERSION.SDK_INT,
                    stringResource(
                        if (viewModel.nativeHidApiAvailable) {
                            R.string.settings_native_hid_api_available
                        } else {
                            R.string.settings_native_hid_api_unavailable
                        },
                    ),
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(Dimens.spacing8))
            val stateLabel = when (status.state) {
                NativeHidMouseState.OFF -> stringResource(R.string.hid_state_off)
                NativeHidMouseState.UNSUPPORTED -> stringResource(R.string.hid_state_unsupported)
                NativeHidMouseState.AVAILABLE -> stringResource(R.string.hid_state_available)
                NativeHidMouseState.REGISTERING -> stringResource(R.string.hid_state_registering)
                NativeHidMouseState.REGISTERED -> stringResource(R.string.hid_state_registered)
                NativeHidMouseState.CONNECTING -> stringResource(R.string.hid_state_connecting)
                NativeHidMouseState.CONNECTED -> stringResource(R.string.hid_state_connected)
                NativeHidMouseState.ERROR -> stringResource(R.string.hid_state_error)
            }
            Text(
                text = stringResource(R.string.settings_native_hid_state_prefix) + " " +
                    stateLabel + (status.reason?.let { " — $it" } ?: ""),
                style = MaterialTheme.typography.bodySmall,
                color = if (status.state == NativeHidMouseState.ERROR) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
            if (enabled) {
                Spacer(modifier = Modifier.height(Dimens.spacing8))
                Text(
                    text = stringResource(R.string.settings_native_hid_howto),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(Dimens.spacing8))
                FlowRow(
                    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(Dimens.spacing8),
                    verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(Dimens.spacing8),
                ) {
                    OutlinedButton(onClick = {
                        runCatching {
                            context.startActivity(
                                Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                            )
                        }
                    }) { Text(stringResource(R.string.settings_native_hid_open_bt)) }
                    OutlinedButton(onClick = {
                        val grantedNow = hasBtConnectPermission()
                        hasBtPermission = grantedNow
                        if (!grantedNow) {
                            btPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
                        } else {
                            hosts = viewModel.bondedHidHosts()
                        }
                    }) {
                        Text(stringResource(R.string.settings_native_hid_refresh_hosts))
                    }
                }
                hosts.forEach { host ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = host.name,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedButton(onClick = { viewModel.connectHidHost(host.address) }) {
                            Text(stringResource(R.string.settings_native_hid_connect))
                        }
                    }
                }
                if (status.state == NativeHidMouseState.CONNECTED) {
                    // Honest wording per the POC doc: CONNECTED only means the HID
                    // channel is up — the native cursor itself is hardware-unverified.
                    Text(
                        text = stringResource(R.string.settings_native_hid_connected_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    OutlinedButton(onClick = { viewModel.disconnectHidHost() }) {
                        Text(stringResource(R.string.settings_native_hid_disconnect))
                    }
                }
            }
        }
    }
}
