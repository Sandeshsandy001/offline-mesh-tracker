package com.offlinetracker.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.provider.Telephony
import android.telephony.SubscriptionManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.offlinetracker.data.local.FamilyDeviceEntity
import com.offlinetracker.data.local.LocationLogEntity
import com.offlinetracker.data.local.OfflineMeshDatabase
import com.offlinetracker.protocol.DeviceIdGenerator
import com.offlinetracker.protocol.MeshMessage
import com.offlinetracker.protocol.MeshProtocolParser
import com.offlinetracker.protocol.PhoneNumberNormalizer
import com.offlinetracker.protocol.SmsSender
import com.offlinetracker.service.LocationDispatcherService
import com.offlinetracker.service.LocationResolver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class SmsTriggerReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "SmsTriggerReceiver"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return

        val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)
        if (messages.isNullOrEmpty()) return

        // Reassemble multipart SMS PDUs grouped by originating sender address
        val reassembledMessages = MeshProtocolParser.reassembleParts(
            messages.map { it.originatingAddress to it.messageBody }
        )
        if (reassembledMessages.isEmpty()) return

        val subId = intent.getIntExtra(SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX, -1).let { id ->
            if (id != -1) id else intent.getIntExtra("subscription", -1)
        }

        val pendingResult = goAsync()
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val wakeLock = powerManager?.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "OMT:SmsTriggerReceiverWakeLock"
        )?.apply {
            setReferenceCounted(false)
            acquire(20000L) // 20s safety limit
        }

        val appContext = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val db = OfflineMeshDatabase.get(appContext)
                val expectedFamilyId = db.appConfigDao().get("FAMILY_GROUP_ID")
                val expectedAuthKey = db.appConfigDao().get("AUTH_KEY")
                val localDevice = db.familyDeviceDao().getLocalDevice()

                if (expectedFamilyId.isNullOrBlank() || expectedAuthKey.isNullOrBlank() || localDevice == null) {
                    Log.w(TAG, "Mesh node is not fully configured yet; ignoring incoming SMS.")
                    return@launch
                }

                for ((rawSender, body) in reassembledMessages) {
                    val parsed = MeshProtocolParser.parse(body) ?: continue
                    Log.d(TAG, "Parsed mesh packet: ${parsed.javaClass.simpleName} from $rawSender")

                    // Refresh device list for each message so earlier inserts are visible
                    val allDevices = db.familyDeviceDao().getAll()

                    when (parsed) {
                        is MeshMessage.Request -> {
                            if (!parsed.familyId.equals(expectedFamilyId, ignoreCase = true)) {
                                Log.w(TAG, "Family ID mismatch: expected $expectedFamilyId, got ${parsed.familyId}")
                                continue
                            }
                            if (!parsed.toDeviceId.equals(localDevice.deviceId, ignoreCase = true)) {
                                Log.d(TAG, "Target device ID mismatch: expected ${localDevice.deviceId}, got ${parsed.toDeviceId}")
                                continue
                            }
                            if (parsed.authKey != expectedAuthKey) {
                                Log.w(TAG, "Authentication key mismatch from $rawSender")
                                continue
                            }

                            // Auto-register or update peer device phone number if missing
                            autoRegisterPeerIfNeeded(db, allDevices, localDevice.deviceId, parsed.fromDeviceId, rawSender)

                            // Primary path: launch Foreground Service (type="location") so cold GPS fixes
                            // have up to 25-30s even while screen is locked, without hitting BroadcastReceiver 10s ANR limit.
                            val serviceStarted = tryStartLocationService(
                                context = appContext,
                                replyPhone = rawSender,
                                requesterDevId = parsed.fromDeviceId,
                                localDevId = localDevice.deviceId,
                                familyId = expectedFamilyId,
                                subId = subId
                            )

                            // Fallback path: if Android blocks starting the FGS from background,
                            // resolve location inline with a fast timeout inside goAsync() so the request is never silently dropped.
                            if (!serviceStarted) {
                                Log.w(TAG, "Falling back to inline location resolution for ${parsed.fromDeviceId}")
                                val locationResult = LocationResolver.resolveLocation(
                                    context = appContext,
                                    db = db,
                                    localDeviceId = localDevice.deviceId,
                                    timeoutMs = 7500L
                                )

                                val responsePayload = MeshProtocolParser.buildResponse(
                                    familyId = expectedFamilyId,
                                    from = localDevice.deviceId,
                                    to = parsed.fromDeviceId,
                                    lat = locationResult.latitude,
                                    lon = locationResult.longitude,
                                    acc = locationResult.accuracy,
                                    bat = locationResult.batteryPercent,
                                    ts = locationResult.timestamp
                                )

                                val sent = SmsSender.sendSms(
                                    context = appContext,
                                    destinationPhone = rawSender,
                                    message = responsePayload,
                                    subId = subId
                                )
                                if (!sent) {
                                    Log.e(TAG, "Inline fallback failed to send SMS response to $rawSender")
                                }
                            }
                        }

                        is MeshMessage.Response -> {
                            if (!parsed.familyId.equals(expectedFamilyId, ignoreCase = true)) continue
                            if (!parsed.toDeviceId.equals(localDevice.deviceId, ignoreCase = true)) continue

                            db.locationLogDao().insertLog(
                                LocationLogEntity(
                                    deviceId = parsed.fromDeviceId,
                                    latitude = parsed.latitude,
                                    longitude = parsed.longitude,
                                    accuracyMeters = parsed.accuracy,
                                    batteryPercent = parsed.battery,
                                    timestamp = parsed.timestamp
                                )
                            )
                            Log.d(TAG, "Persisted location response for ${parsed.fromDeviceId}")

                            autoRegisterPeerIfNeeded(db, allDevices, localDevice.deviceId, parsed.fromDeviceId, rawSender)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error handling SMS in SmsTriggerReceiver", e)
            } finally {
                try {
                    if (wakeLock?.isHeld == true) {
                        wakeLock.release()
                    }
                } catch (_: Exception) {}
                pendingResult.finish()
            }
        }
    }

    private suspend fun autoRegisterPeerIfNeeded(
        db: OfflineMeshDatabase,
        allDevices: List<FamilyDeviceEntity>,
        localDeviceId: String,
        peerDeviceId: String,
        rawSender: String
    ) {
        val existing = allDevices.find {
            it.deviceId.equals(peerDeviceId, ignoreCase = true) ||
                PhoneNumberNormalizer.matches(it.phoneNumber, rawSender)
        }
        if (existing == null) {
            val safeId = if (peerDeviceId.equals(localDeviceId, ignoreCase = true)) {
                DeviceIdGenerator.resolveConflict(peerDeviceId, allDevices.map { it.deviceId })
            } else {
                peerDeviceId
            }
            db.familyDeviceDao().insertOrUpdate(
                FamilyDeviceEntity(
                    deviceId = safeId,
                    displayName = "Device $safeId",
                    phoneNumber = SmsSender.sanitizePhoneNumber(rawSender).ifBlank { rawSender },
                    isLocalDevice = false
                )
            )
            Log.d(TAG, "Auto-discovered new family device: $safeId ($rawSender)")
        } else if (!existing.isLocalDevice && existing.phoneNumber.isBlank()) {
            db.familyDeviceDao().insertOrUpdate(
                existing.copy(phoneNumber = SmsSender.sanitizePhoneNumber(rawSender).ifBlank { rawSender })
            )
        }
    }

    private fun tryStartLocationService(
        context: Context,
        replyPhone: String,
        requesterDevId: String,
        localDevId: String,
        familyId: String,
        subId: Int
    ): Boolean {
        return try {
            val serviceIntent = Intent(context, LocationDispatcherService::class.java).apply {
                putExtra(LocationDispatcherService.EXTRA_REPLY_PHONE, replyPhone)
                putExtra(LocationDispatcherService.EXTRA_REQ_DEV_ID, requesterDevId)
                putExtra(LocationDispatcherService.EXTRA_LOCAL_DEV_ID, localDevId)
                putExtra(LocationDispatcherService.EXTRA_FAMILY_ID, familyId)
                putExtra(LocationDispatcherService.EXTRA_SUB_ID, subId)
            }
            ContextCompat.startForegroundService(context, serviceIntent)
            true
        } catch (e: Exception) {
            Log.w(TAG, "Could not start LocationDispatcherService: ${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }
}
