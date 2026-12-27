package io.github.sds100.keymapper.base.keymapengine

import android.view.KeyEvent
import io.github.sds100.keymapper.base.actions.Action
import io.github.sds100.keymapper.base.actions.ActionData
import io.github.sds100.keymapper.base.constraints.ConstraintState
import io.github.sds100.keymapper.base.keymaps.ClickType
import io.github.sds100.keymapper.base.keymaps.KeyMap
import io.github.sds100.keymapper.base.system.accessibility.FingerprintGestureType
import io.github.sds100.keymapper.base.trigger.AssistantTriggerKey
import io.github.sds100.keymapper.base.trigger.AssistantTriggerType
import io.github.sds100.keymapper.base.trigger.EvdevTriggerKey
import io.github.sds100.keymapper.base.trigger.FingerprintTriggerKey
import io.github.sds100.keymapper.base.trigger.FloatingButtonKey
import io.github.sds100.keymapper.base.trigger.KeyEventTriggerDevice
import io.github.sds100.keymapper.base.trigger.KeyEventTriggerKey
import io.github.sds100.keymapper.base.trigger.Trigger
import io.github.sds100.keymapper.base.utils.anyOrderParallelTrigger
import io.github.sds100.keymapper.base.utils.containsEntries
import io.github.sds100.keymapper.base.utils.parallelTrigger
import io.github.sds100.keymapper.base.utils.sequenceTrigger
import io.github.sds100.keymapper.base.utils.singleKeyTrigger
import io.github.sds100.keymapper.base.utils.triggerKey
import io.github.sds100.keymapper.base.vibration.VibrateEffect
import io.github.sds100.keymapper.common.models.EvdevDeviceInfo
import io.github.sds100.keymapper.keymapengine.DeviceHandle
import io.github.sds100.keymapper.keymapengine.InputRef
import io.github.sds100.keymapper.keymapengine.KeyMapId
import io.github.sds100.keymapper.keymapengine.TriggerEngine
import org.hamcrest.MatcherAssert.assertThat
import org.hamcrest.Matchers.contains
import org.hamcrest.Matchers.empty
import org.hamcrest.Matchers.hasEntry
import org.hamcrest.Matchers.hasSize
import org.hamcrest.Matchers.`is`
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.mockito.MockedStatic
import org.mockito.Mockito.mockStatic
import kotlin.time.Duration.Companion.milliseconds

class KeyMapCompilerTest {

    private val actions = listOf(Action(data = ActionData.GoHome))

    private val options = KeyMapCompilerOptions(
        longPressDelay = 500.milliseconds,
        doublePressTimeout = 300.milliseconds,
        vibrateDuration = 200.milliseconds,
        sequenceTriggerTimeout = 1000.milliseconds,
        toastMessage = "Triggered key map",
    )

    private val anyDevice = DeviceHandle(0UL)
    private val internalDevice = DeviceHandle(1UL)

    private val externalDevice = KeyEventTriggerDevice.External(
        descriptor = "external_keyboard",
        name = "External Keyboard",
    )

    private val evdevDevice = EvdevDeviceInfo(name = "Keyboard", bus = 0, vendor = 1, product = 2)

    private val defaultVibrateAction = ActionData.Vibrate(
        VibrateEffect.CustomDuration(options.vibrateDuration.inWholeMilliseconds),
    )

    private lateinit var mockedKeyEvent: MockedStatic<KeyEvent>

    @Before
    fun setUp() {
        mockedKeyEvent = mockStatic(KeyEvent::class.java)
        mockedKeyEvent.`when`<Int> { KeyEvent.getMaxKeyCode() }.thenReturn(1000)
    }

    @After
    fun tearDown() {
        mockedKeyEvent.close()
    }

    private fun compile(
        vararg keyMaps: KeyMap,
        options: KeyMapCompilerOptions = this.options,
    ): KeyMapCompilerResult {
        return KeyMapCompiler(keyMaps.toList(), options).compile()
    }

    private fun keyMap(dbId: Long, trigger: Trigger): KeyMap {
        return KeyMap(dbId = dbId, trigger = trigger, actionList = actions)
    }

