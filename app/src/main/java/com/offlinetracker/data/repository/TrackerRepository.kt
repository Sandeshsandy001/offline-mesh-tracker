package com.offlinetracker.data.repository

import androidx.room.withTransaction
import com.offlinetracker.data.local.AppConfigEntity
import com.offlinetracker.data.local.FamilyDeviceEntity
import com.offlinetracker.data.local.LocationLogEntity
import com.offlinetracker.data.local.OfflineMeshDatabase
import com.offlinetracker.protocol.SmsSender
import kotlinx.coroutines.flow.Flow
import java.util.Locale

class TrackerRepository(private val database: OfflineMeshDatabase) {

    companion object {
        const val KEY_FAMILY_GROUP_ID = "FAMILY_GROUP_ID"
        const val KEY_AUTH_KEY = "AUTH_KEY"
        const val KEY_INITIAL_SETUP_DONE = "INITIAL_SETUP_DONE"
    }

    val familyDevices: Flow<List<FamilyDeviceEntity>> =
        database.familyDeviceDao().observeAll()

    suspend fun getLocalDevice(): FamilyDeviceEntity? =
        database.familyDeviceDao().getLocalDevice()

    suspend fun getAllDevices(): List<FamilyDeviceEntity> =
        database.familyDeviceDao().getAll()

    suspend fun insertOrUpdateDevice(device: FamilyDeviceEntity) =
        database.familyDeviceDao().insertOrUpdate(device)

    suspend fun deleteDevice(device: FamilyDeviceEntity) =
        database.familyDeviceDao().delete(device)

    suspend fun deleteDeviceById(deviceId: String) =
        database.familyDeviceDao().deleteById(deviceId)

    suspend fun getLatestLocation(deviceId: String): LocationLogEntity? =
        database.locationLogDao().getLatestLocation(deviceId)

    fun observeLogsForDevice(deviceId: String): Flow<List<LocationLogEntity>> =
        database.locationLogDao().observeLogsForDevice(deviceId)

    suspend fun insertLocationLog(log: LocationLogEntity) =
        database.locationLogDao().insertLog(log)

    suspend fun getConfig(key: String): String? =
        database.appConfigDao().get(key)

    suspend fun setConfig(key: String, value: String) =
        database.appConfigDao().set(AppConfigEntity(configKey = key, configValue = value))

    suspend fun isSetupCompleted(): Boolean =
        database.appConfigDao().get(KEY_INITIAL_SETUP_DONE) == "true"

    suspend fun completeSetup(
        groupId: String,
        authKey: String,
        localDeviceId: String,
        localDisplayName: String,
        localPhoneNumber: String
    ) {
        val cleanGroupId = groupId.trim().uppercase(Locale.US)
        val cleanAuthKey = authKey.trim()
        val cleanLocalId = localDeviceId.trim().uppercase(Locale.US)
        val cleanName = localDisplayName.trim()
        val cleanPhone = SmsSender.sanitizePhoneNumber(localPhoneNumber)

        database.withTransaction {
            val oldLocal = getLocalDevice()
            if (oldLocal != null && oldLocal.deviceId != cleanLocalId) {
                deleteDeviceById(oldLocal.deviceId)
            }

            val localDevice = FamilyDeviceEntity(
                deviceId = cleanLocalId,
                displayName = cleanName,
                phoneNumber = cleanPhone,
                isLocalDevice = true
            )
            insertOrUpdateDevice(localDevice)

            setConfig(KEY_FAMILY_GROUP_ID, cleanGroupId)
            setConfig(KEY_AUTH_KEY, cleanAuthKey)
            // Mark setup complete last so partial failures never leave app in an unconfigured "done" state
            setConfig(KEY_INITIAL_SETUP_DONE, "true")
        }
    }
}
