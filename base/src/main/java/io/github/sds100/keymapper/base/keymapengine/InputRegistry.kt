package io.github.sds100.keymapper.base.keymapengine

import io.github.sds100.keymapper.keymapengine.InputRef

/**
 * A two-way mapping between input ids and the opaque refs that the engine uses for them.
 */
class InputRegistry {
    private val ids: MutableList<EngineInputId> = mutableListOf()
    private val refs: MutableMap<EngineInputId, InputRef> = mutableMapOf()

    fun getOrCreateRef(id: EngineInputId): InputRef {
        return refs.getOrPut(id) {
            ids.add(id)
            InputRef(ids.lastIndex.toULong())
        }
    }

    fun getRef(id: EngineInputId): InputRef? {
        return refs[id]
    }

    /**
     * @throws IndexOutOfBoundsException if the ref was not created by this registry.
     */
    fun getId(ref: InputRef): EngineInputId {
        return ids[ref.id.toInt()]
    }
}
