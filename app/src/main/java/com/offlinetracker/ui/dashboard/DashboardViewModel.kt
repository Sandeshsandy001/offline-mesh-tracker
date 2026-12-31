package com.offlinetracker.ui.dashboard

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.offlinetracker.data.local.FamilyDeviceEntity
import com.offlinetracker.data.local.OfflineMeshDatabase
import com.offlinetracker.protocol.DeviceIdGenerator
import com.offlinetracker.protocol.MeshProtocolParser
import com.offlinetracker.protocol.PhoneNumberNormalizer
import com.offlinetracker.protocol.QrPairingData
import com.offlinetracker.protocol.SmsSender
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class DashboardViewModel(private val database: OfflineMeshDatabase) : ViewModel() {

    private val _locatingDevices = MutableStateFlow<Set<String>>(emptySet())
    private val _pendingPingBaselineLogId = ConcurrentHashMap<String, Long>()
    private val _timeoutJobs = ConcurrentHashMap<String, Job>()

    private val _statusMessages = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val statusMessages: SharedFlow<String> = _statusMessages.asSharedFlow()

    val allEntities: StateFlow<List<FamilyDeviceEntity>> = database.familyDeviceDao().observeAll()
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val familyMembers: StateFlow<List<FamilyMemberUiModel>> = combine(
        database.familyDeviceDao().observeAll(),
        database.locationLogDao().observeAllLogs(),
        _locatingDevices
    ) { devices, logs, locatingSet ->
        devices.map { device ->
            val latestLog = logs.firstOrNull { it.deviceId == device.deviceId }
            FamilyMemberUiModel(
                deviceId = device.deviceId,
                displayName = device.displayName,
                phoneNumber = device.phoneNumber,
                isLocalDevice = device.isLocalDevice,
                lastLatitude = latestLog?.latitude,
                lastLongitude = latestLog?.longitude,
                accuracyMeters = latestLog?.accuracyMeters,
                batteryPercent = latestLog?.batteryPercent,
                lastSeenTimestamp = latestLog?.timestamp,
                isLocating = locatingSet.contains(device.deviceId)
            )
        }
    }.flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val localDevice: StateFlow<FamilyDeviceEntity?> = database.familyDeviceDao().observeAll()
        .map { list -> list.find { it.isLocalDevice } }
        .flowOn(Dispatchers.IO)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    private val _familyId = MutableStateFlow("FAM_01")
    val familyId: StateFlow<String> = _familyId.asStateFlow()

    private val _authKey = MutableStateFlow("SECRET_KEY_123")
    val authKey: StateFlow<String> = _authKey.asStateFlow()

    init {
        viewModelScope.launch(Dispatchers.IO) {
            database.appConfigDao().get("FAMILY_GROUP_ID")?.let { _familyId.value = it }
            database.appConfigDao().get("AUTH_KEY")?.let { _authKey.value = it }
        }

        // Auto-dismiss spinner as soon as a NEW location log row arrives for a pending device
        // (works even for cached/older GPS timestamps or clock skew!).
        viewModelScope.launch(Dispatchers.IO) {
            database.locationLogDao().observeAllLogs().collect { logs ->
                val pending = _pendingPingBaselineLogId.entries.toList()
                for ((deviceId, baselineId) in pending) {
                    val newestForDevice = logs.firstOrNull { it.deviceId == deviceId }
                    if (newestForDevice != null && newestForDevice.id > baselineId) {
                        _pendingPingBaselineLogId.remove(deviceId)
                        _timeoutJobs.remove(deviceId)?.cancel()
                        _locatingDevices.update { it - deviceId }

                        val isLocationOff = newestForDevice.latitude == 0.0 && newestForDevice.longitude == 0.0
                        if (isLocationOff) {
                            _statusMessages.tryEmit("$deviceId replied (Battery: ${newestForDevice.batteryPercent}%), but Location is OFF.")
                        } else {
                            _statusMessages.tryEmit("Location received from $deviceId!")
                        }
                    }
                }
            }
        }
    }

    fun sendLocationPing(context: Context, target: FamilyMemberUiModel) {
        viewModelScope.launch(Dispatchers.IO) {
            val famId = database.appConfigDao().get("FAMILY_GROUP_ID") ?: _familyId.value
            val key = database.appConfigDao().get("AUTH_KEY") ?: _authKey.value
            val localDev = database.familyDeviceDao().getLocalDevice()
            if (localDev == null) {
                _statusMessages.tryEmit("This phone is not configured yet. Please check Settings.")
                return@launch
            }

            if (SmsSender.sanitizePhoneNumber(target.phoneNumber).isBlank()) {
                _statusMessages.tryEmit("Invalid phone number for ${target.displayName}.")
                return@launch
            }

            val payload = MeshProtocolParser.buildRequest(
                familyId = famId,
                from = localDev.deviceId,
                to = target.deviceId,
                auth = key
            )

            // Record baseline log ID BEFORE sending so any newly arrived response dismisses the spinner
            val currentLatestId = database.locationLogDao().getLatestLocation(target.deviceId)?.id ?: 0L
            _pendingPingBaselineLogId[target.deviceId] = currentLatestId
            _timeoutJobs.remove(target.deviceId)?.cancel()
            _locatingDevices.update { it + target.deviceId }

            val success = SmsSender.sendSms(
                context = context,
                destinationPhone = target.phoneNumber,
                message = payload
            )

            if (!success) {
                _pendingPingBaselineLogId.remove(target.deviceId)
                _locatingDevices.update { it - target.deviceId }
                _statusMessages.tryEmit("Failed to send SMS to ${target.displayName}. Check signal, SIM, or SMS permission.")
                return@launch
            }

            _statusMessages.tryEmit("Locate SMS sent to ${target.displayName}. Waiting for reply…")

            // Allow up to 65 seconds for remote SMS delivery + cold GPS fix + reply SMS
            val job = launch {
                delay(65000L)
                if (_pendingPingBaselineLogId.remove(target.deviceId) != null) {
                    _locatingDevices.update { it - target.deviceId }
                    _statusMessages.tryEmit("No reply from ${target.displayName} yet. Device may have weak signal, dead battery, or be restricted.")
                }
            }
            _timeoutJobs[target.deviceId] = job
        }
    }

    fun addFamilyDevice(id: String, name: String, phone: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val cleanPhone = SmsSender.sanitizePhoneNumber(phone)
            if (cleanPhone.isBlank()) {
                _statusMessages.tryEmit("Invalid phone number. Device was not saved.")
                return@launch
            }

            val allDevices = database.familyDeviceDao().getAll()
            val localDev = allDevices.find { it.isLocalDevice }
            val existingIds = allDevices.map { it.deviceId }
            val cleanId = if (id.isBlank()) {
                DeviceIdGenerator.generateFromDisplayName(name, existingIds)
            } else {
                id.trim().uppercase(Locale.US)
            }

            if (localDev != null && cleanId.equals(localDev.deviceId, ignoreCase = true)) {
                _statusMessages.tryEmit("Cannot overwrite this phone's Device ID ('$cleanId').")
                return@launch
            }

            database.familyDeviceDao().insertOrUpdate(
                FamilyDeviceEntity(
                    deviceId = cleanId,
                    displayName = name.trim().ifBlank { cleanId },
                    phoneNumber = cleanPhone,
                    isLocalDevice = false
                )
            )
            _statusMessages.tryEmit("Saved ${name.trim().ifBlank { cleanId }} ($cleanId).")
        }
    }

    fun addScannedDevice(qrData: QrPairingData) {
        viewModelScope.launch(Dispatchers.IO) {
            val cleanPhone = SmsSender.sanitizePhoneNumber(qrData.phoneNumber)
            if (cleanPhone.isBlank()) {
                _statusMessages.tryEmit("Scanned QR has an invalid phone number.")
                return@launch
            }

            val allDevices = database.familyDeviceDao().getAll()
            val localDev = allDevices.find { it.isLocalDevice }
            val existingIds = allDevices.map { it.deviceId }

            val rawDevId = qrData.deviceId.trim().uppercase(Locale.US)
            val safeId = if (rawDevId.equals(localDev?.deviceId, ignoreCase = true)) {
                DeviceIdGenerator.generateFromDisplayName(qrData.displayName, existingIds)
            } else {
                val existingPeer = allDevices.find { it.deviceId.equals(rawDevId, ignoreCase = true) }
                if (existingPeer != null && !PhoneNumberNormalizer.matches(existingPeer.phoneNumber, cleanPhone)) {
                    DeviceIdGenerator.generateFromDisplayName(qrData.displayName, existingIds)
                } else {
                    rawDevId
                }
            }

            database.familyDeviceDao().insertOrUpdate(
                FamilyDeviceEntity(
                    deviceId = safeId,
                    displayName = qrData.displayName.trim().ifBlank { safeId },
                    phoneNumber = cleanPhone,
                    isLocalDevice = false
                )
            )
            _statusMessages.tryEmit("Paired ${qrData.displayName.trim().ifBlank { safeId }} ($safeId).")
        }
    }

    fun deleteFamilyDevice(deviceId: String) {
        viewModelScope.launch(Dispatchers.IO) {
            val localDev = database.familyDeviceDao().getLocalDevice()
            if (localDev != null && localDev.deviceId.equals(deviceId, ignoreCase = true)) {
                _statusMessages.tryEmit("Cannot delete this phone from the mesh.")
                return@launch
            }
            _pendingPingBaselineLogId.remove(deviceId)
            _timeoutJobs.remove(deviceId)?.cancel()
            _locatingDevices.update { it - deviceId }
            database.locationLogDao().clearLogsForDevice(deviceId)
            database.familyDeviceDao().deleteById(deviceId)
        }
    }

    fun openInGoogleMaps(context: Context, member: FamilyMemberUiModel) {
        val lat = member.lastLatitude ?: return
        val lon = member.lastLongitude ?: return
        if (lat == 0.0 && lon == 0.0) return
        val label = Uri.encode("${member.displayName}'s Location")
        val uri = "geo:$lat,$lon?q=$lat,$lon($label)"
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).apply {
            setPackage("com.google.android.apps.maps")
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }

        if (intent.resolveActivity(context.packageManager) != null) {
            context.startActivity(intent)
        } else {
            val fallbackUri = "https://www.google.com/maps/search/?api=1&query=$lat,$lon"
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(fallbackUri)).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            })
        }
    }
}
