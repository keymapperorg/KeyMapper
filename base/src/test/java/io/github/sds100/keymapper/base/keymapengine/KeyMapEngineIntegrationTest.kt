package io.github.sds100.keymapper.base.keymapengine

import android.view.InputDevice
import android.view.KeyEvent
import androidx.arch.core.executor.testing.InstantTaskExecutorRule
import io.github.sds100.keymapper.base.actions.Action
import io.github.sds100.keymapper.base.actions.ActionData
import io.github.sds100.keymapper.base.actions.ActionErrorSnapshot
import io.github.sds100.keymapper.base.actions.PerformActionTriggerDevice
import io.github.sds100.keymapper.base.actions.PerformActionsUseCase
import io.github.sds100.keymapper.base.detection.DetectKeyMapModel
import io.github.sds100.keymapper.base.input.InputEventDetectionSource
import io.github.sds100.keymapper.base.keymaps.ClickType
import io.github.sds100.keymapper.base.keymaps.KeyMap
import io.github.sds100.keymapper.base.trigger.KeyEventTriggerDevice
import io.github.sds100.keymapper.base.trigger.KeyEventTriggerKey
import io.github.sds100.keymapper.base.trigger.TriggerKey
import io.github.sds100.keymapper.base.utils.singleKeyTrigger
import io.github.sds100.keymapper.base.utils.triggerKey
import io.github.sds100.keymapper.common.utils.InputDeviceInfo
import io.github.sds100.keymapper.common.utils.KMError
import io.github.sds100.keymapper.keymapengine.KeyMapEngine
import io.github.sds100.keymapper.system.camera.CameraLens
import io.github.sds100.keymapper.system.inputevents.KMKeyEvent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.mockito.MockedStatic
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify

@OptIn(ExperimentalCoroutinesApi::class)
class KeyMapEngineIntegrationTest {
    // TODO make this a test harness and split it up into separate files for different category of tests

    companion object {
        private val FAKE_INTERNAL_DEVICE = InputDeviceInfo(
            descriptor = "volume_keys",
            name = "Volume keys",
            id = 0,
            isExternal = false,
            isGameController = false,
            sources = InputDevice.SOURCE_UNKNOWN,
        )

        private const val FAKE_PACKAGE_NAME = "test_package"

        private const val LONG_PRESS_DELAY = 500L
        private const val DOUBLE_PRESS_DELAY = 300L
        private const val FORCE_VIBRATE = false
        private const val REPEAT_RATE = 50L
        private const val REPEAT_DELAY = 400L
        private const val SEQUENCE_TRIGGER_TIMEOUT = 2000L
        private const val VIBRATION_DURATION = 100L
        private const val HOLD_DOWN_DURATION = 1000L

        private val TEST_ACTION: Action = Action(
            data = ActionData.Flashlight.Toggle(CameraLens.BACK, strengthPercent = null),
        )

        private val TEST_ACTION_2: Action = Action(
            data = ActionData.App(FAKE_PACKAGE_NAME),
        )
    }

    @get:Rule
    var instantExecutorRule = InstantTaskExecutorRule()

    private val testDispatcher = UnconfinedTestDispatcher()
    private val testScope = TestScope(testDispatcher)

    private lateinit var orchestrator: KeyMapEngineOrchestrator
    private lateinit var performActionsUseCase: PerformActionsUseCase
    private lateinit var mockedKeyEvent: MockedStatic<KeyEvent>

    @Before
    fun setUp() {

        performActionsUseCase = mock {
            MutableStateFlow(REPEAT_DELAY).apply {
                on { defaultRepeatDelay } doReturn this
            }

            MutableStateFlow(REPEAT_RATE).apply {
                on { defaultRepeatRate } doReturn this
            }

            MutableStateFlow(HOLD_DOWN_DURATION).apply {
                on { defaultHoldDownDuration } doReturn this
            }

            on { getErrorSnapshot() } doReturn object : ActionErrorSnapshot {
                override fun getError(action: ActionData): KMError? = null
                override fun getErrors(actions: List<ActionData>): Map<ActionData, KMError?> {
                    return emptyMap()
                }
            }
        }

        orchestrator = KeyMapEngineOrchestrator()
    }

    @After
    fun tearDown() {
        KeyMapEngine.destroyForTesting()
    }

    private fun loadKeyMaps(vararg keyMap: KeyMap) {
        mockedKeyEvent = mockStatic(KeyEvent::class.java)
        mockedKeyEvent.`when`<Int> { KeyEvent.getMaxKeyCode() }.thenReturn(1000)

        orchestrator.setKeyMaps(keyMap.map { DetectKeyMapModel(it) })
    }

    private fun loadKeyMaps(vararg keyMap: DetectKeyMapModel) {
        orchestrator.setKeyMaps(keyMap.toList())
    }

