package com.offlinetracker.service

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.Location
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import com.google.android.gms.tasks.Task
import com.offlinetracker.data.local.OfflineMeshDatabase
import kotlinx.coroutines.*
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class ResolvedLocationResult(
    val latitude: Double,
    val longitude: Double,
    val accuracy: Float,
    val batteryPercent: Int,
    val timestamp: Long,
    val isFreshGps: Boolean
)

suspend fun <T> Task<T>.awaitTask(): T = suspendCancellableCoroutine { continuation ->
    addOnSuccessListener { result ->
        if (continuation.isActive) {
            continuation.resume(result)
        }
    }
    addOnFailureListener { exception ->
        if (continuation.isActive) {
            continuation.resumeWithException(exception)
        }
    }
    addOnCanceledListener {
        if (continuation.isActive) {
            continuation.cancel()
        }
    }
}

object LocationResolver {
    private const val TAG = "LocationResolver"

    fun isLocationEnabled(context: Context): Boolean {
        val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            locationManager.isLocationEnabled
        } else {
            try {
                locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
                    locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
            } catch (_: Exception) {
                false
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun tryFusedCurrentLocation(
        fusedClient: FusedLocationProviderClient,
        priority: Int,
        timeoutMs: Long
    ): Location? {
        val cts = CancellationTokenSource()
        return try {
            withTimeoutOrNull(timeoutMs) {
                try {
                    fusedClient.getCurrentLocation(priority, cts.token).awaitTask()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    Log.w(TAG, "Fused getCurrentLocation(priority=$priority) failed: ${e.message}")
                    null
                }
            }
        } finally {
            cts.cancel()
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun tryNativeCurrentLocation(
        context: Context,
        locationManager: LocationManager,
        provider: String,
        timeoutMs: Long
    ): Location? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return try {
            if (!locationManager.isProviderEnabled(provider)) return null
            val cancelSignal = android.os.CancellationSignal()
            try {
                withTimeoutOrNull(timeoutMs) {
                    suspendCancellableCoroutine { cont ->
                        cont.invokeOnCancellation { cancelSignal.cancel() }
                        try {
                            locationManager.getCurrentLocation(
                                provider,
                                cancelSignal,
                                ContextCompat.getMainExecutor(context)
                            ) { location ->
                                if (cont.isActive) {
                                    cont.resume(location)
                                }
                            }
                        } catch (e: Exception) {
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                }
            } finally {
                cancelSignal.cancel()
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Log.w(TAG, "Native getCurrentLocation($provider) failed: ${e.message}")
            null
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun resolveLocation(
        context: Context,
        db: OfflineMeshDatabase,
        localDeviceId: String,
        timeoutMs: Long = 20000L
    ): ResolvedLocationResult = withContext(Dispatchers.IO) {
        val battery = getBatteryPercentage(context)
        val locationEnabled = isLocationEnabled(context)
        val fusedClient: FusedLocationProviderClient? = try {
            LocationServices.getFusedLocationProviderClient(context)
        } catch (e: Exception) {
            Log.w(TAG, "Play Services LocationClient unavailable: ${e.message}")
            null
        }
        val locationManager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager

        var bestLocation: Location? = null
        var isFresh = false

        if (locationEnabled) {
            // 1. Fresh high-accuracy GPS fix (gets 65% of budget, leaving time for balanced fallback)
            if (fusedClient != null) {
                val highAccBudget = (timeoutMs * 0.65).toLong().coerceAtLeast(4000L)
                val freshHigh = tryFusedCurrentLocation(
                    fusedClient,
                    Priority.PRIORITY_HIGH_ACCURACY,
                    highAccBudget
                )
                if (freshHigh != null) {
                    bestLocation = freshHigh
                    isFresh = true
                    Log.d(TAG, "Obtained fresh high-accuracy GPS fix")
                }

                // 2. Indoor / weak-satellite fallback: Balanced power (Wi-Fi / cell towers)
                if (bestLocation == null) {
                    val balancedBudget = (timeoutMs - highAccBudget).coerceAtLeast(3000L)
                    val freshBalanced = tryFusedCurrentLocation(
                        fusedClient,
                        Priority.PRIORITY_BALANCED_POWER_ACCURACY,
                        balancedBudget
                    )
                    if (freshBalanced != null) {
                        bestLocation = freshBalanced
                        isFresh = true
                        Log.d(TAG, "Obtained fresh balanced/network location fix")
                    }
                }
            }

            // 3. Native Android LocationManager active request (helps on devices without Play Services)
            if (bestLocation == null && locationManager != null) {
                val nativeBudget = minOf(timeoutMs, 6000L)
                val nativeLoc = tryNativeCurrentLocation(
                    context,
                    locationManager,
                    LocationManager.NETWORK_PROVIDER,
                    nativeBudget
                ) ?: tryNativeCurrentLocation(
                    context,
                    locationManager,
                    LocationManager.GPS_PROVIDER,
                    nativeBudget
                )
                if (nativeLoc != null) {
                    bestLocation = nativeLoc
                    isFresh = true
                    Log.d(TAG, "Obtained fresh native LocationManager fix")
                }
            }
        } else {
            Log.w(TAG, "Master Location toggle is OFF; skipping active fix and checking caches")
        }

        // 4. Fallback: Google Play Services cached last location
        if (bestLocation == null && fusedClient != null) {
            try {
                val cached = withTimeoutOrNull(3000L) {
                    fusedClient.lastLocation.awaitTask()
                }
                if (cached != null) {
                    bestLocation = cached
                    Log.d(TAG, "Using Play Services cached location")
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Log.w(TAG, "Fused lastLocation failed: ${e.message}")
            }
        }

        // 5. Fallback: Native Android LocationManager cached last known location (GPS, Network, Passive)
        if (bestLocation == null && locationManager != null) {
            val providers = listOf(
                LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER,
                LocationManager.PASSIVE_PROVIDER
            )
            for (provider in providers) {
                try {
                    val loc = locationManager.getLastKnownLocation(provider)
                    if (loc != null && (bestLocation == null || loc.time > bestLocation.time)) {
                        bestLocation = loc
                        Log.d(TAG, "Using LocationManager ($provider) cached location")
                    }
                } catch (e: SecurityException) {
                    Log.w(TAG, "No permission for provider $provider")
                } catch (e: Exception) {
                    Log.w(TAG, "Error querying provider $provider", e)
                }
            }
        }

        // 6. Persist valid fix locally as future fallback, or check Room DB for last valid position
        if (bestLocation != null) {
            ResolvedLocationResult(
                latitude = bestLocation.latitude,
                longitude = bestLocation.longitude,
                accuracy = bestLocation.accuracy,
                batteryPercent = battery,
                timestamp = if (isFresh) System.currentTimeMillis() else bestLocation.time,
                isFreshGps = isFresh
            )
        } else {
            val lastDbLog = try {
                db.locationLogDao().getLatestLocation(localDeviceId)?.takeIf {
                    !(it.latitude == 0.0 && it.longitude == 0.0)
                }
            } catch (_: Exception) {
                null
            }

            if (lastDbLog != null) {
                Log.d(TAG, "Using DB fallback location")
                ResolvedLocationResult(
                    latitude = lastDbLog.latitude,
                    longitude = lastDbLog.longitude,
                    accuracy = lastDbLog.accuracyMeters + 50f,
                    batteryPercent = battery,
                    timestamp = lastDbLog.timestamp,
                    isFreshGps = false
                )
            } else {
                Log.w(TAG, "No GPS or cached location available anywhere on device")
                ResolvedLocationResult(
                    latitude = 0.0,
                    longitude = 0.0,
                    accuracy = 999f,
                    batteryPercent = battery,
                    timestamp = System.currentTimeMillis(),
                    isFreshGps = false
                )
            }
        }
    }

    fun getBatteryPercentage(context: Context): Int {
        return try {
            val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            if (level >= 0 && scale > 0) {
                ((level / scale.toFloat()) * 100).toInt()
            } else {
                val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
                bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 } ?: -1
            }
        } catch (_: Exception) {
            -1
        }
    }
}
