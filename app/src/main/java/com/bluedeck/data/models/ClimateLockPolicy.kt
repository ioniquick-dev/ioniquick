package com.bluedeck.data.models

/** European Hyundai EV cabin climate does not need an app-imposed lock command. */
internal fun requiresClimateLockPrompt(region: String, isEv: Boolean, doorsLocked: Boolean?): Boolean =
    doorsLocked == false && !(region == "EU" && isEv)
