package io.github.sds100.keymapper.base.keymapengine

import android.view.KeyEvent
import io.github.sds100.keymapper.base.actions.Action
import io.github.sds100.keymapper.base.actions.ActionData
import io.github.sds100.keymapper.base.constraints.ConstraintState
import io.github.sds100.keymapper.base.keymaps.ClickType
import io.github.sds100.keymapper.base.keymaps.KeyMap
import io.github.sds100.keymapper.base.trigger.AssistantTriggerKey
import io.github.sds100.keymapper.base.trigger.EvdevTriggerKey
import io.github.sds100.keymapper.base.trigger.FingerprintTriggerKey
import io.github.sds100.keymapper.base.trigger.FloatingButtonKey
import io.github.sds100.keymapper.base.trigger.KeyCodeTriggerKey
import io.github.sds100.keymapper.base.trigger.KeyEventTriggerDevice
import io.github.sds100.keymapper.base.trigger.KeyEventTriggerKey
import io.github.sds100.keymapper.base.trigger.Trigger
import io.github.sds100.keymapper.base.trigger.TriggerKey
import io.github.sds100.keymapper.base.trigger.TriggerMode
import io.github.sds100.keymapper.base.trigger.detectWithScancode
import io.github.sds100.keymapper.base.vibration.VibrateEffect
import io.github.sds100.keymapper.common.models.EvdevDeviceInfo
import io.github.sds100.keymapper.keymapengine.DeviceHandle
import io.github.sds100.keymapper.keymapengine.InputRef
import io.github.sds100.keymapper.keymapengine.KeyMapId
import io.github.sds100.keymapper.keymapengine.TriggerEngine
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

