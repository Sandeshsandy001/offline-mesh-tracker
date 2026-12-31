package com.offlinetracker.protocol

object PhoneNumberNormalizer {
    /**
     * Extracts only ASCII digits and matches the last 10 digits
     * to safely compare variations: "+977-98XXXXXXXX", "098XXXXXXXX", "98XXXXXXXX".
     * Returns false for blank, non-numeric/alphanumeric sender IDs (e.g., "CARRIER").
     */
    fun matches(phoneA: String?, phoneB: String?): Boolean {
        if (phoneA.isNullOrBlank() || phoneB.isNullOrBlank()) return false
        val cleanA = phoneA.filter { it in '0'..'9' }
        val cleanB = phoneB.filter { it in '0'..'9' }
        if (cleanA.isEmpty() || cleanB.isEmpty()) return false

        return if (cleanA.length >= 10 && cleanB.length >= 10) {
            cleanA.takeLast(10) == cleanB.takeLast(10)
        } else {
            cleanA == cleanB
        }
    }
}