    private fun userKeyMap(id: ULong, vararg triggers: TriggerEngine): CompiledKeyMap.User {
        return CompiledKeyMap.User(
            id = KeyMapId(id),
            triggers = triggers.toList(),
            actions = actions,
            constraints = ConstraintState(),
        )
    }

    private fun imitateInput(
        id: ULong,
        trigger: InputRef,
        input: EngineInputId,
        device: DeviceHandle? = internalDevice,
    ): CompiledKeyMap.ImitateInput {
        return CompiledKeyMap.ImitateInput(
            id = KeyMapId(id),
            trigger = trigger,
            device = device,
            input = input,
        )
    }

    /**
     * Asserts all the compiled key maps, in order.
     */
    private fun assertKeyMaps(result: KeyMapCompilerResult, vararg expected: CompiledKeyMap) {
        assertThat(result.keyMaps, contains(*expected))
    }

    private fun assertNoKeyMaps(result: KeyMapCompilerResult) {
        assertThat(result.keyMaps, empty())
    }

    private fun assertUserKeyMaps(
        result: KeyMapCompilerResult,
        vararg expected: CompiledKeyMap.User,
    ) {
        assertThat(result.keyMaps.filterIsInstance<CompiledKeyMap.User>(), contains(*expected))
    }

    private fun assertImitateInputs(
        result: KeyMapCompilerResult,
        vararg expected: CompiledKeyMap.ImitateInput,
    ) {
        assertThat(
            result.keyMaps.filterIsInstance<CompiledKeyMap.ImitateInput>(),
            contains(*expected),
        )
    }

    private fun assertNoImitateInputs(result: KeyMapCompilerResult) {
        assertThat(
            result.keyMaps.filterIsInstance<CompiledKeyMap.ImitateInput>(), empty(),
        )
    }

    /**
     * Asserts the action data of the only compiled key map.
     */
    private fun assertActions(result: KeyMapCompilerResult, vararg expected: ActionData) {
        val keyMap = result.keyMaps.single() as CompiledKeyMap.User
        assertThat(keyMap.actions.map { it.data }, contains(*expected))
    }

    private fun assertInputRefs(
        result: KeyMapCompilerResult,
        vararg expected: Pair<EngineInputId, InputRef>,
    ) {
        for ((inputId, inputRef) in expected) {

            assertThat(result.inputRegistry.getOrCreateRef(inputId), `is`(inputRef))
        }
    }

    /**
     * Asserts the device handles are the default Any and Internal handles plus [extra].
     */
    private fun assertDeviceHandles(
        result: KeyMapCompilerResult,
        vararg extra: Pair<DeviceSelector, DeviceHandle>,
    ) {
        assertThat(
            result.deviceHandles,
            containsEntries(
                DeviceSelector.Any to anyDevice,
                DeviceSelector.Internal to internalDevice,
                *extra,
            ),
        )
    }

    @Test
    fun `Any device selector is device handle 0`() {
        val result = compile()

        assertThat(result.deviceHandles, hasEntry(DeviceSelector.Any, DeviceHandle(0UL)))
    }

    @Test
    fun `Internal device selector is device handle 1`() {
        val result = compile()

        assertThat(result.deviceHandles, hasEntry(DeviceSelector.Internal, DeviceHandle(1UL)))
    }

    @Test
    fun `Triggers with 1 key are sequence triggers`() {
        val result = compile(keyMap(0L, singleKeyTrigger(triggerKey(KeyEvent.KEYCODE_0))))

        assertKeyMaps(
            result,
            userKeyMap(0UL, singleKeyTriggerEngine { shortPress(InputRef(0UL), internalDevice) }),
        )
        assertDeviceHandles(result)
    }

    @Test
    fun `Assistant trigger`() {
        val result = compile(
            keyMap(
                0L,
                singleKeyTrigger(
                    AssistantTriggerKey(
                        type = AssistantTriggerType.ANY,
                        clickType = ClickType.SHORT_PRESS,
                    ),
                ),
            ),
        )

        assertKeyMaps(result, userKeyMap(0UL, singleKeyTriggerEngine { shortPress(InputRef(0UL)) }))
        assertInputRefs(result, EngineInputId.Assistant(AssistantTriggerType.ANY) to InputRef(0UL))
        assertDeviceHandles(result)
    }

