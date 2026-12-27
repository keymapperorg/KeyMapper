package io.github.sds100.keymapper.base.keymapengine

import io.github.sds100.keymapper.keymapengine.DeviceHandle
import io.github.sds100.keymapper.keymapengine.TriggerEngine

class InputProcessor(val triggers: List<TriggerEngine>) {

    // TODO write tests

    fun onKeyEvent() {
        // TODO handle triggerKeysThatSendRepeatedKeyEvents
    }

    fun onEvdevEvent() {
    }

    fun onAssistantEvent() {
    }

    fun onFingerprintGestureEvent() {
    }

    fun onFloatingButtonEvent() {
    }

    private fun onInputEvent(event: EngineInputId, device: DeviceHandle) {
    }
}
