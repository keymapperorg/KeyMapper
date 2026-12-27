package io.github.sds100.keymapper.base.keymapengine

class MetaStateTracker {

    private val metaState: MutableMap<MetaStateSource, Int> = mutableMapOf()

    fun setMetaState(source: MetaStateSource, state: Int) {

    }

    fun getMetaState(): Int {
        return MetaStateSource.entries.fold(0) { acc, source ->
            acc or metaState.getOrDefault(source, 0)
        }
    }
}

enum class MetaStateSource {
    KEY_EVENTS,
    ACTIONS
}