    @Test
    fun `Fingerprint gesture trigger`() {
        val result = compile(
            keyMap(
                0L,
                singleKeyTrigger(
                    FingerprintTriggerKey(
                        type = FingerprintGestureType.SWIPE_DOWN,
                        clickType = ClickType.SHORT_PRESS,
                    ),
                ),
            ),
        )

        assertKeyMaps(result, userKeyMap(0UL, singleKeyTriggerEngine { shortPress(InputRef(0UL)) }))
        assertInputRefs(
            result,
            EngineInputId.FingerprintGesture(FingerprintGestureType.SWIPE_DOWN) to InputRef(0UL),
        )
        assertDeviceHandles(result)
    }

    @Test
    fun `Floating button trigger`() {
        val result = compile(
            keyMap(
                0L,
                singleKeyTrigger(
                    FloatingButtonKey(
                        buttonUid = "button_1",
                        button = null,
                        clickType = ClickType.SHORT_PRESS,
                    ),
                ),
            ),
        )

        assertKeyMaps(result, userKeyMap(0UL, singleKeyTriggerEngine { shortPress(InputRef(0UL)) }))
        assertInputRefs(result, EngineInputId.FloatingButton("button_1") to InputRef(0UL))
        assertDeviceHandles(result)
    }

    @Test
    fun `Single key external device trigger`() {
        val result = compile(
            keyMap(0L, singleKeyTrigger(triggerKey(KeyEvent.KEYCODE_A, device = externalDevice))),
        )

        assertKeyMaps(
            result,
            userKeyMap(
                0UL,
                singleKeyTriggerEngine { shortPress(InputRef(0UL), DeviceHandle(2UL)) },
            ),
        )
        assertDeviceHandles(
            result,
            DeviceSelector.ExternalInputDevice(externalDevice.descriptor) to DeviceHandle(2UL),
        )
    }

    @Test
    fun `Multiple key sequence trigger`() {
        val result = compile(
            keyMap(
                0L,
                sequenceTrigger(triggerKey(KeyEvent.KEYCODE_A), triggerKey(KeyEvent.KEYCODE_B)),
            ),
        )

        assertUserKeyMaps(
            result,
            userKeyMap(
                0UL,
                sequenceTriggerEngine(options.sequenceTriggerTimeout) {
                    shortPress(InputRef(0UL), internalDevice)
                    shortPress(InputRef(1UL), internalDevice)
                },
            ),
        )
        assertInputRefs(
            result,
            EngineInputId.KeyCode(KeyEvent.KEYCODE_A) to InputRef(0UL),
            EngineInputId.KeyCode(KeyEvent.KEYCODE_B) to InputRef(1UL),
        )
    }

    @Test
    fun `Multiple key combo trigger`() {
        val result = compile(
            keyMap(
                0L,
                parallelTrigger(triggerKey(KeyEvent.KEYCODE_A), triggerKey(KeyEvent.KEYCODE_B)),
            ),
        )

        assertKeyMaps(
            result,
            userKeyMap(
                0UL,
                comboTriggerEngine {
                    shortPress(InputRef(0UL), internalDevice)
                    shortPress(InputRef(1UL), internalDevice)
                },
            ),

            imitateInput(1UL, InputRef(0UL), EngineInputId.KeyCode(KeyEvent.KEYCODE_A)),
        )
        assertInputRefs(
            result,
            EngineInputId.KeyCode(KeyEvent.KEYCODE_A) to InputRef(0UL),
            EngineInputId.KeyCode(KeyEvent.KEYCODE_B) to InputRef(1UL),
        )
    }

    @Test
    fun `Any order combo trigger is not permuted into every key order`() {
        val result = compile(
            keyMap(
                0L,
                anyOrderParallelTrigger(
                    triggerKey(KeyEvent.KEYCODE_A, clickType = ClickType.LONG_PRESS),
                    triggerKey(KeyEvent.KEYCODE_B, clickType = ClickType.LONG_PRESS),
                    triggerKey(KeyEvent.KEYCODE_C, clickType = ClickType.LONG_PRESS),
                ),
            ),
        )

        // The engine handles any order so the compiler only outputs the original key order.
        assertUserKeyMaps(
            result,
            userKeyMap(
                0UL,
                anyOrderComboTriggerEngine {
                    longPress(InputRef(0UL), options.longPressDelay, internalDevice)
                    longPress(InputRef(1UL), options.longPressDelay, internalDevice)
                    longPress(InputRef(2UL), options.longPressDelay, internalDevice)
                },
            ),
        )
    }

