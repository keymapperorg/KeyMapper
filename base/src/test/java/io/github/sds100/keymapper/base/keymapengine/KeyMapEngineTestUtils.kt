package io.github.sds100.keymapper.base.keymapengine

import io.github.sds100.keymapper.keymapengine.DeviceHandle
import io.github.sds100.keymapper.keymapengine.InputRef
import io.github.sds100.keymapper.keymapengine.TriggerEngine
import kotlin.time.Duration

class TriggerEngineBuilder {
    val inputs = mutableListOf<TriggerEngine.Input>()

    fun shortPress(input: InputRef, device: DeviceHandle? = null) {
        inputs.add(TriggerEngine.Input(input = input, device = device))
    }

    fun longPress(input: InputRef, holdDuration: Duration, device: DeviceHandle? = null) {
        inputs.add(TriggerEngine.Input(input = input, device = device, holdDuration = holdDuration))
    }
}

private fun buildTriggerEngine(
    mode: TriggerEngine.Mode,
    block: TriggerEngineBuilder.() -> Unit,
): TriggerEngine {
    return TriggerEngine(inputs = TriggerEngineBuilder().apply(block).inputs.toList(), mode = mode)
}

fun singleKeyTriggerEngine(block: TriggerEngineBuilder.() -> Unit): TriggerEngine {
    return buildTriggerEngine(TriggerEngine.Mode.Sequence(Duration.INFINITE), block)
}

fun sequenceTriggerEngine(
    timeout: Duration,
    block: TriggerEngineBuilder.() -> Unit,
): TriggerEngine {
    return buildTriggerEngine(TriggerEngine.Mode.Sequence(timeout), block)
}

fun comboTriggerEngine(block: TriggerEngineBuilder.() -> Unit): TriggerEngine {
    return buildTriggerEngine(TriggerEngine.Mode.Combo(anyOrder = false), block)
}

fun anyOrderComboTriggerEngine(block: TriggerEngineBuilder.() -> Unit): TriggerEngine {
    return buildTriggerEngine(TriggerEngine.Mode.Combo(anyOrder = true), block)
}
