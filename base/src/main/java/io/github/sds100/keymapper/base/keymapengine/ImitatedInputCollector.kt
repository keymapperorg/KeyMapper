package io.github.sds100.keymapper.base.keymapengine

import io.github.sds100.keymapper.keymapengine.DeviceHandle
import io.github.sds100.keymapper.keymapengine.DeviceInput
import io.github.sds100.keymapper.keymapengine.InputRef

class ImitatedInputCollector() {
    private val candidates: MutableList<DeviceInput> = mutableListOf()
    private val excludedInputs: MutableSet<DeviceInput> = mutableSetOf()

    fun addCandidate(input: InputRef, device: DeviceHandle?) {
        val candidate = DeviceInput(input, device)

        if (candidates.contains(candidate) || candidates.contains(DeviceInput(input, null))) {
            return
        }

        candidates.add(candidate)
    }

    fun exclude(input: InputRef, device: DeviceHandle?) {
        excludedInputs.add(DeviceInput(input, device))
    }

    fun getInputsToImitate(): List<DeviceInput> {
        return candidates.filter { candidate ->
            // Prioritize any-device inputs over device specific ones
            candidate !in excludedInputs &&
                    (candidate.device == null || candidate.copy(device = null) !in candidates)
        }
    }
}
