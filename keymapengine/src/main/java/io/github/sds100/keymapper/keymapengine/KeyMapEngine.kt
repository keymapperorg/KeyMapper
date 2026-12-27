@file:Suppress("KotlinJniMissingFunction")

package io.github.sds100.keymapper.keymapengine

/**
 * There is only ever one engine in a process.
 */
object KeyMapEngine {
    init {
        System.loadLibrary("keymap_engine")
    }

    @Volatile
    private var callback: KeyMapEngineCallback? = null

    /**
     * This must be called before any other method. Only the first call has an effect, so the
     * callback must live as long as the process.
     */
    @Synchronized
    fun init(callback: KeyMapEngineCallback) {
        if (this.callback == null) {
            this.callback = callback
        }

        // This logs a warning if it is already initialized.
        initNative()
    }

    /**
     * Only for tests, so that each one can [init] a new engine. This must not be called from
     * the callback.
     */
    @Synchronized
    fun destroyForTesting() {
        destroyNative()
        callback = null
    }

    /**
     * Replace all the key maps. Any that are active will be deactivated.
     */
    fun setKeyMaps(keyMaps: Map<KeyMapId, List<TriggerEngine>>) {
        setKeyMapsNative(KeyMapProtoMapper.toProto(keyMaps).toByteArray())
    }

    /**
     * @return whether to consume the event.
     */
    fun onInputDown(input: InputRef, device: DeviceHandle): Boolean {
        return onInputDownNative(input.id.toLong(), device.id.toLong())
    }

    /**
     * @return whether to consume the event.
     */
    fun onInputUp(input: InputRef, device: DeviceHandle): Boolean {
        return onInputUpNative(input.id.toLong(), device.id.toLong())
    }

    // The methods called to and from Rust must only use primitive types because Kotlin mangles
    // the names of methods that have value class parameters.

    private external fun initNative()

    private external fun destroyNative()

    private external fun setKeyMapsNative(keyMaps: ByteArray)

    private external fun onInputDownNative(input: Long, device: Long): Boolean

    private external fun onInputUpNative(input: Long, device: Long): Boolean

    @Suppress("unused") // Called from Rust.
    private fun onActivateKeyMap(id: Long) {
        callback?.onActivateKeyMap(KeyMapId(id.toULong()))
    }

    @Suppress("unused") // Called from Rust.
    private fun onDeactivateKeyMap(id: Long) {
        callback?.onDeactivateKeyMap(KeyMapId(id.toULong()))
    }

    @Suppress("unused") // Called from Rust.
    private fun areConditionsSatisfied(id: Long): Boolean {
        return callback?.areConditionsSatisfied(KeyMapId(id.toULong())) ?: false
    }
}
