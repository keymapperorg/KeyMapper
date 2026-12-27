package io.github.sds100.keymapper.base.keymapengine

import android.view.KeyEvent
import io.github.sds100.keymapper.base.actions.Action
import io.github.sds100.keymapper.base.actions.ActionData
import io.github.sds100.keymapper.base.keymaps.ClickType
import io.github.sds100.keymapper.base.keymaps.KeyMap
import io.github.sds100.keymapper.base.trigger.EvdevTriggerKey
import io.github.sds100.keymapper.base.trigger.KeyEventTriggerDevice
import io.github.sds100.keymapper.base.trigger.KeyEventTriggerKey
import io.github.sds100.keymapper.base.trigger.TriggerKey
import io.github.sds100.keymapper.base.utils.parallelTrigger
import io.github.sds100.keymapper.base.utils.singleKeyTrigger
import io.github.sds100.keymapper.common.models.EvdevDeviceInfo
import org.hamcrest.MatcherAssert.assertThat
import org.hamcrest.Matchers.contains
import org.hamcrest.Matchers.containsInAnyOrder
import org.hamcrest.Matchers.hasSize
import org.hamcrest.Matchers.`is`
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.mockito.MockedStatic
import org.mockito.Mockito.mockStatic

class PermuteModifierKeyTriggerTest {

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

    @Test
    fun `no keys returns one empty trigger`() {
        val result = KeyMapCompiler(emptyList()).permuteModifierKeyTrigger(emptyList())

        assertThat(result, `is`(listOf(emptyList())))
    }

    @Test
    fun `non modifier keys are not permuted`() {
        val keys = listOf(key(KeyEvent.KEYCODE_A), key(KeyEvent.KEYCODE_B))

        val result = KeyMapCompiler(emptyList()).permuteModifierKeyTrigger(keys)

        assertThat(result, contains(keys))
    }

    @Test
    fun `each left modifier also accepts right modifier`() {
        val pairs = listOf(
            KeyEvent.KEYCODE_SHIFT_LEFT to KeyEvent.KEYCODE_SHIFT_RIGHT,
            KeyEvent.KEYCODE_CTRL_LEFT to KeyEvent.KEYCODE_CTRL_RIGHT,
            KeyEvent.KEYCODE_ALT_LEFT to KeyEvent.KEYCODE_ALT_RIGHT,
            KeyEvent.KEYCODE_META_LEFT to KeyEvent.KEYCODE_META_RIGHT,
        )

        for ((left, right) in pairs) {
            val result = KeyMapCompiler(emptyList()).permuteModifierKeyTrigger(listOf(key(left)))

            assertThat(result, contains(listOf(key(left)), listOf(key(right))))
        }
    }

    @Test
    fun `right modifier also accepts left modifier`() {
        val result = KeyMapCompiler(emptyList()).permuteModifierKeyTrigger(
            listOf(key(KeyEvent.KEYCODE_CTRL_RIGHT)),
        )

        assertThat(
            result,
            contains(
                listOf(key(KeyEvent.KEYCODE_CTRL_RIGHT)),
                listOf(key(KeyEvent.KEYCODE_CTRL_LEFT)),
            ),
        )
    }

    @Test
    fun `modifier and normal key keeps key order`() {
        val result = KeyMapCompiler(emptyList()).permuteModifierKeyTrigger(
            listOf(
                key(KeyEvent.KEYCODE_A),
                key(KeyEvent.KEYCODE_SHIFT_LEFT),
                key(KeyEvent.KEYCODE_B),
            ),
        )

        assertThat(
            result,
            contains(
                listOf(
                    key(KeyEvent.KEYCODE_A),
                    key(KeyEvent.KEYCODE_SHIFT_LEFT),
                    key(KeyEvent.KEYCODE_B),
                ),
                listOf(
                    key(KeyEvent.KEYCODE_A),
                    key(KeyEvent.KEYCODE_SHIFT_RIGHT),
                    key(KeyEvent.KEYCODE_B),
                ),
            ),
        )
    }

    @Test
    fun `multiple modifiers produce every combination`() {
        val result = KeyMapCompiler(emptyList()).permuteModifierKeyTrigger(
            listOf(
                key(KeyEvent.KEYCODE_CTRL_LEFT),
                key(KeyEvent.KEYCODE_SHIFT_LEFT),
                key(KeyEvent.KEYCODE_A),
            ),
        )

        assertThat(
            result,
            containsInAnyOrder(
                listOf(
                    key(KeyEvent.KEYCODE_CTRL_LEFT),
                    key(KeyEvent.KEYCODE_SHIFT_LEFT),
                    key(KeyEvent.KEYCODE_A),
                ),
                listOf(
                    key(KeyEvent.KEYCODE_CTRL_LEFT),
                    key(KeyEvent.KEYCODE_SHIFT_RIGHT),
                    key(KeyEvent.KEYCODE_A),
                ),
                listOf(
                    key(KeyEvent.KEYCODE_CTRL_RIGHT),
                    key(KeyEvent.KEYCODE_SHIFT_LEFT),
                    key(KeyEvent.KEYCODE_A),
                ),
                listOf(
                    key(KeyEvent.KEYCODE_CTRL_RIGHT),
                    key(KeyEvent.KEYCODE_SHIFT_RIGHT),
                    key(KeyEvent.KEYCODE_A),
                ),
            ),
        )
    }

