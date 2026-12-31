package com.offlinetracker.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.offlinetracker.data.local.OfflineMeshDatabase
import com.offlinetracker.protocol.MeshProtocolParser
import com.offlinetracker.protocol.SmsSender
import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicInteger

class LocationDispatcherService : Service() {

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val activeRequests = AtomicInteger(0)
    private var wakeLock: PowerManager.WakeLock? = null

    companion object {
        private const val TAG = "LocationDispatcherSvc"
        const val CHANNEL_ID = "offline_tracker_location_channel"
        const val NOTIFICATION_ID = 2001
        const val EXTRA_REPLY_PHONE = "EXTRA_REPLY_PHONE"
        const val EXTRA_REQ_DEV_ID = "EXTRA_REQ_DEV_ID"
        const val EXTRA_LOCAL_DEV_ID = "EXTRA_LOCAL_DEV_ID"
        const val EXTRA_FAMILY_ID = "EXTRA_FAMILY_ID"
        const val EXTRA_SUB_ID = "EXTRA_SUB_ID"
    }

    override fun onCreate() {
        super.onCreate()
        acquireWakeLock()
        createNotificationChannel()
        startForegroundSafely()
    }

    private fun startForegroundSafely() {
        val notification = buildSilentNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            Log.w(TAG, "startForeground(location) failed, trying without type: ${e.message}")
            try {
                startForeground(NOTIFICATION_ID, notification)
            } catch (fallbackError: Exception) {
                Log.e(TAG, "startForeground fallback failed: ${fallbackError.message}")
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            if (activeRequests.get() == 0) {
                cleanupAndStop(startId)
            }
            return START_NOT_STICKY
        }

        val replyPhone = intent.getStringExtra(EXTRA_REPLY_PHONE)
        val requesterDevId = intent.getStringExtra(EXTRA_REQ_DEV_ID)
        val localDevId = intent.getStringExtra(EXTRA_LOCAL_DEV_ID)
        val familyId = intent.getStringExtra(EXTRA_FAMILY_ID)
        val subId = intent.getIntExtra(EXTRA_SUB_ID, -1)

        if (replyPhone.isNullOrBlank() || requesterDevId.isNullOrBlank() ||
            localDevId.isNullOrBlank() || familyId.isNullOrBlank()
        ) {
            if (activeRequests.get() == 0) {
                cleanupAndStop(startId)
            }
            return START_NOT_STICKY
        }

        // Refresh WakeLock deadline for concurrent or queued pings
        acquireWakeLock()
        activeRequests.incrementAndGet()

        serviceScope.launch {
            try {
                val db = OfflineMeshDatabase.get(applicationContext)
                // Generous timeout (25s) so a locked/unattended phone far away or indoors
                // can acquire a fresh GPS or balanced network/Wi-Fi fix.
                val locationResult = LocationResolver.resolveLocation(
                    context = applicationContext,
                    db = db,
                    localDeviceId = localDevId,
                    timeoutMs = 25000L
                )

                val responsePayload = MeshProtocolParser.buildResponse(
                    familyId = familyId,
                    from = localDevId,
                    to = requesterDevId,
                    lat = locationResult.latitude,
                    lon = locationResult.longitude,
                    acc = locationResult.accuracy,
                    bat = locationResult.batteryPercent,
                    ts = locationResult.timestamp
                )

                val sent = SmsSender.sendSms(
                    context = applicationContext,
                    destinationPhone = replyPhone,
                    message = responsePayload,
                    subId = subId
                )
                if (!sent) {
                    Log.e(TAG, "Failed to send SMS location response to $replyPhone")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error processing location request for $requesterDevId", e)
            } finally {
                if (activeRequests.decrementAndGet() <= 0) {
                    activeRequests.set(0)
                    cleanupAndStop(startId)
                }
            }
        }

        return START_NOT_STICKY
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock == null) {
                val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
                wakeLock = powerManager.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "OMT:LocationExecutionWakeLock"
                ).apply {
                    setReferenceCounted(false)
                }
            }
            wakeLock?.acquire(60000L) // Hard fail-safe 60s limit
        } catch (e: Exception) {
            Log.w(TAG, "Failed to acquire WakeLock: ${e.message}")
        }
    }

    private fun cleanupAndStop(startId: Int) {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        }
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        stopSelf(startId)
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        }
        serviceScope.cancel()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Mesh Location Responder",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Handles incoming offline family ping verification"
            setShowBadge(false)
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(channel)
    }

    private fun buildSilentNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Processing Location Request")
            .setContentText("Responding to authorized family mesh query")
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .build()
    }
}