    @Test
    fun `Long press trigger`() {
        val result = compile(
            keyMap(
                0L,
                singleKeyTrigger(triggerKey(KeyEvent.KEYCODE_0, clickType = ClickType.LONG_PRESS)),
            ),
        )

        assertUserKeyMaps(
            result,
            userKeyMap(
                0UL,
                singleKeyTriggerEngine {
                    longPress(InputRef(0UL), options.longPressDelay, internalDevice)
                },
            ),
        )
    }

    @Test
    fun `Long press trigger some keys with custom delay`() {
        val trigger = sequenceTrigger(
            triggerKey(KeyEvent.KEYCODE_A, clickType = ClickType.LONG_PRESS),
            triggerKey(KeyEvent.KEYCODE_B),
        ).copy(longPressDelay = 1000)

        val result = compile(keyMap(0L, trigger))

        assertUserKeyMaps(
            result,
            userKeyMap(
                0UL,
                sequenceTriggerEngine(options.sequenceTriggerTimeout) {
                    longPress(InputRef(0UL), 1000.milliseconds, internalDevice)
                    shortPress(InputRef(1UL), internalDevice)
                },
            ),
        )
    }

    @Test
    fun `Double press trigger`() {
        val result = compile(
            keyMap(
                0L,
                singleKeyTrigger(
                    triggerKey(KeyEvent.KEYCODE_A, clickType = ClickType.DOUBLE_PRESS),
                ),
            ),
        )

        // The second press must happen within the double press timeout.
        assertUserKeyMaps(
            result,
            userKeyMap(
                0UL,
                sequenceTriggerEngine(options.doublePressTimeout) {
                    shortPress(InputRef(0UL), internalDevice)
                    shortPress(InputRef(0UL), internalDevice)
                },
            ),
        )
    }

    @Test
    fun `Double press trigger with custom delay`() {
        val trigger = singleKeyTrigger(
            triggerKey(KeyEvent.KEYCODE_A, clickType = ClickType.DOUBLE_PRESS),
        ).copy(doublePressDelay = 600)

        val result = compile(keyMap(0L, trigger))

        assertUserKeyMaps(
            result,
            userKeyMap(
                0UL,
                sequenceTriggerEngine(600.milliseconds) {
                    shortPress(InputRef(0UL), internalDevice)
                    shortPress(InputRef(0UL), internalDevice)
                },
            ),
        )
    }

    @Test
    fun `Overlapping single, long, and double press trigger`() {
        val result = compile(
            keyMap(0L, singleKeyTrigger(triggerKey(KeyEvent.KEYCODE_A))),
            keyMap(
                1L,
                singleKeyTrigger(triggerKey(KeyEvent.KEYCODE_A, clickType = ClickType.LONG_PRESS)),
            ),
            keyMap(
                2L,
                singleKeyTrigger(
                    triggerKey(KeyEvent.KEYCODE_A, clickType = ClickType.DOUBLE_PRESS),
                ),
            ),
        )

        // All share the same input. No imitate key map because a short press is already mapped.
        assertKeyMaps(
            result,
            userKeyMap(0UL, singleKeyTriggerEngine { shortPress(InputRef(0UL), internalDevice) }),
            userKeyMap(
                1UL,
                singleKeyTriggerEngine {
                    longPress(InputRef(0UL), options.longPressDelay, internalDevice)
                },
            ),
            userKeyMap(
                2UL,
                sequenceTriggerEngine(options.doublePressTimeout) {
                    shortPress(InputRef(0UL), internalDevice)
                    shortPress(InputRef(0UL), internalDevice)
                },
            ),
        )
        assertInputRefs(result, EngineInputId.KeyCode(KeyEvent.KEYCODE_A) to InputRef(0UL))
    }

    @Test
    fun `ignore disabled key maps`() {
        val result = compile(
            keyMap(0L, singleKeyTrigger(triggerKey(KeyEvent.KEYCODE_A))).copy(isEnabled = false),
        )

        assertNoKeyMaps(result)
        assertInputRefs(result)
    }

