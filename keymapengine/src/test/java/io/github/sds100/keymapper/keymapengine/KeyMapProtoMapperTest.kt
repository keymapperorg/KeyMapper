package io.github.sds100.keymapper.keymapengine

import io.github.sds100.keymapper.keymapengine.proto.KeyMapEngineProto
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyMapProtoMapperTest {

    @Test
    fun `encode key maps`() {
        val keyMaps = mapOf(
            KeyMapId(ULong.MAX_VALUE) to listOf(
                TriggerEngine(
                    inputs = listOf(
                        TriggerEngine.Input(
                            input = InputRef(5UL),
                            device = DeviceHandle(0UL),
                            holdDuration = 500.milliseconds,
                            passthrough = true,
                        ),
                        TriggerEngine.Input(input = InputRef(6UL), device = null),
                    ),
                    mode = TriggerEngine.Mode.Combo(anyOrder = true),
                ),
                TriggerEngine(
                    inputs = listOf(TriggerEngine.Input(input = InputRef(7UL))),
                    mode = TriggerEngine.Mode.Sequence(timeout = Duration.INFINITE),
                ),
            ),
        )

        val bytes = KeyMapProtoMapper.toProto(keyMaps).toByteArray()
        val keyMap = KeyMapEngineProto.KeyMapList.parseFrom(bytes).keyMapsList.single()

        assertEquals(ULong.MAX_VALUE, keyMap.id.toULong())

        val (combo, sequence) = keyMap.triggersList
        val (firstInput, secondInput) = combo.inputsList

        assertTrue(combo.combo.anyOrder)
        assertEquals(5L, firstInput.input)
        assertTrue(firstInput.hasDevice())
        assertEquals(0L, firstInput.device)
        assertEquals(500L, firstInput.holdDurationMs)
        assertTrue(firstInput.passthrough)

        assertEquals(6L, secondInput.input)
        assertFalse(secondInput.hasDevice())
        assertFalse(secondInput.passthrough)

        assertTrue(sequence.hasSequence())
        assertEquals(Long.MAX_VALUE, sequence.sequence.timeoutMs)
    }
}
