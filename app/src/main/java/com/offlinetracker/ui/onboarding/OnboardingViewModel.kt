package com.offlinetracker.ui.onboarding

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.offlinetracker.data.local.OfflineMeshDatabase
import com.offlinetracker.data.repository.TrackerRepository
import com.offlinetracker.protocol.DeviceIdGenerator
import com.offlinetracker.protocol.SmsSender
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

data class OnboardingUiState(
    val groupId: String = "FAM_01",
    val authKey: String = "SECRET_KEY_123",
    val localDeviceId: String = "",
    val localDisplayName: String = "My Device",
    val localPhoneNumber: String = "",
    val isCompleted: Boolean = false,
    val isLoading: Boolean = false,
    val errorMessage: String? = null
)

class OnboardingViewModel(private val database: OfflineMeshDatabase) : ViewModel() {

    private val repository = TrackerRepository(database)
    private val _uiState = MutableStateFlow(OnboardingUiState(localDeviceId = DeviceIdGenerator.generateRandomId()))
    val uiState: StateFlow<OnboardingUiState> = _uiState.asStateFlow()
    private var isDeviceIdManuallyEdited = false

    init {
        loadExistingSetup()
    }

    private fun loadExistingSetup() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val isDone = repository.isSetupCompleted()
                val savedGroupId = repository.getConfig(TrackerRepository.KEY_FAMILY_GROUP_ID)
                val savedAuthKey = repository.getConfig(TrackerRepository.KEY_AUTH_KEY)
                val localDev = repository.getLocalDevice()

                val initialDevId = localDev?.deviceId ?: DeviceIdGenerator.generateRandomId()
                if (localDev != null) {
                    isDeviceIdManuallyEdited = true
                }

                _uiState.update { current ->
                    current.copy(
                        isCompleted = isDone,
                        groupId = savedGroupId ?: current.groupId,
                        authKey = savedAuthKey ?: current.authKey,
                        localDeviceId = initialDevId,
                        localDisplayName = localDev?.displayName ?: current.localDisplayName,
                        localPhoneNumber = localDev?.phoneNumber ?: current.localPhoneNumber
                    )
                }
            } catch (e: Exception) {
                _uiState.update { current ->
                    current.copy(errorMessage = e.localizedMessage ?: "Failed to load saved configuration.")
                }
            }
        }
    }

    fun onGroupIdChange(value: String) {
        _uiState.update { it.copy(groupId = value, errorMessage = null) }
    }

    fun onAuthKeyChange(value: String) {
        _uiState.update { it.copy(authKey = value, errorMessage = null) }
    }

    fun onLocalDeviceIdChange(value: String) {
        isDeviceIdManuallyEdited = true
        _uiState.update { it.copy(localDeviceId = value, errorMessage = null) }
    }

    fun onLocalDisplayNameChange(value: String) {
        _uiState.update { current ->
            val nextDevId = if (!isDeviceIdManuallyEdited && value.isNotBlank()) {
                DeviceIdGenerator.generateFromDisplayName(value)
            } else {
                current.localDeviceId
            }
            current.copy(
                localDisplayName = value,
                localDeviceId = nextDevId,
                errorMessage = null
            )
        }
    }

    fun regenerateDeviceId() {
        val name = _uiState.value.localDisplayName
        val generated = if (name.isNotBlank()) {
            DeviceIdGenerator.generateFromDisplayName(name)
        } else {
            DeviceIdGenerator.generateRandomId()
        }
        isDeviceIdManuallyEdited = false
        _uiState.update { it.copy(localDeviceId = generated, errorMessage = null) }
    }

    fun onLocalPhoneNumberChange(value: String) {
        _uiState.update { it.copy(localPhoneNumber = value, errorMessage = null) }
    }

    fun saveConfiguration(onSuccess: () -> Unit) {
        val state = _uiState.value
        if (state.isLoading) return

        val trimmedGroup = state.groupId.trim()
        val trimmedAuth = state.authKey.trim()
        val trimmedDevId = state.localDeviceId.trim()
        val sanitizedPhone = SmsSender.sanitizePhoneNumber(state.localPhoneNumber)

        if (trimmedGroup.isBlank()) {
            _uiState.update { it.copy(errorMessage = "Family Group ID cannot be empty.") }
            return
        }
        if (trimmedGroup.contains('|') || trimmedGroup.contains(':')) {
            _uiState.update { it.copy(errorMessage = "Family Group ID cannot contain '|' or ':'.") }
            return
        }
        if (trimmedAuth.isBlank()) {
            _uiState.update { it.copy(errorMessage = "Secret Auth Key cannot be empty.") }
            return
        }
        if (trimmedAuth.contains('|')) {
            _uiState.update { it.copy(errorMessage = "Secret Auth Key cannot contain '|'.") }
            return
        }
        if (trimmedDevId.isBlank()) {
            _uiState.update { it.copy(errorMessage = "Device ID cannot be empty.") }
            return
        }
        if (trimmedDevId.contains('|') || trimmedDevId.contains(':')) {
            _uiState.update { it.copy(errorMessage = "Device ID cannot contain '|' or ':'.") }
            return
        }
        if (sanitizedPhone.isBlank()) {
            _uiState.update { it.copy(errorMessage = "Please enter a valid SIM phone number.") }
            return
        }

        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(isLoading = true, errorMessage = null) }
            try {
                val allDevices = repository.getAllDevices()
                val cleanLocalId = trimmedDevId.uppercase(Locale.US)
                val conflictingPeer = allDevices.find {
                    !it.isLocalDevice && it.deviceId.equals(cleanLocalId, ignoreCase = true)
                }
                if (conflictingPeer != null) {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            errorMessage = "Device ID '$cleanLocalId' is already used by '${conflictingPeer.displayName}' in your network. Please choose a unique ID."
                        )
                    }
                    return@launch
                }

                repository.completeSetup(
                    groupId = trimmedGroup,
                    authKey = trimmedAuth,
                    localDeviceId = cleanLocalId,
                    localDisplayName = state.localDisplayName.ifBlank { cleanLocalId },
                    localPhoneNumber = sanitizedPhone
                )
                _uiState.update { it.copy(isCompleted = true, isLoading = false) }
                withContext(Dispatchers.Main) {
                    onSuccess()
                }
            } catch (e: Exception) {
                _uiState.update {
                    it.copy(
                        isLoading = false,
                        errorMessage = e.localizedMessage ?: "Failed to save configuration."
                    )
                }
            }
        }
    }
}
