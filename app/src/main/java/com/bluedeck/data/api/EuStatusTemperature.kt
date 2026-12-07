package com.bluedeck.data.api

import com.google.gson.JsonObject

/** EU legacy airTemp values ending in H are half-degree indices from 14 C. */
internal fun normalizeEuStatusTemperature(status: JsonObject): JsonObject {
    val result = status.deepCopy()
    val air = result.get("airTemp")?.takeIf { it.isJsonObject }?.asJsonObject ?: return result
    val raw = air.get("value")?.takeIf { it.isJsonPrimitive }?.asString?.trim() ?: return result
    if (!raw.endsWith("H", ignoreCase = true)) return result
    val index = raw.dropLast(1).takeIf { it.matches(Regex("[0-9a-fA-F]{1,2}")) }?.toIntOrNull(16)
    if (index == null || index !in 0..35) {
        result.remove("airTemp") // Unknown code is not a measured temperature.
    } else {
        air.addProperty("value", (14.0 + index * 0.5).toString())
        air.addProperty("unit", 0)
    }
    return result
}
