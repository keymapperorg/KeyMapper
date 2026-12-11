package io.github.sds100.keymapper.sysbridge.service

import android.Manifest
import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.TileService
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.sds100.keymapper.common.KeyMapperClassProvider
import io.github.sds100.keymapper.common.utils.KMError
import io.github.sds100.keymapper.common.utils.KMResult
import io.github.sds100.keymapper.common.utils.SettingsUtils
import io.github.sds100.keymapper.common.utils.Success
import io.github.sds100.keymapper.common.utils.isSuccess
import io.github.sds100.keymapper.common.utils.onFailure
import io.github.sds100.keymapper.common.utils.onSuccess
import io.github.sds100.keymapper.common.utils.valueOrNull
import io.github.sds100.keymapper.sysbridge.adb.AdbManager
import io.github.sds100.keymapper.sysbridge.manager.SystemBridgeConnectionManager
import io.github.sds100.keymapper.sysbridge.manager.SystemBridgeConnectionState
import io.github.sds100.keymapper.sysbridge.manager.awaitConnected
import io.github.sds100.keymapper.sysbridge.service.SystemBridgeSetupControllerImpl.Companion.START_TIMEOUT
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

@Singleton
class SystemBridgeSetupControllerImpl @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val coroutineScope: CoroutineScope,
    private val adbManager: AdbManager,
    private val keyMapperClassProvider: KeyMapperClassProvider,
    private val connectionManager: SystemBridgeConnectionManager,
) : SystemBridgeSetupController {

    companion object {
        private val START_TIMEOUT = 60.seconds
        private const val ENABLE_USB_DEBUGGING_ATTEMPTS = 3

        /**
         * The default for adb_allowed_connection_time, 7 days in ms.
         */
        private const val DEFAULT_ADB_ALLOWED_CONNECTION_TIME = "604800000"
    }

    private val activityManager: ActivityManager by lazy { ctx.getSystemService()!! }

    private val _isStarting: MutableStateFlow<Boolean> = MutableStateFlow(false)
    override val isStarting: StateFlow<Boolean> = _isStarting
    private var startJob: Job? = null

    private val _showStartError: MutableSharedFlow<Unit> = MutableSharedFlow()
    override val showStartError: Flow<Unit> = _showStartError

    override val isDeveloperOptionsEnabled: MutableStateFlow<Boolean> =
        MutableStateFlow(getDeveloperOptionsEnabled())

    override val isWirelessDebuggingEnabled: MutableStateFlow<Boolean> =
        MutableStateFlow(getWirelessDebuggingEnabled())

    // Use a SharedFlow so that the same value can be emitted repeatedly.
    override val setupAssistantStep: MutableSharedFlow<SystemBridgeSetupStep?> = MutableSharedFlow()
    private val setupAssistantStepState =
        setupAssistantStep.stateIn(coroutineScope, SharingStarted.Eagerly, null)

    private val isAdbPairedResult: MutableStateFlow<Boolean?> = MutableStateFlow(null)

    /**
     * Cached because Android won't change this while Key Mapper is running.
     */
    private var isAdbSettingsWriteBlocked: Boolean? = null
    private var isAdbPairedJob: Job? = null

    override val xiaomiAdbSecuritySettingsEnabled: MutableStateFlow<Boolean> =
        MutableStateFlow(getXiaomiAdbSecuritySettingsEnabled())

    init {
        // Automatically go back to the Key Mapper app when turning on wireless debugging
        coroutineScope.launch {
            val uri = Settings.Global.getUriFor(SettingsUtils.ADB_WIRELESS_SETTING)
            SettingsUtils.settingsCallbackFlow(ctx, uri).collect {
                isWirelessDebuggingEnabled.update { getWirelessDebuggingEnabled() }

                // Do not automatically go back to Key Mapper after this step because
                // some devices show a dialog that will be auto dismissed resulting in wireless
                // ADB being immediately disabled. E.g OnePlus 6T Oxygen OS 11
            }
        }

        coroutineScope.launch {
            val uri = Settings.Global.getUriFor(SettingsUtils.DEVELOPER_OPTIONS_SETTING)
            SettingsUtils.settingsCallbackFlow(ctx, uri).collect {
                isDeveloperOptionsEnabled.update { getDeveloperOptionsEnabled() }

                if (isDeveloperOptionsEnabled.value &&
                    setupAssistantStepState.value == SystemBridgeSetupStep.DEVELOPER_OPTIONS
                ) {
                    getKeyMapperAppTask()?.moveToFront()
                }
            }
        }
    }

    override fun startWithRoot() {
        launchStartJob {
            connectionManager.startWithRoot()
        }
    }

    override fun startWithShizuku() {
        launchStartJob {
            connectionManager.startWithShizuku()
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    override fun startWithAdb() {
        launchStartJob {
            // See issue #2294.
            // Enabling USB debugging on Android 17 QPR1+ resets ADB entirely and kills Shell processes
            // even if Wireless Debugging is turned on. Previously, preventSystemBridgeKilling()
            // would enable USB debugging AFTER the system bridge has started, but this now
            // kills it. So, enable USB debugging before starting the system bridge.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.CINNAMON_BUN &&

                // MUST use ADB to check because adb_enabled is a redacted value on
                // some Android 17 builds. See #2289
                !isUsbDebuggingEnabledOverAdb()
            ) {
                enableUsbDebuggingWithAdb()
            }

            connectionManager.startWithAdb()

            // Wait for the service to connect before turning off wireless debugging
            val isConnected = withTimeoutOrNull(10.seconds) {
                connectionManager.awaitConnected()
            }

            if (isConnected != null) {
                // Disable wireless debugging when done
                putGlobalSetting(SettingsUtils.ADB_WIRELESS_SETTING, 0)
            }
        }
    }

    /**
     * Launch a start job that runs [start], then waits up to [START_TIMEOUT] for the
     * system bridge to connect. If it does not connect in time, an error is emitted
     * via [showStartError].
     */
    private fun launchStartJob(start: suspend () -> Unit) {
        if (startJob?.isActive == true) {
            Timber.i("System Bridge is already starting")
            return
        }

        startJob = coroutineScope.launch {
            _isStarting.value = true
            try {
                start()

                // Wait for the service to bind and start system bridge
                val connected = withTimeoutOrNull(START_TIMEOUT) {
                    connectionManager.awaitConnected()
                }

                if (connected == null) {
                    Timber.e("System Bridge failed to start within ${START_TIMEOUT}ms")
                    _showStartError.emit(Unit)
                }
            } finally {
                _isStarting.value = false
            }
        }
    }

    /**
     * If Key Mapper has WRITE_SECURE_SETTINGS permission then it can turn on wireless debugging
     * and ADB and then start the system bridge.
     */
    @RequiresApi(Build.VERSION_CODES.R)
    override fun autoStartWithAdb() {
        if (startJob?.isActive == true) {
            Timber.i("System Bridge is already starting")
            return
        }

        startJob = coroutineScope.launch {
            _isStarting.value = true
            try {
                if (!canWriteGlobalSettings()) {
                    Timber.w(
                        "Cannot auto start with ADB. WRITE_SECURE_SETTINGS permission not granted",
                    )
                    return@launch
                }

                if (connectionManager.connectionState.value
                        !is SystemBridgeConnectionState.Disconnected
                ) {
                    Timber.w("Not auto starting. System Bridge is already connected.")
                    return@launch
                }

                putGlobalSetting(SettingsUtils.DEVELOPER_OPTIONS_SETTING, 1)

                // Do not abort if this times out. Android 17 can redact the developer options
                // setting so it always reads as disabled. See issue #2289.
                withTimeoutOrNull(5000L.milliseconds) { isDeveloperOptionsEnabled.first { it } }

                if (isAdbPaired()) {
                    // This is IMPORTANT. First turn on ADB before enabling wireless debugging because
                    // turning on developer options just before can cause the Shell to be killed once
                    // the system bridge is started.
                    putGlobalSetting(SettingsUtils.ADB_USB_SETTING, 1)
                    putGlobalSetting(SettingsUtils.ADB_WIRELESS_SETTING, 1)

                    // Wait for wireless debugging to be enabled before starting with ADB.
                    // Do not abort if this times out. Android can redact the wireless debugging
                    // setting so it always reads as disabled. See issue #2346.
                    withTimeoutOrNull(5000L.milliseconds) {
                        isWirelessDebuggingEnabled.first { it }
                    }

                    connectionManager.startWithAdb()

                    // Wait for the service to connect before turning off wireless debugging
                    withTimeoutOrNull(10000L.milliseconds) {
                        connectionManager.awaitConnected()
                    }

                    // Disable wireless debugging when done
                    putGlobalSetting(SettingsUtils.ADB_WIRELESS_SETTING, 0)
                } else {
                    Timber.e("Autostart failed. ADB not paired successfully.")
                }
            } finally {
                _isStarting.value = false
            }
        }
    }

    override fun isAdbSettingsWriteBlocked(): Boolean {
        // Immediately return the cached value. It is impossible to ever make it work
        // if it failed.
        isAdbSettingsWriteBlocked?.let { return it }

        // Writing is blocked anyway so it can't be determined.
        if (!canWriteGlobalSettings()) {
            return false
        }

        // Write the current value back so nothing changes.
        val value = SettingsUtils.getGlobalSetting<Int>(
            ctx,
            SettingsUtils.ADB_WIRELESS_SETTING,
        ).valueOrNull() ?: 0

        val result = SettingsUtils.putGlobalSetting(
            ctx,
            SettingsUtils.ADB_WIRELESS_SETTING,
            value,
        )

        val isBlocked = result is KMError.SettingPermissionDenied

        Timber.i("ADB settings write blocked: $isBlocked")
        isAdbSettingsWriteBlocked = isBlocked

        return isBlocked
    }

    @RequiresApi(Build.VERSION_CODES.R)
    override suspend fun awaitWirelessDebugging(timeout: Duration): Boolean {
        return adbManager.awaitWirelessDebugging(timeout)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    override fun launchPairingAssistant() {
        launchWirelessDebuggingActivity()

        coroutineScope.launch {
            setupAssistantStep.emit(SystemBridgeSetupStep.ADB_PAIRING)
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    override suspend fun pairWirelessAdb(code: String): KMResult<Unit> {
        return adbManager.pair(code).onSuccess {
            // Clear the step if still at the pairing step.
            if (setupAssistantStepState.value == SystemBridgeSetupStep.ADB_PAIRING) {
                setupAssistantStep.emit(null)
            }
        }
    }

    override fun enableDeveloperOptions() {
        if (putGlobalSetting(SettingsUtils.DEVELOPER_OPTIONS_SETTING, 1) is Success) {
            return
        }

        SettingsUtils.launchSettingsScreen(
            ctx,
            Settings.ACTION_DEVICE_INFO_SETTINGS,
            "build_number",
        )

        coroutineScope.launch {
            setupAssistantStep.emit(SystemBridgeSetupStep.DEVELOPER_OPTIONS)
        }
    }

    override fun enableWirelessDebugging() {
        // This can fail on Android 17 QPR3+ even with WRITE_SECURE_SETTINGS. See #2341.
        if (putGlobalSetting(SettingsUtils.ADB_WIRELESS_SETTING, 1) is Success) {
            return
        }

        // This is the intent sent by the quick settings tile. Not all devices support this.
        launchWirelessDebuggingActivity()

        coroutineScope.launch {
            setupAssistantStep.emit(SystemBridgeSetupStep.WIRELESS_DEBUGGING)
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun isUsbDebuggingEnabledOverAdb(): Boolean {
        return adbManager.executeCommand("settings get global ${SettingsUtils.ADB_USB_SETTING}")
            .valueOrNull() == "1"
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun enableUsbDebuggingWithAdb() {
        repeat(ENABLE_USB_DEBUGGING_ATTEMPTS) {
            // Do not do anything with a failure result. This command
            // will kill the ADB process so it may return an error, which is expected.
            if (adbManager.executeCommand(
                    "settings put global ${SettingsUtils.ADB_USB_SETTING} 1",
                ).isSuccess
            ) {
                return
            }
        }

        Timber.w("Failed to enable USB debugging over ADB.")
    }

    @RequiresApi(Build.VERSION_CODES.R)
    override suspend fun isAdbPaired(): Boolean {
        // Sometimes multiple calls to this function can happen in a short space of time
        // so only run one job to check whether it is paired.
        if (isAdbPairedJob == null || isAdbPairedJob?.isCompleted == true) {
            isAdbPairedJob?.cancel()
            isAdbPairedResult.value = null

            Timber.d("Launching isAdbPaired job")
            isAdbPairedJob = coroutineScope.launch {
                Timber.d("Enabling wireless ADB")

                // Continue if this fails because it can not be written on Android 17 QPR3+.
                // Checking the pairing still works if the user turned on wireless debugging.
                // See #2341.
                putGlobalSetting(SettingsUtils.ADB_WIRELESS_SETTING, 1).onFailure {
                    Timber.w("Failed to enable wireless debugging: $it")
                }

                // Try running a command to see if the pairing is working correctly.
                // This will execute the "exit" command in the shell so it immediately closes
                // the connection.
                isAdbPairedResult.value = adbManager.executeCommand("exit").isSuccess
            }
        }

        // Wait for the next result
        val result = isAdbPairedResult.filterNotNull().first()

        return result
    }

    /**
     * @return whether it opened the wireless debugging activity successfully. If it is
     * false then developer options was launched.
     */
    private fun launchWirelessDebuggingActivity(): Boolean {
        val intent = SettingsUtils.createWirelessDebuggingIntent(ctx)

        try {
            ctx.startActivity(intent)
            return intent.action == TileService.ACTION_QS_TILE_PREFERENCES
        } catch (_: SecurityException) {
            highlightDeveloperOptionsWirelessDebuggingOption()

            return false
        } catch (_: ActivityNotFoundException) {
            highlightDeveloperOptionsWirelessDebuggingOption()

            return false
        }
    }

    private fun highlightDeveloperOptionsWirelessDebuggingOption() {
        SettingsUtils.launchSettingsScreen(
            ctx,
            Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS,
            "toggle_adb_wireless",
        )
    }

    override fun launchDeveloperOptions() {
        SettingsUtils.launchSettingsScreen(
            ctx,
            Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS,
            null,
        )
    }

    override fun openAutoBlockerSettings() {
        val autoBlockerIntent = Intent().apply {
            component = ComponentName(
                "com.samsung.android.rampart",
                "com.samsung.android.rampart.ui.MainSettingActivity",
            )
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val fallback = Intent(Settings.ACTION_SECURITY_SETTINGS).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }

        try {
            ctx.startActivity(autoBlockerIntent)
        } catch (_: ActivityNotFoundException) {
            ctx.startActivity(fallback)
        } catch (_: SecurityException) {
            ctx.startActivity(fallback)
        }
    }

    fun invalidateSettings() {
        isDeveloperOptionsEnabled.update { getDeveloperOptionsEnabled() }
        isWirelessDebuggingEnabled.update { getWirelessDebuggingEnabled() }
        xiaomiAdbSecuritySettingsEnabled.update { getXiaomiAdbSecuritySettingsEnabled() }
    }

    private fun getDeveloperOptionsEnabled(): Boolean {
        return SettingsUtils.getGlobalSetting<Int>(ctx, SettingsUtils.DEVELOPER_OPTIONS_SETTING)
            .valueOrNull() == 1
    }

    private fun getWirelessDebuggingEnabled(): Boolean {
        return SettingsUtils.getGlobalSetting<Int>(ctx, SettingsUtils.ADB_WIRELESS_SETTING)
            .valueOrNull() == 1
    }

    private fun getXiaomiAdbSecuritySettingsEnabled(): Boolean {
        return ctx.packageManager.checkPermission(
            "android.permission.GRANT_RUNTIME_PERMISSIONS",
            "com.android.shell",
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun getKeyMapperAppTask(): ActivityManager.AppTask? {
        val task = activityManager.appTasks
            ?.firstOrNull {
                it.taskInfo?.topActivity?.className ==
                    keyMapperClassProvider.getMainActivity().name
            }
        return task
    }

    /**
     * Write the setting with Key Mapper first and fall back to the System Bridge if it is
     * connected. Android 17 QPR3 requires MANAGE_DEBUGGING to write ADB settings, which
     * Key Mapper can not have but the System Bridge does. See #2341.
     */
    private fun putGlobalSetting(name: String, value: Int): KMResult<Unit> {
        val result = SettingsUtils.putGlobalSetting(ctx, name, value)

        if (result is Success) {
            return result
        }

        val systemBridgeResult = connectionManager.run { systemBridge ->
            systemBridge.putSetting("global", name, value.toString())
        }

        return if (systemBridgeResult is Success && systemBridgeResult.value) {
            Success(Unit)
        } else {
            result
        }
    }

    private fun canWriteGlobalSettings(): Boolean {
        return ContextCompat.checkSelfPermission(
            ctx,
            Manifest.permission.WRITE_SECURE_SETTINGS,
        ) == PackageManager.PERMISSION_GRANTED
    }

    override suspend fun getShellStartCommand(): KMResult<String> {
        return connectionManager.getShellStartCommand()
    }
}

interface SystemBridgeSetupController {
    val setupAssistantStep: Flow<SystemBridgeSetupStep?>
    val isStarting: StateFlow<Boolean>
    val showStartError: Flow<Unit>

    val isDeveloperOptionsEnabled: Flow<Boolean>
    fun enableDeveloperOptions()

    val isWirelessDebuggingEnabled: Flow<Boolean>
    fun enableWirelessDebugging()

    fun launchPairingAssistant()

    @RequiresApi(Build.VERSION_CODES.R)
    suspend fun isAdbPaired(): Boolean

    @RequiresApi(Build.VERSION_CODES.R)
    suspend fun pairWirelessAdb(code: String): KMResult<Unit>

    /**
     * See #2341. Android 17 QPR3 requires MANAGE_DEBUGGING to write ADB settings, so Key Mapper
     * can't turn on wireless debugging itself. This is probed by writing
     * adb_allowed_connection_time back with its current value. Always false if
     * WRITE_SECURE_SETTINGS is not granted.
     */
    fun isAdbSettingsWriteBlocked(): Boolean

    /**
     * Wait for wireless debugging to be turned on. The setting can't be read on
     * Android 18 so this listens for the ADB mDNS service instead. See #2346.
     *
     * @return false if it times out.
     */
    @RequiresApi(Build.VERSION_CODES.R)
    suspend fun awaitWirelessDebugging(timeout: Duration): Boolean

    fun startWithRoot()
    fun startWithShizuku()
    fun startWithAdb()
    fun autoStartWithAdb()

    /**
     * See issue #1965.
     *
     * Whether the Shell package has GRANT_RUNTIME_PERMISSIONS permission. On Xiaomi devices, the
     * user needs to enable "USB debugging security settings" in Developer Options for
     * the Shell to have permission to grant runtime permissions, such as WRITE_SECURE_SETTINGS
     * to Key Mapper.
     */
    val xiaomiAdbSecuritySettingsEnabled: StateFlow<Boolean>

    fun launchDeveloperOptions()

    fun openAutoBlockerSettings()

    suspend fun getShellStartCommand(): KMResult<String>
}
