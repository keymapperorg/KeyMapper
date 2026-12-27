package io.github.sds100.keymapper.base.keymapengine

import io.github.sds100.keymapper.base.system.accessibility.FingerprintGestureType
import io.github.sds100.keymapper.base.trigger.AssistantTriggerType

sealed interface EngineInputId {
    data class Assistant(val type: AssistantTriggerType) : EngineInputId

    @JvmInline
    value class KeyCode(val keyCode: Int) : EngineInputId

    @JvmInline
    value class ScanCode(val scanCode: Int) : EngineInputId

    data class FingerprintGesture(val gesture: FingerprintGestureType) : EngineInputId

    @JvmInline
    value class FloatingButton(val buttonUid: String) : EngineInputId
}
