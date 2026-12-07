package com.bluedeck.data.api

import org.junit.Assert.*
import org.junit.Test

class EuLegacyClimateTest {
    @Test fun sendsDefrostAndSteeringChoicesIncludingExplicitOff() {
        for (enabled in listOf(true, false)) {
            val options = euLegacyClimate("start", defrost = enabled, heatedSteering = enabled).getAsJsonObject("options")
            assertEquals(enabled, options["defrost"].asBoolean)
            assertEquals(if (enabled) 1 else 0, options["wheelHeating"].asInt)
            assertEquals(0, options["heating1"].asInt) // No extra rear-window/mirror heating implied.
        }
    }
    @Test fun encodesCelsiusHalfDegreeIndexAndNestedOptions() {
        val payload = euLegacyClimate("start", "71.6", true, 10)
        assertEquals("10H", payload["tempCode"].asString) // 22 C, index 16 from 14 C.
        assertEquals("C", payload["unit"].asString)
        assertEquals(0, payload["hvacType"].asInt)
        assertEquals(10, payload.getAsJsonObject("options")["igniOnDuration"].asInt)
        assertTrue(payload.getAsJsonObject("options")["defrost"].asBoolean)
        assertFalse(payload.has("airTemp"))
    }
    @Test fun boundsTemperatureAndOmitsDurationOnStop() {
        assertEquals("00H", euLegacyClimate("start", "0")["tempCode"].asString)
        assertEquals("1FH", euLegacyClimate("start", "200")["tempCode"].asString)
        assertFalse(euLegacyClimate("stop").getAsJsonObject("options").has("igniOnDuration"))
    }
    @Test fun rearWindowAndMirrorHeating() {
        fun heating(rear: Boolean, wheel: Boolean, action: String = "start") =
            euLegacyClimate(action, heatedSteering = wheel, rearHeating = rear).getAsJsonObject("options")["heating1"].asInt
        assertEquals(2, heating(rear = true, wheel = false))
        assertEquals(4, heating(rear = true, wheel = true))
        assertEquals(0, heating(rear = false, wheel = true))
        assertEquals(0, heating(rear = true, wheel = true, action = "stop"))
    }
}
