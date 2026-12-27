package io.github.sds100.keymapper.base.keymapengine

import android.view.KeyEvent
import io.github.sds100.keymapper.base.detection.DetectKeyMapModel
import io.github.sds100.keymapper.base.detection.DpadMotionEventTracker
import io.github.sds100.keymapper.base.input.InputEventDetectionSource
import io.github.sds100.keymapper.base.input.InputEventHubCallback
import io.github.sds100.keymapper.base.system.accessibility.FingerprintGestureType
import io.github.sds100.keymapper.base.trigger.AssistantTriggerType
import io.github.sds100.keymapper.keymapengine.DeviceHandle
import io.github.sds100.keymapper.keymapengine.InputRef
import io.github.sds100.keymapper.keymapengine.KeyMapEngine
import io.github.sds100.keymapper.keymapengine.KeyMapEngineCallback
import io.github.sds100.keymapper.keymapengine.KeyMapId
import io.github.sds100.keymapper.keymapengine.TriggerEngine
import io.github.sds100.keymapper.system.inputevents.KMEvdevEvent
import io.github.sds100.keymapper.system.inputevents.KMGamePadEvent
import io.github.sds100.keymapper.system.inputevents.KMInputEvent
import io.github.sds100.keymapper.system.inputevents.KMKeyEvent
import javax.inject.Inject

class KeyMapEngineOrchestrator @Inject constructor(
    // TODO inject KeyMapLoader, KeyMapEngineActionController
) : InputEventHubCallback, KeyMapEngineCallback {
    // TODO this implements the callbacks from the rust engine, e.g trigger a key map, check constraints etc.

    private var imitatedKeyMaps: List<CompiledKeyMap.ImitateInput> = emptyList()
    private var deviceHandles: Map<DeviceSelector, DeviceHandle> = emptyMap()
    private var inputRegistry: InputRegistry = InputRegistry()
    
    private val metaStateTracker: MetaStateTracker = MetaStateTracker()
    private val dpadMotionEventTracker: DpadMotionEventTracker = DpadMotionEventTracker()

    init {
        KeyMapEngine.init(this)
    }

    // TODO make private and listen to key maps from DetectKeyMapsUseCase
    fun setKeyMaps(
        keyMaps: List<DetectKeyMapModel>,
        options: KeyMapCompilerOptions = KeyMapCompilerOptions(),
    ) {
        reset()

        // TODO store group constraints

        val compilerResult: KeyMapCompilerResult =
            KeyMapCompiler(keyMaps.map { it.keyMap }, options).compile()

        val engineTriggers: MutableMap<KeyMapId, List<TriggerEngine>> = mutableMapOf()

        for (keyMap in compilerResult.keyMaps) {
            val triggers: List<TriggerEngine> = when (keyMap) {
                is CompiledKeyMap.ImitateInput -> listOf(keyMap.toEngineTrigger())

                is CompiledKeyMap.User -> keyMap.triggers
            }

            engineTriggers[keyMap.id] = triggers
        }

        imitatedKeyMaps = compilerResult.keyMaps.filterIsInstance<CompiledKeyMap.ImitateInput>()
        deviceHandles = compilerResult.deviceHandles
        inputRegistry = compilerResult.inputRegistry

        KeyMapEngine.setKeyMaps(engineTriggers)
    }

    fun reset() {
        // TODO clear all state, stop all key maps, clear metastate
    }

    override fun onInputEvent(
        event: KMInputEvent,
        detectionSource: InputEventDetectionSource,
    ): Boolean {
        // TODO skip if paused or recording

        when (event) {
            is KMKeyEvent -> {
                val keyCodeRef = inputRegistry.getRef(EngineInputId.KeyCode(event.keyCode))
                val scanCodeRef = inputRegistry.getRef(EngineInputId.ScanCode(event.scanCode))

                if (keyCodeRef == null && scanCodeRef == null) {
                    return false
                }

                val inputRefs: List<InputRef> = listOfNotNull(keyCodeRef, scanCodeRef)

                val deviceSelector: DeviceSelector = if (event.device.isExternal) {
                    DeviceSelector.ExternalInputDevice(event.device.descriptor)
                } else {
                    DeviceSelector.Internal
                }

                val deviceHandle =
                    deviceHandles[deviceSelector] ?: deviceHandles[DeviceSelector.Any]!!

                if (event.action == KeyEvent.ACTION_DOWN) {
                    return KeyMapEngine.onInputDown(inputRefs, deviceHandle)
                } else if (event.action == KeyEvent.ACTION_UP) {
                    return KeyMapEngine.onInputUp(inputRefs, deviceHandle)
                }

                return false
            }

            is KMEvdevEvent -> {
                TODO()
            }

            is KMGamePadEvent -> {
                TODO()
            }
        }
    }

    fun onFingerprintGesture(type: FingerprintGestureType) {
    }

    fun onFloatingButtonDown(button: String) {
    }

    fun onFloatingButtonUp(button: String) {
    }

    fun onAssistantEvent(event: AssistantTriggerType) {
    }

    override fun onActivateKeyMap(id: KeyMapId) {
        // TODO deduplicate calls to imitate a key. only one should happen in response to a single input event.

    }

    override fun onDeactivateKeyMap(id: KeyMapId) {
    }

    override fun areConditionsSatisfied(keyMap: KeyMapId): Boolean {
        return false
    }
}
