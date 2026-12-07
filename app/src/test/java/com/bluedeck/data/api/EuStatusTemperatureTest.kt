package com.bluedeck.data.api

import com.google.gson.JsonObject
import org.junit.Assert.*
import org.junit.Test

class EuStatusTemperatureTest {
    private fun status(value: String, unit: Int = 0) = JsonObject().apply {
        add("airTemp", JsonObject().apply { addProperty("value", value); addProperty("unit", unit) })
        addProperty("doorLock", true)
    }
    @Test fun decodes23CAsHex12RatherThan12C() {
        val original = status("12H")
        val decoded = normalizeEuStatusTemperature(original)
        assertEquals(23.0, decoded.getAsJsonObject("airTemp")["value"].asDouble, 0.0)
        assertEquals(0, decoded.getAsJsonObject("airTemp")["unit"].asInt)
        assertTrue(decoded["doorLock"].asBoolean)
        assertEquals("12H", original.getAsJsonObject("airTemp")["value"].asString)
    }
    @Test fun decodesZeroLettersAndHalfDegrees() {
        for ((code, celsius) in mapOf("00H" to 14.0, "0aH" to 19.0, "11H" to 22.5, "23H" to 31.5)) {
            assertEquals(celsius, normalizeEuStatusTemperature(status(code)).getAsJsonObject("airTemp")["value"].asDouble, 0.0)
        }
    }
    @Test fun leavesNumericTemperaturesAndUnitsUntouched() {
        for ((value, unit) in listOf("23.5" to 0, "73" to 1)) {
            val source = status(value, unit)
            assertEquals(source, normalizeEuStatusTemperature(source))
        }
    }
    @Test fun unknownCodesDoNotBecomePlausibleTemperatures() {
        for (code in listOf("FFH", "ZZH", "999H", "-1H")) {
            val decoded = normalizeEuStatusTemperature(status(code))
            assertFalse(decoded.has("airTemp"))
            assertTrue(decoded["doorLock"].asBoolean)
        }
    }
}