    @Test
    fun `original trigger is the first permutation`() {
        val keys = listOf(key(KeyEvent.KEYCODE_SHIFT_RIGHT), key(KeyEvent.KEYCODE_ALT_LEFT))

        val result = KeyMapCompiler(emptyList()).permuteModifierKeyTrigger(keys)

        assertThat(result, hasSize(4))
        assertThat(result.first(), `is`(keys))
    }

    @Test
    fun `same modifier twice is permuted independently`() {
        val result = KeyMapCompiler(emptyList()).permuteModifierKeyTrigger(
            listOf(key(KeyEvent.KEYCODE_SHIFT_LEFT), key(KeyEvent.KEYCODE_SHIFT_LEFT)),
        )

        assertThat(
            result,
            containsInAnyOrder(
                listOf(key(KeyEvent.KEYCODE_SHIFT_LEFT), key(KeyEvent.KEYCODE_SHIFT_LEFT)),
                listOf(key(KeyEvent.KEYCODE_SHIFT_LEFT), key(KeyEvent.KEYCODE_SHIFT_RIGHT)),
                listOf(key(KeyEvent.KEYCODE_SHIFT_RIGHT), key(KeyEvent.KEYCODE_SHIFT_LEFT)),
                listOf(key(KeyEvent.KEYCODE_SHIFT_RIGHT), key(KeyEvent.KEYCODE_SHIFT_RIGHT)),
            ),
        )
    }

    @Test
    fun `key event modifier detected by scan code is not permuted`() {
        val keys = listOf(
            key(KeyEvent.KEYCODE_SHIFT_LEFT, scanCode = 42, detectWithScanCode = true),
            key(KeyEvent.KEYCODE_A),
        )

        val result = KeyMapCompiler(emptyList()).permuteModifierKeyTrigger(keys)

        assertThat(result, contains(keys))
    }

    @Test
    fun `key event modifier with scan code but detected by key code is permuted`() {
        val result = KeyMapCompiler(emptyList()).permuteModifierKeyTrigger(
            listOf(key(KeyEvent.KEYCODE_SHIFT_LEFT, scanCode = 42)),
        )

        assertThat(
            result,
            contains(
                listOf(key(KeyEvent.KEYCODE_SHIFT_LEFT, scanCode = 42)),
                listOf(key(KeyEvent.KEYCODE_SHIFT_RIGHT, scanCode = 42)),
            ),
        )
    }

    @Test
    fun `only modifiers detected by key code are permuted`() {
        val scanCodeCtrl = key(KeyEvent.KEYCODE_CTRL_LEFT, scanCode = 29, detectWithScanCode = true)

        val result = KeyMapCompiler(emptyList()).permuteModifierKeyTrigger(
            listOf(scanCodeCtrl, key(KeyEvent.KEYCODE_SHIFT_LEFT)),
        )

        assertThat(
            result,
            contains(
                listOf(scanCodeCtrl, key(KeyEvent.KEYCODE_SHIFT_LEFT)),
                listOf(scanCodeCtrl, key(KeyEvent.KEYCODE_SHIFT_RIGHT)),
            ),
        )
    }

    @Test
    fun `evdev modifier detected by key code is permuted`() {
        val result = KeyMapCompiler(emptyList()).permuteModifierKeyTrigger(
            listOf(evdevKey(KeyEvent.KEYCODE_ALT_LEFT, scanCode = 56)),
        )

        assertThat(
            result,
            contains(
                listOf(evdevKey(KeyEvent.KEYCODE_ALT_LEFT, scanCode = 56)),
                listOf(evdevKey(KeyEvent.KEYCODE_ALT_RIGHT, scanCode = 56)),
            ),
        )
    }

    @Test
    fun `evdev modifier detected by scan code is not permuted`() {
        val keys =
            listOf(evdevKey(KeyEvent.KEYCODE_ALT_LEFT, scanCode = 56, detectWithScanCode = true))

        val result = KeyMapCompiler(emptyList()).permuteModifierKeyTrigger(keys)

        assertThat(result, contains(keys))
    }

