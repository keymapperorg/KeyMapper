package io.github.sds100.keymapper.keymapengine

/**
 * An input from a particular device.
 */
data class DeviceInput(
    val input: InputRef,
    /**
     * Null if any device should match.
     */
    val device: DeviceHandle?,
)
