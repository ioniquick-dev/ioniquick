package com.bluedeck.data.api

import com.google.gson.JsonObject
import kotlin.math.roundToInt

/** EU legacy EV climate schema, used by the pre-ccNC Ioniq 5 generation. */
internal fun euLegacyClimate(action: String, tempF: String = "72", defrost: Boolean = false,
    durationMinutes: Int = 10, heatedSteering: Boolean = false, rearHeating: Boolean = false): JsonObject {
    val celsius = (((tempF.toDoubleOrNull() ?: 72.0) - 32) * 5 / 9).coerceIn(14.0, 29.5)
    val index = ((celsius - 14) * 2).roundToInt()
    return JsonObject().apply {
        addProperty("action", action)
        addProperty("hvacType", 0)
        add("options", JsonObject().apply {
            addProperty("defrost", defrost)
            // heating1 as in hyundai_kia_connect_api: 0 off, 2 rear window (mirrors heat with it),
            // 4 steering wheel + side mirrors + rear window. Wheel-only stays on wheelHeating.
            addProperty("heating1", if (action == "start" && rearHeating) (if (heatedSteering) 4 else 2) else 0)
            if (action == "start") addProperty("wheelHeating", if (heatedSteering) 1 else 0)
            if (action == "start") addProperty("igniOnDuration", durationMinutes)
        })
        addProperty("tempCode", "%02XH".format(index))
        addProperty("unit", "C")
    }
}
