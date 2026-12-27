package io.github.sds100.keymapper.keymapengine

import kotlin.time.Duration

data class TriggerEngine(val inputs: List<Input>, val mode: Mode) {
    data class Input(
        val input: InputRef,
        /**
         * Null if any device should match.
         */
        val device: DeviceHandle? = null,
        val holdDuration: Duration = Duration.ZERO,
        val passthrough: Boolean = false,
    )

    sealed class Mode {
        data class Combo(val anyOrder: Boolean) : Mode()

        data class Sequence(val timeout: Duration) : Mode()
    }
}

@JvmInline
value class KeyMapId(val id: ULong) : Comparable<KeyMapId> {
    override fun compareTo(other: KeyMapId): Int {
        return id.compareTo(other.id)
    }

    operator fun plus(increment: ULong): KeyMapId {
        return KeyMapId(id + increment)
    }

    operator fun inc(): KeyMapId {
        return KeyMapId(id + 1UL)
    }
}

/**
 * This represents a key code, scan code, floating button etc. Some type of input.
 */
@JvmInline
value class InputRef(val id: ULong)

/**
 * An opaque handle on a device.
 */
@JvmInline
value class DeviceHandle(val id: ULong)