class KeyMapCompiler(
    keyMaps: List<KeyMap>,
    private val options: KeyMapCompilerOptions = KeyMapCompilerOptions(),
) {
    companion object {
        private val MODIFIER_KEY_COUNTERPARTS: Map<Int, Int> = mapOf(
            KeyEvent.KEYCODE_SHIFT_LEFT to KeyEvent.KEYCODE_SHIFT_RIGHT,
            KeyEvent.KEYCODE_SHIFT_RIGHT to KeyEvent.KEYCODE_SHIFT_LEFT,
            KeyEvent.KEYCODE_CTRL_LEFT to KeyEvent.KEYCODE_CTRL_RIGHT,
            KeyEvent.KEYCODE_CTRL_RIGHT to KeyEvent.KEYCODE_CTRL_LEFT,
            KeyEvent.KEYCODE_ALT_LEFT to KeyEvent.KEYCODE_ALT_RIGHT,
            KeyEvent.KEYCODE_ALT_RIGHT to KeyEvent.KEYCODE_ALT_LEFT,
            KeyEvent.KEYCODE_META_LEFT to KeyEvent.KEYCODE_META_RIGHT,
            KeyEvent.KEYCODE_META_RIGHT to KeyEvent.KEYCODE_META_LEFT,
        )
    }

    private val deviceHandles: MutableMap<DeviceSelector, DeviceHandle> = mutableMapOf(
        DeviceSelector.Any to DeviceHandle(0UL),
        DeviceSelector.Internal to DeviceHandle(1UL),
    )

    private var nextKeyMapId: KeyMapId = KeyMapId(0UL)

    private fun newKeyMapId(): KeyMapId {
        return nextKeyMapId++
    }

    private val inputRegistry: InputRegistry = InputRegistry()

    private val rawKeyMaps: List<KeyMap> = keyMaps.filter { !ignoreKeyMap(it) }

    private val compiledKeyMaps: MutableList<CompiledKeyMap> = mutableListOf()

    fun compile(): KeyMapCompilerResult {
        for (keyMap in rawKeyMaps) {
            val compiled = CompiledKeyMap.User(
                id = newKeyMapId(),
                triggers = keyMap.trigger.compileTriggers(),
                actions = keyMap.compileActions(),
                constraints = keyMap.constraintState,
            )

            compiledKeyMaps.add(compiled)
        }

        createImitatedKeyMaps()

        return KeyMapCompilerResult(
            keyMaps = compiledKeyMaps,
            deviceHandles = deviceHandles,
            inputRegistry = inputRegistry,
        )
    }

    private fun createImitatedKeyMaps() {
        val imitateKeyMapBuilder = ImitatedInputCollector()

        for (keyMap in compiledKeyMaps) {
            if (keyMap !is CompiledKeyMap.User) {
                continue
            }

            for (trigger in keyMap.triggers) {
                when (val mode = trigger.mode) {
                    is TriggerEngine.Mode.Combo -> {
                        if (mode.anyOrder) {
                            for ((input, device, holdDuration, passthrough) in trigger.inputs) {
                                if (holdDuration == Duration.ZERO || passthrough) {
                                    imitateKeyMapBuilder.exclude(input, device)
                                    continue
                                }

                                imitateKeyMapBuilder.addCandidate(input, device)
                            }
                        } else {
                            val (input, device, _, passthrough) = trigger.inputs.first()

                            if (passthrough) {
                                continue
                            }

                            imitateKeyMapBuilder.addCandidate(input, device)
                        }
                    }

                    is TriggerEngine.Mode.Sequence -> {
                        val (input, device, holdDuration, passthrough) = trigger.inputs.first()

                        if (passthrough) {
                            imitateKeyMapBuilder.exclude(input, device)
                            continue
                        }

                        // Single key short press triggers should not have imitated key maps.
                        // Long, double presses, and sequence triggers of any length should.
                        if (holdDuration == Duration.ZERO && trigger.inputs.size == 1) {
                            imitateKeyMapBuilder.exclude(input, device)
                            continue
                        }

                        imitateKeyMapBuilder.addCandidate(input, device)
                    }
                }
            }
        }

        val imitateKeyMaps = imitateKeyMapBuilder.getInputsToImitate().map { (input, device) ->
            CompiledKeyMap.ImitateInput(
                newKeyMapId(),
                input,
                device,
                inputRegistry.getId(input),
            )
        }

        compiledKeyMaps.addAll(imitateKeyMaps)
    }

    private fun KeyMap.compileActions(): List<Action> {
        return buildList {
            if (options.forceVibrate || trigger.vibrate) {
                val effect = trigger.vibrateEffect
                    ?: VibrateEffect.CustomDuration(options.vibrateDuration.inWholeMilliseconds)
                add(Action(data = ActionData.Vibrate(effect)))
            }

            if (trigger.showToast) {
                add(
                    Action(
                        data = ActionData.Toast(
                            message = options.toastMessage,
                            duration = ActionData.Toast.Duration.SHORT,
                        ),
                    ),
                )
            }

            addAll(actionList)
        }
    }

    private fun Trigger.compileTriggers(): List<TriggerEngine> {
        val triggers: MutableList<TriggerEngine> = mutableListOf()

        val mode = when (this.mode) {
            is TriggerMode.Parallel -> TriggerEngine.Mode.Combo(anyOrder = mode.anyOrder)
            TriggerMode.Sequence -> TriggerEngine.Mode.Sequence(
                timeout = this.sequenceTriggerTimeout?.milliseconds
                    ?: options.sequenceTriggerTimeout,
            )

            TriggerMode.Undefined -> {
                if (keys.first().clickType == ClickType.DOUBLE_PRESS) {
                    TriggerEngine.Mode.Sequence(
                        timeout = this.doublePressDelay?.milliseconds ?: options.doublePressTimeout,
                    )
                } else {
                    TriggerEngine.Mode.Sequence(timeout = Duration.INFINITE)
                }
            }
        }

        val longPressDelay: Duration = this.longPressDelay?.milliseconds ?: options.longPressDelay

        for (permutation in permuteModifierKeyTrigger(this.keys)) {
            triggers.add(
                TriggerEngine(
                    inputs = permutation.flatMap { it.toEngineInput(longPressDelay) },
                    mode = mode,
                ),
            )
        }

        return triggers
    }

    private fun TriggerKey.toEngineInput(longPressDelay: Duration): List<TriggerEngine.Input> {
        val inputId = when (this) {
            is KeyCodeTriggerKey -> if (this.detectWithScancode()) {
                EngineInputId.ScanCode(this.scanCode!!)
            } else {
                EngineInputId.KeyCode(this.keyCode)
            }

            is AssistantTriggerKey -> EngineInputId.Assistant(this.type)

            is FingerprintTriggerKey -> EngineInputId.FingerprintGesture(this.type)

            is FloatingButtonKey -> EngineInputId.FloatingButton(this.buttonUid)
        }

        val deviceSelector = when (this) {
            is AssistantTriggerKey -> null
            is EvdevTriggerKey -> DeviceSelector.EvdevDevice(this.device)
            is FingerprintTriggerKey -> null
            is FloatingButtonKey -> null
            is KeyEventTriggerKey -> when (this.device) {
                KeyEventTriggerDevice.Any -> null
                is KeyEventTriggerDevice.External -> DeviceSelector.ExternalInputDevice(
                    this.device.descriptor,
                )

                KeyEventTriggerDevice.Internal -> DeviceSelector.Internal
            }
        }

        val passthrough: Boolean = when (this) {
            is AssistantTriggerKey -> false
            is EvdevTriggerKey -> !this.consumeEvent
            is FingerprintTriggerKey -> false
            is FloatingButtonKey -> false
            is KeyEventTriggerKey -> !this.consumeEvent
        }

        val inputRef = inputRegistry.getOrCreateRef(inputId)
        val deviceHandle = if (deviceSelector == null) {
            null
        } else {
            deviceHandles.getOrPut(deviceSelector) { DeviceHandle(deviceHandles.size.toULong()) }
        }

        return when (this.clickType) {
            ClickType.SHORT_PRESS ->
                listOf(
                    TriggerEngine.Input(
                        input = inputRef,
                        device = deviceHandle,
                        passthrough = passthrough,
                    ),
                )

            ClickType.LONG_PRESS ->
                listOf(
                    TriggerEngine.Input(
                        input = inputRef,
                        device = deviceHandle,
                        holdDuration = longPressDelay, passthrough = passthrough,
                    ),
                )

            ClickType.DOUBLE_PRESS -> listOf(
                TriggerEngine.Input(
                    input = inputRef,
                    device = deviceHandle,
                    passthrough = passthrough,
                ),
                TriggerEngine.Input(
                    input = inputRef,
                    device = deviceHandle,
                    passthrough = passthrough,
                ),
            )
        }
    }

    /**
     * Expand a trigger so that a left modifier key also matches its right counterpart and
     * vice versa. E.g [Shift Left, A] -> [[Shift Left, A], [Shift Right, A]].
     *
     * The original key order is always the first permutation.
     */
    fun permuteModifierKeyTrigger(keys: List<TriggerKey>): List<List<TriggerKey>> {
        if (keys.isEmpty()) {
            return listOf(emptyList())
        }

        val permutations: List<List<TriggerKey>> =
            keys.fold(listOf(emptyList())) { permutations, key ->
                val alternatives = listOfNotNull(key, key.withCounterpartModifier())

                permutations.flatMap { prefix -> alternatives.map { prefix + it } }
            }

        return permutations.filterIndexed { index, perm ->
            index == 0 ||
                    rawKeyMaps.none { keyMap ->
                        keyMap.trigger.keys.flatMap { it.toEngineInput(options.longPressDelay) } ==
                                perm.flatMap { it.toEngineInput(options.longPressDelay) }
                    }
        }
    }

    private fun TriggerKey.withCounterpartModifier(): TriggerKey? {
        // Scan codes identify the physical key so swapping the key code would not match.
        if (this !is KeyCodeTriggerKey || detectWithScancode()) {
            return null
        }

        val counterpart = MODIFIER_KEY_COUNTERPARTS[keyCode] ?: return null

        return when (this) {
            is KeyEventTriggerKey -> copy(keyCode = counterpart)
            is EvdevTriggerKey -> copy(keyCode = counterpart)
        }
    }

    private fun ignoreKeyMap(keyMap: KeyMap): Boolean {
        return !keyMap.isEnabled ||
                keyMap.actionList.isEmpty() ||
                keyMap.dbId == null ||
                keyMap.trigger.keys.isEmpty()
    }
}