    @Test
    fun shortPressTriggerLongPressTrigger_holdDown_onlyDetectLongPressTrigger() =
        runTest(testDispatcher) {
            // GIVEN
            val shortPressTrigger = singleKeyTrigger(triggerKey(KeyEvent.KEYCODE_VOLUME_DOWN))
            val longPressTrigger = singleKeyTrigger(
                triggerKey(
                    KeyEvent.KEYCODE_VOLUME_DOWN,
                    clickType = ClickType.LONG_PRESS,
                ),
            )

            loadKeyMaps(
                KeyMap(0, trigger = shortPressTrigger, actionList = listOf(TEST_ACTION)),
                KeyMap(1, trigger = longPressTrigger, actionList = listOf(TEST_ACTION_2)),
            )

            mockTriggerKeyInput(
                triggerKey(KeyEvent.KEYCODE_VOLUME_DOWN, clickType = ClickType.LONG_PRESS),
            )
            advanceUntilIdle()

            // THEN
            // the first action performed shouldn't be the short press action
            verify(
                performActionsUseCase,
                times(1),
            ).perform(TEST_ACTION_2.data, device = PerformActionTriggerDevice.AndroidDevice(0))

            // WHEN
            // rerun the test to see if the short press trigger action is performed correctly.
            mockTriggerKeyInput(triggerKey(KeyEvent.KEYCODE_VOLUME_DOWN))

            // THEN
            // the first action performed shouldn't be the short press action
            verify(
                performActionsUseCase,
                times(1),
            ).perform(TEST_ACTION.data, device = PerformActionTriggerDevice.AndroidDevice(0))
        }

    private suspend fun mockTriggerKeyInput(key: TriggerKey, delay: Long? = null) {
        if (key !is KeyEventTriggerKey) {
            throw IllegalArgumentException("Key must be a KeyEventTriggerKey")
        }

        val inputDevice = triggerKeyDeviceToInputDevice(key.device)
        val pressDuration: Long = delay ?: when (key.clickType) {
            ClickType.LONG_PRESS -> LONG_PRESS_DELAY + 100L
            else -> 50L
        }

        inputKeyEvent(key.keyCode, KeyEvent.ACTION_DOWN, inputDevice)

        when (key.clickType) {
            ClickType.SHORT_PRESS -> {
                delay(pressDuration)
                inputKeyEvent(key.keyCode, KeyEvent.ACTION_UP, inputDevice)
            }

            ClickType.LONG_PRESS -> {
                delay(pressDuration)
                inputKeyEvent(key.keyCode, KeyEvent.ACTION_UP, inputDevice)
            }

            ClickType.DOUBLE_PRESS -> {
                delay(pressDuration)
                inputKeyEvent(key.keyCode, KeyEvent.ACTION_UP, inputDevice)
                delay(pressDuration)

                inputKeyEvent(key.keyCode, KeyEvent.ACTION_DOWN, inputDevice)
                delay(pressDuration)
                inputKeyEvent(key.keyCode, KeyEvent.ACTION_UP, inputDevice)
            }
        }
    }


    private fun triggerKeyDeviceToInputDevice(
        device: KeyEventTriggerDevice,
        deviceId: Int = 0,
        isGameController: Boolean = false,
    ): InputDeviceInfo = when (device) {
        KeyEventTriggerDevice.Any -> InputDeviceInfo(
            descriptor = "any_device",
            name = "any_device_name",
            isExternal = false,
            id = deviceId,
            isGameController = isGameController,
            sources = if (isGameController) {
                InputDevice.SOURCE_GAMEPAD
            } else {
                InputDevice.SOURCE_KEYBOARD
            },
        )

        is KeyEventTriggerDevice.External -> InputDeviceInfo(
            descriptor = device.descriptor,
            name = "device_name",
            isExternal = true,
            id = deviceId,
            isGameController = isGameController,
            sources = if (isGameController) {
                InputDevice.SOURCE_GAMEPAD
            } else {
                InputDevice.SOURCE_KEYBOARD
            },
        )

        KeyEventTriggerDevice.Internal -> InputDeviceInfo(
            descriptor = "internal_device",
            name = "internal_device_name",
            isExternal = false,
            id = deviceId,
            isGameController = isGameController,
            sources = if (isGameController) {
                InputDevice.SOURCE_GAMEPAD
            } else {
                InputDevice.SOURCE_KEYBOARD
            },
        )
    }

    private fun inputKeyEvent(
        keyCode: Int,
        action: Int,
        device: InputDeviceInfo = FAKE_INTERNAL_DEVICE,
        metaState: Int? = null,
        scanCode: Int = 0,
        repeatCount: Int = 0,
    ): Boolean = orchestrator.onInputEvent(
        KMKeyEvent(
            keyCode = keyCode,
            action = action,
            metaState = metaState ?: 0,
            scanCode = scanCode,
            device = device,
            repeatCount = repeatCount,
            source = 0,
            eventTime = System.currentTimeMillis(),
        ),
        InputEventDetectionSource.ACCESSIBILITY_SERVICE,
    )
}
