package com.aircontrol

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.lifecycleScope
import com.aircontrol.data.model.UserPreferences
import com.aircontrol.data.repository.SettingsRepository
import com.aircontrol.permissions.PermissionsManager
import com.aircontrol.service.CameraServiceManager
import com.aircontrol.ui.navigation.AirControlNavHost
import com.aircontrol.ui.navigation.AirControlRoute
import com.aircontrol.ui.theme.AirControlTheme
import dagger.hilt.android.AndroidEntryPoint
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject
    lateinit var settingsRepository: SettingsRepository

    @Inject
    lateinit var permissionsManager: PermissionsManager

    @Inject
    lateinit var cameraServiceManager: CameraServiceManager

    private var startDestinationOverride by mutableStateOf<String?>(null)
    private var startTrackingOnResume = false
    private var resumeJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        val splashScreen = installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        applyIntent(intent)

        val keepSplash = mutableStateOf(true)
        splashScreen.setKeepOnScreenCondition { keepSplash.value }

        lifecycleScope.launch {
            delay(SPLASH_MAX_WAIT_MS)
            keepSplash.value = false
        }

        setContent {
            AirControlContent(
                onPreferencesLoaded = { keepSplash.value = false },
                startDestinationOverride = startDestinationOverride,
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyIntent(intent)
    }

    private fun applyIntent(intent: Intent?) {
        when (intent?.action) {
            ACTION_OPEN_SETTINGS -> startDestinationOverride = AirControlRoute.Settings.route
            ACTION_RESUME_TRACKING -> {
                startDestinationOverride = AirControlRoute.Home.route
                startTrackingOnResume = true
            }
            Intent.ACTION_MAIN, null -> Unit
            else -> Timber.w("Ignoring unexpected intent action: %s", intent.action)
        }
    }

    override fun onStart() {
        super.onStart()
        val count = startedCount.incrementAndGet()
        if (count > 0) {
            isVisible = true
            com.aircontrol.accessibility.MainActivity.processInForeground = true
        }
    }

    override fun onStop() {
        val remaining = startedCount.decrementAndGet().coerceAtLeast(0)
        if (remaining == 0) {
            startedCount.set(0)
            isVisible = false
            com.aircontrol.accessibility.MainActivity.processInForeground = false
        }
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        val explicitResume = startTrackingOnResume
        startTrackingOnResume = false

        resumeJob?.cancel()
        // Camera permission is while-in-use on Android 14+. Start the camera FGS
        // from this visible activity rather than relying only on a background
        // AccessibilityService callback, which Samsung and other OEMs may reject.
        resumeJob = lifecycleScope.launch {
            permissionsManager.refreshAllPermissions()
            val ready = withTimeoutOrNull(2_500L) {
                permissionsManager.permissionStates.first { it.allGranted }
            }
            val prefs = runCatching { settingsRepository.userPreferences.first() }.getOrNull() ?: return@launch
            if (ready != null && (prefs.gesturesEnabled || explicitResume) &&
                !com.aircontrol.ui.Suppression.isSuppressed() &&
                cameraServiceManager.autoReviveEnabled &&
                !cameraServiceManager.isTracking()) {
                cameraServiceManager.startTracking()
            }
        }
    }

    override fun onPause() {
        resumeJob?.cancel()
        resumeJob = null
        super.onPause()
    }

    override fun onDestroy() {
        resumeJob?.cancel()
        resumeJob = null
        super.onDestroy()
    }

    @Composable
    private fun AirControlContent(
        onPreferencesLoaded: () -> Unit,
        startDestinationOverride: String?,
    ) {
        var retryKey by remember { mutableIntStateOf(0) }
        var loadedPrefs by remember { mutableStateOf<UserPreferences?>(null) }
        var loadError by remember { mutableStateOf<String?>(null) }
        var latchedStartRoute by rememberSaveable { mutableStateOf<String?>(null) }

        LaunchedEffect(retryKey) {
            loadError = null
            try {
                settingsRepository.userPreferences
                    .catch { error ->
                        if (error is CancellationException) throw error
                        Timber.e(error, "Failed loading preferences in MainActivity")
                        loadError = error.localizedMessage ?: error.javaClass.simpleName
                        onPreferencesLoaded()
                    }
                    .collect { prefs ->
                        loadedPrefs = prefs
                        onPreferencesLoaded()
                    }
            } catch (e: CancellationException) {
                throw e
            }
        }

        LaunchedEffect(loadedPrefs, startDestinationOverride) {
            if (startDestinationOverride != null) {
                latchedStartRoute = startDestinationOverride
            } else if (latchedStartRoute == null && loadedPrefs != null) {
                latchedStartRoute = if (loadedPrefs!!.onboardingCompleted) {
                    AirControlRoute.Home.route
                } else {
                    AirControlRoute.Onboarding.route
                }
            }
        }

        AirControlTheme {
            val startDestination = latchedStartRoute
            when {
                startDestination != null -> {
                    Surface(
                        modifier = Modifier.fillMaxSize(),
                        color = MaterialTheme.colorScheme.background,
                    ) {
                        AirControlNavHost(startDestination = startDestination)
                    }
                }
                loadError != null -> {
                    ErrorStartupScreen(
                        onRetry = { retryKey++ },
                        onContinueWithDefaults = {
                            latchedStartRoute = startDestinationOverride ?: AirControlRoute.Onboarding.route
                        },
                    )
                }
                else -> LoadingScreen()
            }
        }
    }

    companion object {
        const val ACTION_OPEN_SETTINGS = "com.aircontrol.action.OPEN_SETTINGS"
        const val ACTION_RESUME_TRACKING = "com.aircontrol.action.RESUME_TRACKING"
        private val startedCount = AtomicInteger(0)
        @Volatile
        var isVisible: Boolean = false
            private set

        private const val SPLASH_MAX_WAIT_MS = 1500L
    }
}

@Composable
private fun ErrorStartupScreen(
    onRetry: () -> Unit,
    onContinueWithDefaults: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = stringResource(R.string.app_name),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.error_loading_settings),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(modifier = Modifier.height(16.dp))
            Button(onClick = onRetry) {
                Text(text = stringResource(R.string.action_retry))
            }
            Spacer(modifier = Modifier.height(8.dp))
            Button(onClick = onContinueWithDefaults) {
                Text(text = stringResource(R.string.action_continue))
            }
        }
    }
}

@Composable
private fun LoadingScreen() {
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                modifier = Modifier.size(96.dp),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(
                    color = MaterialTheme.colorScheme.primary,
                    strokeWidth = 3.dp,
                    modifier = Modifier.size(96.dp),
                )
            }
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = stringResource(R.string.app_name),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.loading),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