sealed interface DeviceSelector {
    data object Any : DeviceSelector
    data object Internal : DeviceSelector
    data class ExternalInputDevice(val descriptor: String) : DeviceSelector
    data class EvdevDevice(val info: EvdevDeviceInfo) : DeviceSelector
}

class KeyMapCompilerResult(
    val keyMaps: List<CompiledKeyMap>,
    val deviceHandles: Map<DeviceSelector, DeviceHandle>,
    val inputRegistry: InputRegistry,
)

sealed class CompiledKeyMap {
    abstract val id: KeyMapId
    
    data class User(
       override val id: KeyMapId,
        /**
         * A compiled key map can have multiple triggers. E.g when expanding a trigger with
         * modifier keys like Shift, Ctrl etc.
         */
        val triggers: List<TriggerEngine>,
        val actions: List<Action>,
        val constraints: ConstraintState,
    ) : CompiledKeyMap()

    data class ImitateInput(
        override    val id: KeyMapId,
        val trigger: InputRef,
        val device: DeviceHandle?,
        /**
         * The input to imitate when this is triggered.
         */
        val input: EngineInputId,
    ) : CompiledKeyMap() {
        fun toEngineTrigger(): TriggerEngine {
            return TriggerEngine(
                inputs = listOf(TriggerEngine.Input(input = trigger, device = device)),
                mode = TriggerEngine.Mode.Sequence(timeout = Duration.INFINITE),
            )
        }
    }
}
