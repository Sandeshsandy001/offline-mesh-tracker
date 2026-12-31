package com.offlinetracker.protocol

import android.content.Context
import android.os.Build
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import android.util.Log

object SmsSender {
    private const val TAG = "SmsSender"

    /**
     * Sanitizes phone number by removing spaces, brackets, hyphens.
     * Preserves leading '+' for international format.
     * Returns empty string if no ASCII digits are present (rejects bare "+").
     */
    fun sanitizePhoneNumber(rawPhone: String?): String {
        if (rawPhone.isNullOrBlank()) return ""
        val trimmed = rawPhone.trim()
        val hasPlus = trimmed.startsWith("+")
        val digitsOnly = trimmed.filter { it in '0'..'9' }
        if (digitsOnly.isEmpty()) return ""
        return if (hasPlus) "+$digitsOnly" else digitsOnly
    }

    private fun getSmsManager(context: Context, subId: Int): SmsManager {
        val validSubId = try {
            subId != -1 && SubscriptionManager.isValidSubscriptionId(subId)
        } catch (_: Exception) {
            false
        }

        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val systemSmsManager = context.getSystemService(SmsManager::class.java)
            if (validSubId && systemSmsManager != null) {
                systemSmsManager.createForSubscriptionId(subId)
            } else {
                systemSmsManager ?: @Suppress("DEPRECATION") SmsManager.getDefault()
            }
        } else {
            @Suppress("DEPRECATION")
            if (validSubId) {
                SmsManager.getSmsManagerForSubscriptionId(subId)
            } else {
                SmsManager.getDefault()
            }
        }
    }

    private fun dispatchViaManager(
        smsManager: SmsManager,
        destinationPhone: String,
        message: String
    ) {
        // Always use divideMessage() instead of checking message.length > 160,
        // because GSM-7 extended chars like '|' consume 2 septets and Unicode uses UCS-2 (70-char limit).
        val parts = smsManager.divideMessage(message)
        if (parts != null && parts.size > 1) {
            smsManager.sendMultipartTextMessage(destinationPhone, null, parts, null, null)
        } else {
            smsManager.sendTextMessage(destinationPhone, null, message, null, null)
        }
    }

    /**
     * Dispatches an SMS message with support for specific subscription IDs,
     * Android 12+ (API 31+) SmsManager APIs, proper GSM-7/UCS-2 segmentation via divideMessage(),
     * and automatic fallback to the default SIM if a specific subId fails.
     */
    fun sendSms(
        context: Context,
        destinationPhone: String,
        message: String,
        subId: Int = -1
    ): Boolean {
        val cleanPhone = sanitizePhoneNumber(destinationPhone)
        if (cleanPhone.isBlank()) {
            Log.e(TAG, "Cannot send SMS: destination phone is blank or invalid")
            return false
        }
        if (message.isBlank()) {
            Log.e(TAG, "Cannot send SMS: message body is blank")
            return false
        }

        // First attempt: requested subscription (if valid)
        try {
            val smsManager = getSmsManager(context, subId)
            dispatchViaManager(smsManager, cleanPhone, message)
            Log.d(TAG, "Dispatched SMS to $cleanPhone (length: ${message.length}, subId: $subId)")
            return true
        } catch (e: Exception) {
            Log.w(TAG, "SMS send failed with subId=$subId to $cleanPhone: ${e.message}")
        }

        // Fallback attempt: default SIM if a specific subId was requested
        if (subId != -1) {
            return try {
                val defaultManager = getSmsManager(context, -1)
                dispatchViaManager(defaultManager, cleanPhone, message)
                Log.d(TAG, "Dispatched SMS via default SIM fallback to $cleanPhone (length: ${message.length})")
                true
            } catch (e: Exception) {
                Log.e(TAG, "Default SIM fallback also failed for $cleanPhone", e)
                false
            }
        }

        return false
    }
}