    @Test
    fun `do not expand into a variant that has an explicit key map`() {
        val compiler = KeyMapCompiler(
            listOf(keyMap(key(KeyEvent.KEYCODE_SHIFT_RIGHT), key(KeyEvent.KEYCODE_A))),
        )

        val keys = listOf(key(KeyEvent.KEYCODE_SHIFT_LEFT), key(KeyEvent.KEYCODE_A))
        val result = compiler.permuteModifierKeyTrigger(keys)

        assertThat(result, contains(keys))
    }

    @Test
    fun `explicit key maps block their variants in both directions`() {
        val shiftLeft = listOf(key(KeyEvent.KEYCODE_SHIFT_LEFT), key(KeyEvent.KEYCODE_A))
        val shiftRight = listOf(key(KeyEvent.KEYCODE_SHIFT_RIGHT), key(KeyEvent.KEYCODE_A))

        val compiler = KeyMapCompiler(
            listOf(keyMap(*shiftLeft.toTypedArray()), keyMap(*shiftRight.toTypedArray())),
        )

        assertThat(compiler.permuteModifierKeyTrigger(shiftLeft), contains(shiftLeft))
        assertThat(compiler.permuteModifierKeyTrigger(shiftRight), contains(shiftRight))
    }

    @Test
    fun `only the variant with an explicit key map is removed from multiple modifiers`() {
        val compiler = KeyMapCompiler(
            listOf(
                keyMap(
                    key(KeyEvent.KEYCODE_CTRL_RIGHT),
                    key(KeyEvent.KEYCODE_SHIFT_RIGHT),
                    key(KeyEvent.KEYCODE_A),
                ),
            ),
        )

        val result = compiler.permuteModifierKeyTrigger(
            listOf(
                key(KeyEvent.KEYCODE_CTRL_LEFT),
                key(KeyEvent.KEYCODE_SHIFT_LEFT),
                key(KeyEvent.KEYCODE_A),
            ),
        )

        assertThat(
            result,
            containsInAnyOrder(
                listOf(
                    key(KeyEvent.KEYCODE_CTRL_LEFT),
                    key(KeyEvent.KEYCODE_SHIFT_LEFT),
                    key(KeyEvent.KEYCODE_A),
                ),
                listOf(
                    key(KeyEvent.KEYCODE_CTRL_LEFT),
                    key(KeyEvent.KEYCODE_SHIFT_RIGHT),
                    key(KeyEvent.KEYCODE_A),
                ),
                listOf(
                    key(KeyEvent.KEYCODE_CTRL_RIGHT),
                    key(KeyEvent.KEYCODE_SHIFT_LEFT),
                    key(KeyEvent.KEYCODE_A),
                ),
            ),
        )
    }

    @Test
    fun `explicit key map matches variant even if the key uids differ`() {
        val compiler = KeyMapCompiler(
            listOf(
                keyMap(
                    key(KeyEvent.KEYCODE_SHIFT_RIGHT, uid = "other_1"),
                    key(KeyEvent.KEYCODE_A, uid = "other_2"),
                ),
            ),
        )

        val keys = listOf(key(KeyEvent.KEYCODE_SHIFT_LEFT), key(KeyEvent.KEYCODE_A))
        val result = compiler.permuteModifierKeyTrigger(keys)

        assertThat(result, contains(keys))
    }

    @Test
    fun `explicit key map with keys in a different order does not block the variant`() {
        val compiler = KeyMapCompiler(
            listOf(keyMap(key(KeyEvent.KEYCODE_A), key(KeyEvent.KEYCODE_SHIFT_RIGHT))),
        )

        val result = compiler.permuteModifierKeyTrigger(
            listOf(key(KeyEvent.KEYCODE_SHIFT_LEFT), key(KeyEvent.KEYCODE_A)),
        )

        assertThat(
            result,
            contains(
                listOf(key(KeyEvent.KEYCODE_SHIFT_LEFT), key(KeyEvent.KEYCODE_A)),
                listOf(key(KeyEvent.KEYCODE_SHIFT_RIGHT), key(KeyEvent.KEYCODE_A)),
            ),
        )
    }

    @Test
    fun `explicit key map with a different non modifier key does not block the variant`() {
        val compiler = KeyMapCompiler(
            listOf(keyMap(key(KeyEvent.KEYCODE_SHIFT_RIGHT), key(KeyEvent.KEYCODE_B))),
        )

        val result = compiler.permuteModifierKeyTrigger(
            listOf(key(KeyEvent.KEYCODE_SHIFT_LEFT), key(KeyEvent.KEYCODE_A)),
        )

        assertThat(
            result,
            contains(
                listOf(key(KeyEvent.KEYCODE_SHIFT_LEFT), key(KeyEvent.KEYCODE_A)),
                listOf(key(KeyEvent.KEYCODE_SHIFT_RIGHT), key(KeyEvent.KEYCODE_A)),
            ),
        )
    }

