package com.bluedeck.data.models

import org.junit.Assert.*
import org.junit.Test

class ClimateLockPolicyTest {
    @Test fun europeanHyundaiEvDoesNotRequireLocking() {
        for (locked in listOf(false, true, null)) assertFalse(requiresClimateLockPrompt("EU", true, locked))
    }
    @Test fun otherRegionsAndCombustionVehiclesKeepExistingPolicy() {
        for ((region, ev) in listOf("US_HYUNDAI" to true, "EU_KIA" to true, "EU" to false)) {
            assertTrue(requiresClimateLockPrompt(region, ev, false))
            assertFalse(requiresClimateLockPrompt(region, ev, true))
            assertFalse(requiresClimateLockPrompt(region, ev, null))
        }
    }
}