    @Test
    fun `ignore key maps with no actions`() {
        val result = compile(
            keyMap(0L, singleKeyTrigger(triggerKey(KeyEvent.KEYCODE_A)))
                .copy(actionList = emptyList()),
        )

        assertNoKeyMaps(result)
        assertInputRefs(result)
    }

    @Test
    fun `ignore key maps with no trigger`() {
        val result = compile(keyMap(0L, Trigger()))

        assertNoKeyMaps(result)
    }

    @Test
    fun `Expand modifier key triggers into left and right variants`() {
        val result = compile(
            keyMap(
                0L,
                parallelTrigger(
                    triggerKey(KeyEvent.KEYCODE_SHIFT_LEFT),
                    triggerKey(KeyEvent.KEYCODE_A),
                ),
            ),
        )

        assertKeyMaps(
            result,
            userKeyMap(
                0UL,
                comboTriggerEngine {
                    shortPress(InputRef(0UL), internalDevice)
                    shortPress(InputRef(1UL), internalDevice)
                },
                comboTriggerEngine {
                    shortPress(InputRef(2UL), internalDevice)
                    shortPress(InputRef(1UL), internalDevice)
                },
            ),
            imitateInput(1UL, InputRef(0UL), EngineInputId.KeyCode(KeyEvent.KEYCODE_SHIFT_LEFT)),
            imitateInput(2UL, InputRef(2UL), EngineInputId.KeyCode(KeyEvent.KEYCODE_SHIFT_RIGHT)),
        )

        assertInputRefs(
            result,
            EngineInputId.KeyCode(KeyEvent.KEYCODE_SHIFT_LEFT) to InputRef(0UL),
            EngineInputId.KeyCode(KeyEvent.KEYCODE_A) to InputRef(1UL),
            EngineInputId.KeyCode(KeyEvent.KEYCODE_SHIFT_RIGHT) to InputRef(2UL),
        )
    }

    @Test
    fun `Do not expand modifier key triggers into variants that have an explicit key map`() {
        val result = compile(
            keyMap(
                0L,
                parallelTrigger(
                    triggerKey(KeyEvent.KEYCODE_SHIFT_LEFT),
                    triggerKey(KeyEvent.KEYCODE_A),
                ),
            ),
            keyMap(
                1L,
                parallelTrigger(
                    triggerKey(KeyEvent.KEYCODE_SHIFT_RIGHT),
                    triggerKey(KeyEvent.KEYCODE_A),
                ),
            ),
        )

        assertUserKeyMaps(
            result,
            userKeyMap(
                0UL,
                comboTriggerEngine {
                    shortPress(InputRef(0UL), internalDevice)
                    shortPress(InputRef(1UL), internalDevice)
                },
            ),
            userKeyMap(
                1UL,
                comboTriggerEngine {
                    shortPress(InputRef(2UL), internalDevice)
                    shortPress(InputRef(1UL), internalDevice)
                },
            ),
        )
    }

    @Test
    fun `Use scan code inputs for trigger keys detected by scan code`() {
        val trigger = sequenceTrigger(
            // Key event detected by scan code.
            KeyEventTriggerKey(
                keyCode = KeyEvent.KEYCODE_A,
                scanCode = 30,
                device = KeyEventTriggerDevice.Internal,
                clickType = ClickType.SHORT_PRESS,
                detectWithScanCodeUserSetting = true,
            ),
            // Key event with a scan code but detected by key code.
            KeyEventTriggerKey(
                keyCode = KeyEvent.KEYCODE_B,
                scanCode = 48,
                device = KeyEventTriggerDevice.Internal,
                clickType = ClickType.SHORT_PRESS,
            ),
            // Unknown key codes are always detected by scan code.
            KeyEventTriggerKey(
                keyCode = KeyEvent.KEYCODE_UNKNOWN,
                scanCode = 200,
                device = KeyEventTriggerDevice.Internal,
                clickType = ClickType.SHORT_PRESS,
            ),
            // Evdev key detected by scan code.
            EvdevTriggerKey(
                keyCode = KeyEvent.KEYCODE_C,
                scanCode = 46,
                device = evdevDevice,
                detectWithScanCodeUserSetting = true,
            ),
            // Evdev key detected by key code.
            EvdevTriggerKey(
                keyCode = KeyEvent.KEYCODE_D,
                scanCode = 32,
                device = evdevDevice,
            ),
        )

        val result = compile(keyMap(0L, trigger))

        assertInputRefs(
            result,
            EngineInputId.ScanCode(30) to InputRef(0UL),
            EngineInputId.KeyCode(KeyEvent.KEYCODE_B) to InputRef(1UL),
            EngineInputId.ScanCode(200) to InputRef(2UL),
            EngineInputId.ScanCode(46) to InputRef(3UL),
            EngineInputId.KeyCode(KeyEvent.KEYCODE_D) to InputRef(4UL),
        )
        assertDeviceHandles(result, DeviceSelector.EvdevDevice(evdevDevice) to DeviceHandle(2UL))
    }

