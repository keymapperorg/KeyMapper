package io.github.sds100.keymapper.keymapengine

/**
 * These are called while the engine is locked, so they must return quickly and must not call
 * back into [KeyMapEngine] or wait for a thread that does. This would deadlock. They can be
 * called from the thread that sent the input event or from the engine's own thread.
 */
interface KeyMapEngineCallback {
    fun onActivateKeyMap(id: KeyMapId)
    fun onDeactivateKeyMap(id: KeyMapId)
    fun areConditionsSatisfied(keyMap: KeyMapId): Boolean
}
