package com.offlinetracker.protocol

import java.util.Locale

object MeshProtocolParser {
    private const val DELIMITER = "|"
    private const val KV_SPLIT = ":"

    /**
     * Removes delimiter characters that would corrupt the pipe-delimited SMS payload.
     */
    fun sanitizeField(value: String): String {
        return value.trim().replace(DELIMITER, "").replace("\n", "").replace("\r", "")
    }

    /**
     * Reassembles multipart SMS PDUs grouped by sender address (preserving order).
     * Each entry is Pair(originatingAddress, concatenatedBody).
     */
    fun reassembleParts(parts: List<Pair<String?, String?>>): List<Pair<String, String>> {
        val grouped = LinkedHashMap<String, StringBuilder>()
        for ((sender, body) in parts) {
            val safeSender = sender?.trim().orEmpty()
            val safeBody = body.orEmpty()
            if (safeSender.isEmpty() || safeBody.isEmpty()) continue
            grouped.getOrPut(safeSender) { StringBuilder() }.append(safeBody)
        }
        return grouped.map { (sender, sb) -> sender to sb.toString() }
    }

    fun buildRequest(familyId: String, from: String, to: String, auth: String): String {
        val cleanFam = sanitizeField(familyId)
        val cleanFrom = sanitizeField(from)
        val cleanTo = sanitizeField(to)
        val cleanAuth = sanitizeField(auth)
        return "$cleanFam${DELIMITER}TYPE:REQ${DELIMITER}FROM:$cleanFrom${DELIMITER}TO:$cleanTo${DELIMITER}AUTH:$cleanAuth"
    }

    fun buildResponse(
        familyId: String,
        from: String,
        to: String,
        lat: Double,
        lon: Double,
        acc: Float,
        bat: Int,
        ts: Long
    ): String {
        val cleanFam = sanitizeField(familyId)
        val cleanFrom = sanitizeField(from)
        val cleanTo = sanitizeField(to)
        val formattedLat = String.format(Locale.US, "%.6f", lat)
        val formattedLon = String.format(Locale.US, "%.6f", lon)
        return "$cleanFam${DELIMITER}TYPE:RESP${DELIMITER}FROM:$cleanFrom${DELIMITER}TO:$cleanTo${DELIMITER}LAT:$formattedLat${DELIMITER}LON:$formattedLon${DELIMITER}ACC:${acc.toInt()}${DELIMITER}BAT:$bat${DELIMITER}TS:$ts"
    }

    fun parse(raw: String?): MeshMessage? {
        if (raw.isNullOrBlank()) return null
        val tokens = raw.trim().split(DELIMITER)
        if (tokens.size < 4) return null

        val familyId = tokens[0].trim()
        if (familyId.isEmpty()) return null

        val kvMap = mutableMapOf<String, String>()
        for (i in 1 until tokens.size) {
            val parts = tokens[i].split(KV_SPLIT, limit = 2)
            if (parts.size == 2) {
                val key = parts[0].trim().uppercase(Locale.US)
                if (key.isNotEmpty()) {
                    kvMap[key] = parts[1].trim()
                }
            }
        }

        val type = kvMap["TYPE"]?.uppercase(Locale.US) ?: return null
        val from = kvMap["FROM"]?.takeIf { it.isNotEmpty() } ?: return null
        val to = kvMap["TO"]?.takeIf { it.isNotEmpty() } ?: return null

        return when (type) {
            "REQ" -> {
                val auth = kvMap["AUTH"]?.takeIf { it.isNotEmpty() } ?: return null
                MeshMessage.Request(familyId, from, to, auth)
            }
            "RESP" -> {
                val lat = kvMap["LAT"]?.toDoubleOrNull() ?: return null
                val lon = kvMap["LON"]?.toDoubleOrNull() ?: return null
                if (!lat.isFinite() || !lon.isFinite()) return null
                if (lat < -90.0 || lat > 90.0 || lon < -180.0 || lon > 180.0) return null
                val acc = kvMap["ACC"]?.toFloatOrNull()?.takeIf { it.isFinite() && it >= 0f } ?: 0f
                val bat = kvMap["BAT"]?.toIntOrNull()?.coerceIn(-1, 100) ?: -1
                val ts = kvMap["TS"]?.toLongOrNull()?.takeIf { it > 0L } ?: System.currentTimeMillis()
                MeshMessage.Response(familyId, from, to, lat, lon, acc, bat, ts)
            }
            else -> null
        }
    }
}
