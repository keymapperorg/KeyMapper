package io.github.sds100.keymapper.system.display

import android.view.Display
import io.github.sds100.keymapper.common.utils.KMResult
import io.github.sds100.keymapper.common.utils.Orientation
import io.github.sds100.keymapper.common.utils.PhysicalOrientation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

interface DisplayAdapter {
    val isScreenOn: Flow<Boolean>

    /**
     * The accelerometer is only listened to while this has subscribers. Reading
     * [StateFlow.value] without collecting returns a stale value.
     */
    val physicalOrientation: StateFlow<PhysicalOrientation>
    val isAmbientDisplayEnabled: Flow<Boolean>

    /**
     * The display id the last Key Mapper activity is attached to.
     */
    val activityDisplayId: Int?

    val displays: StateFlow<List<DisplayInfo>>

    fun getDisplay(id: Int): DisplayInfo?

    fun isAutoRotateEnabled(): Boolean
    fun enableAutoRotate(): KMResult<*>
    fun disableAutoRotate(): KMResult<*>
    fun setOrientation(orientation: Orientation): KMResult<*>

    fun isAutoBrightnessEnabled(): Boolean
    fun increaseBrightness(stepPercent: Float, display: Int): KMResult<*>
    fun decreaseBrightness(stepPercent: Float, display: Int): KMResult<*>
    fun enableAutoBrightness(): KMResult<*>
    fun disableAutoBrightness(): KMResult<*>
}

/**
 * Falls back to the default display, and then any display, if [id] does not exist.
 * E.g the display was just removed.
 */
fun DisplayAdapter.getDisplaySafe(id: Int): DisplayInfo {
    return getDisplay(id)
        ?: getDisplay(Display.DEFAULT_DISPLAY)
        ?: displays.value.first()
}
