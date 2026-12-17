package io.github.sds100.keymapper.system.airplanemode

import android.content.Context
import android.os.Build
import android.provider.Settings
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.sds100.keymapper.common.utils.KMResult
import io.github.sds100.keymapper.common.utils.SettingsUtils
import io.github.sds100.keymapper.common.utils.onSuccess
import io.github.sds100.keymapper.common.utils.valueOrNull
import io.github.sds100.keymapper.sysbridge.manager.SystemBridgeConnectionManager
import io.github.sds100.keymapper.system.root.SuAdapter
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@Singleton
class AndroidAirplaneModeAdapter @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val systemBridgeConnectionManager: SystemBridgeConnectionManager,
    private val suAdapter: SuAdapter,
    private val coroutineScope: CoroutineScope,
) : AirplaneModeAdapter {

    override suspend fun enable(): KMResult<*> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            systemBridgeConnectionManager.run { bridge -> bridge.setAirplaneMode(true) }
        } else {
            SettingsUtils.putGlobalSetting(ctx, Settings.Global.AIRPLANE_MODE_ON, 1)
                .onSuccess { broadcastAirplaneModeChanged(true) }
        }
    }

    override suspend fun disable(): KMResult<*> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            systemBridgeConnectionManager.run { bridge -> bridge.setAirplaneMode(false) }
        } else {
            SettingsUtils.putGlobalSetting(ctx, Settings.Global.AIRPLANE_MODE_ON, 0)
                .onSuccess { broadcastAirplaneModeChanged(false) }
        }
    }

    override fun isEnabled(): Boolean =
        SettingsUtils.getGlobalSetting<Int>(ctx, Settings.Global.AIRPLANE_MODE_ON).valueOrNull() ==
            1

    private fun broadcastAirplaneModeChanged(enabled: Boolean) {
        coroutineScope.launch {
            suAdapter.execute(
                "am broadcast -a android.intent.action.AIRPLANE_MODE --ez state $enabled",
            )
        }
    }
}
