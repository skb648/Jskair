package com.aircontrol.ui.onboarding

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aircontrol.data.repository.SettingsRepository
import com.aircontrol.di.ApplicationScope
import com.aircontrol.permissions.PermissionsManager
import com.aircontrol.permissions.PermissionStates
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

@HiltViewModel
class OnboardingViewModel @Inject constructor(
    private val settingsRepository: SettingsRepository,
    val permissionsManager: PermissionsManager,
    private val savedStateHandle: SavedStateHandle,
    @ApplicationScope private val applicationScope: CoroutineScope,
) : ViewModel() {

    init {
        com.aircontrol.ui.Suppression.acquire()
    }

    override fun onCleared() {
        com.aircontrol.ui.Suppression.release()
        super.onCleared()
    }

    companion object {
        private const val KEY_CURRENT_STEP = "current_step"
    }

    val permissionStates: StateFlow<PermissionStates> = permissionsManager.permissionStates
    val reducedMotion: StateFlow<Boolean> = settingsRepository.userPreferences
        .map { it.reducedMotion }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = false,
        )
    val hapticFeedback: StateFlow<Boolean> = settingsRepository.userPreferences
        .map { it.hapticFeedback }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = true,
        )

    private val _currentStep = savedStateHandle.getStateFlow(KEY_CURRENT_STEP, 0)
    val currentStep: StateFlow<Int> = _currentStep

    fun setCurrentStep(step: Int) {
        Timber.d("Onboarding step changed to: %d", step)
        savedStateHandle[KEY_CURRENT_STEP] = step
    }

    fun updateCameraGranted(granted: Boolean) {
        permissionsManager.updateCameraGranted(granted)
    }

    fun refreshPermissions() {
        permissionsManager.refreshAllPermissions()
    }

    fun completeOnboarding() {
        applicationScope.launch {
            runCatching {
                settingsRepository.updateOnboardingCompleted(true)
                Timber.i("Onboarding completed")
            }.onFailure {
                Timber.e(it, "Failed to persist onboarding completion")
            }
        }
    }
}