    @Test
    fun `Vibrate option adds initial vibrate action`() {
        val trigger = singleKeyTrigger(triggerKey(KeyEvent.KEYCODE_A)).copy(vibrate = true)

        val result = compile(keyMap(0L, trigger))

        assertActions(result, defaultVibrateAction, ActionData.GoHome)
    }

    @Test
    fun `Vibrate option with custom effect adds initial vibrate action with that effect`() {
        val effect = VibrateEffect.Predefined(VibrateEffect.PredefinedType.HEAVY_CLICK)
        val trigger = singleKeyTrigger(triggerKey(KeyEvent.KEYCODE_A))
            .copy(vibrate = true, vibrateEffect = effect)

        val result = compile(keyMap(0L, trigger))

        assertActions(result, ActionData.Vibrate(effect), ActionData.GoHome)
    }

    @Test
    fun `Vibrate effect without vibrate option does not add vibrate action`() {
        val trigger = singleKeyTrigger(triggerKey(KeyEvent.KEYCODE_A)).copy(
            vibrate = false,
            vibrateEffect = VibrateEffect.Predefined(VibrateEffect.PredefinedType.HEAVY_CLICK),
        )

        val result = compile(keyMap(0L, trigger))

        assertActions(result, ActionData.GoHome)
    }

    @Test
    fun `Force vibrate adds initial vibrate action to key maps without vibrate option`() {
        val result = compile(
            keyMap(0L, singleKeyTrigger(triggerKey(KeyEvent.KEYCODE_A))),
            options = options.copy(forceVibrate = true),
        )

        assertActions(result, defaultVibrateAction, ActionData.GoHome)
    }

    @Test
    fun `Toast option adds initial toast action`() {
        val trigger = singleKeyTrigger(triggerKey(KeyEvent.KEYCODE_A)).copy(showToast = true)

        val result = compile(keyMap(0L, trigger))

        assertActions(
            result,
            ActionData.Toast(options.toastMessage, ActionData.Toast.Duration.SHORT),
            ActionData.GoHome,
        )
    }

    @Test
    fun `Add key map to imitate short press for long press key map`() {
        val result = compile(
            keyMap(
                0L,
                singleKeyTrigger(triggerKey(KeyEvent.KEYCODE_0, clickType = ClickType.LONG_PRESS)),
            ),
        )

        assertKeyMaps(
            result,
            userKeyMap(
                0UL,
                singleKeyTriggerEngine {
                    longPress(InputRef(0UL), options.longPressDelay, internalDevice)
                },
            ),
            imitateInput(1UL, InputRef(0UL), EngineInputId.KeyCode(KeyEvent.KEYCODE_0)),
        )
        assertDeviceHandles(result)
    }

    @Test
    fun `Add a single imitate key map for multiple key maps on the same trigger and device`() {
        val result = compile(
            keyMap(
                0L,
                singleKeyTrigger(triggerKey(KeyEvent.KEYCODE_A, clickType = ClickType.LONG_PRESS)),
            ),
            keyMap(
                1L,
                singleKeyTrigger(
                    triggerKey(KeyEvent.KEYCODE_A, clickType = ClickType.DOUBLE_PRESS),
                ),
            ),
        )

        assertImitateInputs(
            result,
            imitateInput(2UL, InputRef(0UL), EngineInputId.KeyCode(KeyEvent.KEYCODE_A)),
        )
        assertThat(result.keyMaps.filterIsInstance<CompiledKeyMap.User>(), hasSize(2))
    }

