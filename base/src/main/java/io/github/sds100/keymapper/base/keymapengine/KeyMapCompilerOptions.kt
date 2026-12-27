package io.github.sds100.keymapper.base.keymapengine

import io.github.sds100.keymapper.data.PreferenceDefaults
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

data class KeyMapCompilerOptions(
    val longPressDelay: Duration = PreferenceDefaults.LONG_PRESS_DELAY.milliseconds,
    val doublePressTimeout: Duration = PreferenceDefaults.DOUBLE_PRESS_DELAY.milliseconds,
    val vibrateDuration: Duration = PreferenceDefaults.VIBRATION_DURATION.milliseconds,
    /**
     * Vibrate for [vibrateDuration] whenever any key map without vibrate is triggered
     */
    val forceVibrate: Boolean = false,
    val sequenceTriggerTimeout: Duration = PreferenceDefaults.SEQUENCE_TRIGGER_TIMEOUT.milliseconds,
    /**
     * The message for the toast shown when a key map with the "show toast" option is triggered.
     */
    val toastMessage: String = "",
)
