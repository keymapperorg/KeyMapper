package io.github.sds100.keymapper.keymapengine

import io.github.sds100.keymapper.keymapengine.proto.KeyMapEngineProto

internal object KeyMapProtoMapper {
    fun toProto(keyMaps: Map<KeyMapId, List<TriggerEngine>>): KeyMapEngineProto.KeyMapList {
        return KeyMapEngineProto.KeyMapList.newBuilder()
            .addAllKeyMaps(
                keyMaps.map { (id, triggers) ->
                    KeyMapEngineProto.KeyMap.newBuilder()
                        .setId(id.id.toLong())
                        .addAllTriggers(triggers.map(::toProto))
                        .build()
                },
            )
            .build()
    }

    private fun toProto(trigger: TriggerEngine): KeyMapEngineProto.Trigger {
        val builder = KeyMapEngineProto.Trigger.newBuilder()
            .addAllInputs(trigger.inputs.map(::toProto))

        when (val mode = trigger.mode) {
            is TriggerEngine.Mode.Combo -> builder.setCombo(
                KeyMapEngineProto.ComboMode.newBuilder().setAnyOrder(mode.anyOrder),
            )

            // An infinite duration becomes Long.MAX_VALUE.
            is TriggerEngine.Mode.Sequence -> builder.setSequence(
                KeyMapEngineProto.SequenceMode.newBuilder()
                    .setTimeoutMs(mode.timeout.inWholeMilliseconds),
            )
        }

        return builder.build()
    }

    private fun toProto(input: TriggerEngine.Input): KeyMapEngineProto.TriggerInput {
        val builder = KeyMapEngineProto.TriggerInput.newBuilder()
            .setInput(input.input.id.toLong())
            .setHoldDurationMs(input.holdDuration.inWholeMilliseconds)
            .setPassthrough(input.passthrough)

        // Leave it unset if any device should match.
        input.device?.let { builder.setDevice(it.id.toLong()) }

        return builder.build()
    }
}