    @Test
    fun `Add imitate key map for each device remapped with the same trigger`() {
        val result = compile(
            keyMap(
                0L,
                singleKeyTrigger(triggerKey(KeyEvent.KEYCODE_A, clickType = ClickType.LONG_PRESS)),
            ),
            keyMap(
                1L,
                singleKeyTrigger(
                    triggerKey(
                        KeyEvent.KEYCODE_A,
                        device = externalDevice,
                        clickType = ClickType.LONG_PRESS,
                    ),
                ),
            ),
        )

        assertImitateInputs(
            result,
            imitateInput(2UL, InputRef(0UL), EngineInputId.KeyCode(KeyEvent.KEYCODE_A)),
            imitateInput(
                3UL,
                InputRef(0UL),
                EngineInputId.KeyCode(KeyEvent.KEYCODE_A),
                device = DeviceHandle(2UL),
            ),
        )
    }

    @Test
    fun `Add a single imitate key map when the same trigger is on a specific device and any device`() {
        val result = compile(
            keyMap(
                0L,
                singleKeyTrigger(triggerKey(KeyEvent.KEYCODE_A, clickType = ClickType.LONG_PRESS)),
            ),
            keyMap(
                1L,
                singleKeyTrigger(
                    triggerKey(
                        KeyEvent.KEYCODE_A,
                        device = KeyEventTriggerDevice.Any,
                        clickType = ClickType.LONG_PRESS,
                    ),
                ),
            ),
        )

        // The any device imitate key map also covers the specific device.
        assertImitateInputs(
            result,
            imitateInput(
                2UL,
                InputRef(0UL),
                EngineInputId.KeyCode(KeyEvent.KEYCODE_A),
                device = null,
            ),
        )
    }

    @Test
    fun `Add key map to imitate short press for double press key map`() {
        val result = compile(
            keyMap(
                0L,
                singleKeyTrigger(
                    triggerKey(KeyEvent.KEYCODE_A, clickType = ClickType.DOUBLE_PRESS),
                ),
            ),
        )

        assertKeyMaps(
            result,
            userKeyMap(
                0UL,
                sequenceTriggerEngine(options.doublePressTimeout) {
                    shortPress(InputRef(0UL), internalDevice)
                    shortPress(InputRef(0UL), internalDevice)
                },
            ),
            imitateInput(1UL, InputRef(0UL), EngineInputId.KeyCode(KeyEvent.KEYCODE_A)),
        )
    }

    @Test
    fun `Add key map to imitate the first key in a sequence trigger`() {
        val result = compile(
            keyMap(
                0L,
                sequenceTrigger(triggerKey(KeyEvent.KEYCODE_A), triggerKey(KeyEvent.KEYCODE_B)),
            ),
        )

        // If the sequence times out after the first key then that key is imitated.
        assertKeyMaps(
            result,
            userKeyMap(
                0UL,
                sequenceTriggerEngine(options.sequenceTriggerTimeout) {
                    shortPress(InputRef(0UL), internalDevice)
                    shortPress(InputRef(1UL), internalDevice)
                },
            ),
            imitateInput(1UL, InputRef(0UL), EngineInputId.KeyCode(KeyEvent.KEYCODE_A)),
        )
    }

    @Test
    fun `Add key map to imitate the first key in a sequence trigger that starts with a long press`() {
        val result = compile(
            keyMap(
                0L,
                sequenceTrigger(
                    triggerKey(KeyEvent.KEYCODE_A, clickType = ClickType.LONG_PRESS),
                    triggerKey(KeyEvent.KEYCODE_B),
                ),
            ),
        )

        assertKeyMaps(
            result,
            userKeyMap(
                0UL,
                sequenceTriggerEngine(options.sequenceTriggerTimeout) {
                    longPress(InputRef(0UL), options.longPressDelay, internalDevice)
                    shortPress(InputRef(1UL), internalDevice)
                },
            ),
            imitateInput(1UL, InputRef(0UL), EngineInputId.KeyCode(KeyEvent.KEYCODE_A)),
        )
    }

