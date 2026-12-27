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
     * The inputs are all the refs for a single physical event, such as the key code and scan code
     * of a key. Do not call this once for each ref because the engine would treat them as
     * separate keys.
     *
     * @return whether to consume the event.
     */
    fun onInputDown(inputs: List<InputRef>, device: DeviceHandle): Boolean {
        if (inputs.isEmpty()) {
            return false
        }

        return onInputDownNative(inputs.toLongArray(), device.id.toLong())
    }

    /**
     * @param inputs the same refs that were given to [onInputDown].
     * @return whether to consume the event.
     */
    fun onInputUp(inputs: List<InputRef>, device: DeviceHandle): Boolean {
        if (inputs.isEmpty()) {
            return false
        }

        return onInputUpNative(inputs.toLongArray(), device.id.toLong())
    }

    private fun List<InputRef>.toLongArray(): LongArray {
        return LongArray(size) { this[it].id.toLong() }
    }

    // The methods called to and from Rust must only use primitive types and arrays of them
    // because Kotlin mangles the names of methods that have value class parameters.

    private external fun initNative()

    private external fun destroyNative()

    private external fun setKeyMapsNative(keyMaps: ByteArray)

    private external fun onInputDownNative(inputs: LongArray, device: Long): Boolean

    private external fun onInputUpNative(inputs: LongArray, device: Long): Boolean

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
