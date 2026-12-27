package io.github.sds100.keymapper.base.keymapengine

import io.github.sds100.keymapper.keymapengine.DeviceHandle
import io.github.sds100.keymapper.keymapengine.InputRef
import io.github.sds100.keymapper.keymapengine.KeyMapEngine
import io.github.sds100.keymapper.keymapengine.KeyMapEngineCallback
import io.github.sds100.keymapper.keymapengine.KeyMapId
import org.hamcrest.MatcherAssert.assertThat
import org.hamcrest.Matchers.`is`
import org.junit.After
import org.junit.Before
import org.junit.Test

class KeyMapEngineIntegrationTest {
    // TODO make this a test harness and split it up into separate files for different category of tests

    private val keyMapId = KeyMapId(0UL)
    private val input = InputRef(1UL)
    private val device = DeviceHandle(2UL)

    private val events: MutableList<String> = mutableListOf()

    private val callback = object : KeyMapEngineCallback {
        override fun onActivateKeyMap(id: KeyMapId) {
            events.add("activate ${id.id}")
        }

        override fun onDeactivateKeyMap(id: KeyMapId) {
            events.add("deactivate ${id.id}")
        }

        override fun areConditionsSatisfied(keyMap: KeyMapId): Boolean {
            return true
        }
    }

    @Before
    fun setUp() {
        KeyMapEngine.init(callback)
    }

    @After
    fun tearDown() {
        KeyMapEngine.destroyForTesting()
    }

    @Test
    fun `short press activates key map until released`() {
        val trigger = singleKeyTriggerEngine { shortPress(input) }
        KeyMapEngine.setKeyMaps(mapOf(keyMapId to listOf(trigger)))

        assertThat(KeyMapEngine.onInputDown(input, device), `is`(true))
        assertThat(events, `is`(listOf("activate 0")))

        assertThat(KeyMapEngine.onInputUp(input, device), `is`(true))
        assertThat(events, `is`(listOf("activate 0", "deactivate 0")))
    }
}