    @Test
    fun `Add key map to imitate evdev trigger key with its scan code`() {
        val result = compile(
            keyMap(
                0L,
                singleKeyTrigger(
                    EvdevTriggerKey(
                        keyCode = KeyEvent.KEYCODE_A,
                        scanCode = 30,
                        device = evdevDevice,
                        clickType = ClickType.LONG_PRESS,
                        detectWithScanCodeUserSetting = true,
                    ),
                ),
            ),
        )

        assertImitateInputs(
            result,
            imitateInput(
                1UL,
                InputRef(0UL),
                EngineInputId.ScanCode(30),
                device = DeviceHandle(2UL),
            ),
        )
        assertDeviceHandles(result, DeviceSelector.EvdevDevice(evdevDevice) to DeviceHandle(2UL))
    }

    @Test
    fun `Add key map to imitate key event trigger key detected by scan code`() {
        val result = compile(
            keyMap(
                0L,
                singleKeyTrigger(
                    KeyEventTriggerKey(
                        keyCode = KeyEvent.KEYCODE_A,
                        scanCode = 30,
                        device = KeyEventTriggerDevice.Internal,
                        clickType = ClickType.LONG_PRESS,
                        detectWithScanCodeUserSetting = true,
                    ),
                ),
            ),
        )

        // The imitate key map is triggered by the scan code input.
        assertImitateInputs(
            result,
            imitateInput(1UL, InputRef(0UL), EngineInputId.ScanCode(30)),
        )
        assertInputRefs(result, EngineInputId.ScanCode(30) to InputRef(0UL))
    }

    @Test
    fun `Add key map to imitate the first key in a fixed order combo trigger`() {
        val result = compile(
            keyMap(
                0L,
                parallelTrigger(triggerKey(KeyEvent.KEYCODE_A), triggerKey(KeyEvent.KEYCODE_B)),
            ),
        )

        assertKeyMaps(
            result,
            userKeyMap(
                0UL,
                comboTriggerEngine {
                    shortPress(InputRef(0UL), internalDevice)
                    shortPress(InputRef(1UL), internalDevice)
                },
            ),
            imitateInput(1UL, InputRef(0UL), EngineInputId.KeyCode(KeyEvent.KEYCODE_A)),
        )
    }

    @Test
    fun `Add key map to imitate every key of a long press any order combo trigger`() {
        val result = compile(
            keyMap(
                0L,
                anyOrderParallelTrigger(
                    triggerKey(KeyEvent.KEYCODE_A, clickType = ClickType.LONG_PRESS),
                    triggerKey(KeyEvent.KEYCODE_B, clickType = ClickType.LONG_PRESS),
                ),
            ),
        )

        assertImitateInputs(
            result,
            imitateInput(1UL, InputRef(0UL), EngineInputId.KeyCode(KeyEvent.KEYCODE_A)),
            imitateInput(2UL, InputRef(1UL), EngineInputId.KeyCode(KeyEvent.KEYCODE_B)),
        )
    }

    @Test
    fun `Do not imitate passthrough keys for long press single key trigger`() {
        val result = compile(
            keyMap(
                0L,
                singleKeyTrigger(
                    triggerKey(
                        KeyEvent.KEYCODE_0,
                        clickType = ClickType.LONG_PRESS,
                        consume = false,
                    ),
                ),
            ),
        )

        assertNoImitateInputs(result)
    }

    @Test
    fun `Do not imitate passthrough keys for double press single key trigger`() {
        val result = compile(
            keyMap(
                0L,
                singleKeyTrigger(
                    triggerKey(
                        KeyEvent.KEYCODE_A,
                        clickType = ClickType.DOUBLE_PRESS,
                        consume = false,
                    ),
                ),
            ),
        )

        assertNoImitateInputs(result)
    }

    @Test
    fun `Do not imitate passthrough keys in combo trigger`() {
        val result = compile(
            keyMap(
                0L,
                parallelTrigger(
                    triggerKey(KeyEvent.KEYCODE_A, consume = false),
                    triggerKey(KeyEvent.KEYCODE_B, consume = false),
                ),
            ),
        )

        assertNoImitateInputs(result)
    }

    @Test
    fun `Do not imitate passthrough keys in sequence trigger`() {
        val result = compile(
            keyMap(
                0L,
                sequenceTrigger(
                    triggerKey(KeyEvent.KEYCODE_A, consume = false),
                    triggerKey(KeyEvent.KEYCODE_B, consume = false),
                ),
            ),
        )

        assertNoImitateInputs(result)
    }
}
