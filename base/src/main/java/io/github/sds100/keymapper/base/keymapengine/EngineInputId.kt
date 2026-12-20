package io.github.sds100.keymapper.base.keymapengine

import io.github.sds100.keymapper.base.system.accessibility.FingerprintGestureType
import io.github.sds100.keymapper.base.trigger.AssistantTriggerType

sealed interface EngineInputEvent {
    data class Assistant(val type: AssistantTriggerType) : EngineInputEvent

    @JvmInline
    value class KeyCode(val keyCode: Int) : EngineInputEvent

    @JvmInline
    value class ScanCode(val scanCode: Int) : EngineInputEvent

    data class FingerprintGesture(val gesture: FingerprintGestureType) : EngineInputEvent

    @JvmInline
    value class FloatingButton(val uid: Int) : EngineInputEvent
}