    @Test
    fun `explicit key map with a different click type does not block the variant`() {
        val compiler = KeyMapCompiler(
            listOf(
                keyMap(
                    key(KeyEvent.KEYCODE_SHIFT_RIGHT),
                    key(KeyEvent.KEYCODE_A, clickType = ClickType.LONG_PRESS),
                ),
            ),
        )

        val result = compiler.permuteModifierKeyTrigger(
            listOf(key(KeyEvent.KEYCODE_SHIFT_LEFT), key(KeyEvent.KEYCODE_A)),
        )

        assertThat(
            result,
            contains(
                listOf(key(KeyEvent.KEYCODE_SHIFT_LEFT), key(KeyEvent.KEYCODE_A)),
                listOf(key(KeyEvent.KEYCODE_SHIFT_RIGHT), key(KeyEvent.KEYCODE_A)),
            ),
        )
    }

    @Test
    fun `explicit key map on a different device does not block the variant`() {
        val compiler = KeyMapCompiler(
            listOf(
                keyMap(
                    key(KeyEvent.KEYCODE_SHIFT_RIGHT, device = KeyEventTriggerDevice.Any),
                    key(KeyEvent.KEYCODE_A, device = KeyEventTriggerDevice.Any),
                ),
            ),
        )

        val result = compiler.permuteModifierKeyTrigger(
            listOf(key(KeyEvent.KEYCODE_SHIFT_LEFT), key(KeyEvent.KEYCODE_A)),
        )

        assertThat(
            result,
            contains(
                listOf(key(KeyEvent.KEYCODE_SHIFT_LEFT), key(KeyEvent.KEYCODE_A)),
                listOf(key(KeyEvent.KEYCODE_SHIFT_RIGHT), key(KeyEvent.KEYCODE_A)),
            ),
        )
    }

    @Test
    fun `disabled explicit key map does not block the variant`() {
        val compiler = KeyMapCompiler(
            listOf(
                keyMap(key(KeyEvent.KEYCODE_SHIFT_RIGHT), key(KeyEvent.KEYCODE_A))
                    .copy(isEnabled = false),
            ),
        )

        val result = compiler.permuteModifierKeyTrigger(
            listOf(key(KeyEvent.KEYCODE_SHIFT_LEFT), key(KeyEvent.KEYCODE_A)),
        )

        assertThat(
            result,
            contains(
                listOf(key(KeyEvent.KEYCODE_SHIFT_LEFT), key(KeyEvent.KEYCODE_A)),
                listOf(key(KeyEvent.KEYCODE_SHIFT_RIGHT), key(KeyEvent.KEYCODE_A)),
            ),
        )
    }

    @Test
    fun `explicit evdev key map blocks the evdev variant`() {
        val compiler = KeyMapCompiler(
            listOf(keyMap(evdevKey(KeyEvent.KEYCODE_ALT_RIGHT, scanCode = 100))),
        )

        val keys = listOf(evdevKey(KeyEvent.KEYCODE_ALT_LEFT, scanCode = 56))
        val result = compiler.permuteModifierKeyTrigger(keys)

        assertThat(result, contains(keys))
    }

    private fun keyMap(vararg keys: TriggerKey): KeyMap {
        val trigger = if (keys.size == 1) {
            singleKeyTrigger(keys.single())
        } else {
            parallelTrigger(*keys)
        }

        return KeyMap(
            dbId = 1L,
            trigger = trigger,
            actionList = listOf(Action(data = ActionData.GoHome)),
        )
    }

    private fun key(
        keyCode: Int,
        scanCode: Int? = null,
        detectWithScanCode: Boolean = false,
        uid: String = "key",
        device: KeyEventTriggerDevice = KeyEventTriggerDevice.Internal,
        clickType: ClickType = ClickType.SHORT_PRESS,
    ): KeyEventTriggerKey {
        return KeyEventTriggerKey(
            uid = uid,
            keyCode = keyCode,
            device = device,
            clickType = clickType,
            scanCode = scanCode,
            detectWithScanCodeUserSetting = detectWithScanCode,
        )
    }

    private fun evdevKey(
        keyCode: Int,
        scanCode: Int,
        detectWithScanCode: Boolean = false,
    ): EvdevTriggerKey {
        return EvdevTriggerKey(
            uid = "evdev",
            keyCode = keyCode,
            scanCode = scanCode,
            device = EvdevDeviceInfo(name = "Keyboard", bus = 0, vendor = 1, product = 2),
            detectWithScanCodeUserSetting = detectWithScanCode,
        )
    }
}
