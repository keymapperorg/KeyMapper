package io.github.sds100.keymapper.base.expertmode

import android.os.Build
import android.os.Process
import androidx.annotation.RequiresApi
import dagger.hilt.android.scopes.ViewModelScoped
import io.github.sds100.keymapper.common.utils.Clock
import io.github.sds100.keymapper.common.utils.KMResult
import io.github.sds100.keymapper.common.utils.firstBlocking
import io.github.sds100.keymapper.data.Keys
import io.github.sds100.keymapper.data.PreferenceDefaults
import io.github.sds100.keymapper.data.repositories.PreferenceRepository
import io.github.sds100.keymapper.sysbridge.manager.SystemBridgeConnectionManager
import io.github.sds100.keymapper.sysbridge.manager.SystemBridgeConnectionState
import io.github.sds100.keymapper.sysbridge.service.SystemBridgeSetupController
import io.github.sds100.keymapper.sysbridge.service.SystemBridgeSetupStep
import io.github.sds100.keymapper.system.accessibility.AccessibilityServiceAdapter
import io.github.sds100.keymapper.system.accessibility.AccessibilityServiceState
import io.github.sds100.keymapper.system.apps.PackageManagerAdapter
import io.github.sds100.keymapper.system.apps.isAppInstalledFlow
import io.github.sds100.keymapper.system.network.NetworkAdapter
import io.github.sds100.keymapper.system.permissions.Permission
import io.github.sds100.keymapper.system.permissions.PermissionAdapter
import io.github.sds100.keymapper.system.root.SuAdapter
import io.github.sds100.keymapper.system.shizuku.ShizukuAdapter
import javax.inject.Inject
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

@OptIn(ExperimentalCoroutinesApi::class)
@ViewModelScoped
class SystemBridgeSetupUseCaseImpl @Inject constructor(
    private val preferences: PreferenceRepository,
    private val suAdapter: SuAdapter,
    private val systemBridgeSetupController: SystemBridgeSetupController,
    private val systemBridgeConnectionManager: SystemBridgeConnectionManager,
    private val shizukuAdapter: ShizukuAdapter,
    private val permissionAdapter: PermissionAdapter,
    private val accessibilityServiceAdapter: AccessibilityServiceAdapter,
    private val networkAdapter: NetworkAdapter,
    private val packageManagerAdapter: PackageManagerAdapter,
    private val clock: Clock,
) : SystemBridgeSetupUseCase {

    companion object {
        /**
         * This is specified in android/hardware/usb/UsbManager.java and called
         * FUNCTION_NONE in that file.
         */
        private const val USB_FUNCTION_NONE = 0

        /**
         * Samsung One UI's Auto Blocker security feature. If installed it can silently
         * prevent Wireless Debugging from staying enabled.
         */
        private const val SAMSUNG_AUTO_BLOCKER_PACKAGE = "com.samsung.android.rampart"
    }

    override val hasSamsungAutoBlocker: Flow<Boolean> =
        packageManagerAdapter.isAppInstalledFlow(SAMSUNG_AUTO_BLOCKER_PACKAGE)

    // The user should be re-prompted every time they open the setup wizard.
    private val isSamsungAutoBlockerDismissed = MutableStateFlow(false)

    override fun openSamsungAutoBlockerSettings() {
        isSamsungAutoBlockerDismissed.value = true
        systemBridgeSetupController.openAutoBlockerSettings()
    }

    /**
     * See issue #2289. Android 17 can redact the developer options setting so it always
     * reads as disabled. Let the user skip the step if they know it is enabled.
     */
    private val isDeveloperOptionsSkipped = MutableStateFlow(false)

    override fun skipDeveloperOptionsStep() {
        isDeveloperOptionsSkipped.value = true
    }

    /**
     * See issue #2346. Android 18 can redact the wireless debugging setting so it always
     * reads as disabled. Let the user skip the step if they know it is enabled.
     */
    private val isWirelessDebuggingSkipped = MutableStateFlow(false)

    override fun skipWirelessDebuggingStep() {
        isWirelessDebuggingSkipped.value = true
    }

    override val isWarningUnderstood: Flow<Boolean> =
        preferences.get(Keys.isExpertModeWarningUnderstood).map { it ?: false }

    private val adbAutoStartEligibility: Flow<AdbAutoStartEligibility> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            combine(
                permissionAdapter.isGrantedFlow(Permission.WRITE_SECURE_SETTINGS),
                permissionAdapter.isGrantedFlow(Permission.ACCESS_LOCAL_NETWORK),
                networkAdapter.isWifiConnected,
            ) { isWriteSecureSettingsGranted, isAccessLocalNetworkGranted, isWifiConnected ->
                Triple(isWriteSecureSettingsGranted, isAccessLocalNetworkGranted, isWifiConnected)
            }.flatMapLatest {
                    (
                        isWriteSecureSettingsGranted,
                        isAccessLocalNetworkGranted,
                        isWifiConnected,
                    ),
                ->
                when {
                    // Do not start searching for ADB over mDNS if local network permission is
                    // not granted. This will result in the user seeing system popups to allow
                    // Key Mapper to connect to a local device.
                    !isWifiConnected || !isAccessLocalNetworkGranted -> flowOf(
                        AdbAutoStartEligibility.NOT_ELIGIBLE,
                    )

                    // Key Mapper turns on wireless debugging itself to check the pairing.
                    isWriteSecureSettingsGranted &&
                        !systemBridgeSetupController.isAdbSettingsWriteBlocked() -> flow {
                        emit(AdbAutoStartEligibility.CHECKING)

                        if (systemBridgeSetupController.isAdbPaired()) {
                            emit(AdbAutoStartEligibility.ELIGIBLE)
                        } else {
                            emit(AdbAutoStartEligibility.NOT_ELIGIBLE)
                        }
                    }

                    // Key Mapper can't turn on wireless debugging so wait for the user to
                    // turn it on. The setting can't be read on Android 18 so use mDNS.
                    // See #2341 and #2346.
                    else -> flow {
                        emit(AdbAutoStartEligibility.CHECKING)

                        // Check for a few seconds first so the normal steps do not flash
                        // if wireless debugging is already on.
                        var isWirelessDebuggingEnabled =
                            systemBridgeSetupController.awaitWirelessDebugging(3.seconds)

                        if (!isWirelessDebuggingEnabled) {
                            // Show the normal steps while waiting for the user to turn it on.
                            emit(AdbAutoStartEligibility.NOT_ELIGIBLE)

                            isWirelessDebuggingEnabled =
                                systemBridgeSetupController.awaitWirelessDebugging(5.minutes)
                        }

                        if (isWirelessDebuggingEnabled) {
                            if (systemBridgeSetupController.isAdbPaired()) {
                                emit(AdbAutoStartEligibility.ELIGIBLE)
                            } else {
                                emit(AdbAutoStartEligibility.WIRELESS_DEBUGGING_ENABLED)
                            }
                        }
                    }
                }
            }
        } else {
            flowOf(AdbAutoStartEligibility.NOT_ELIGIBLE)
        }

    override fun onUnderstoodWarning() {
        preferences.set(Keys.isExpertModeWarningUnderstood, true)
    }

    override val isSetupAssistantEnabled: Flow<Boolean> =
        preferences.get(Keys.isExpertModeInteractiveSetupAssistantEnabled).map {
            it ?: PreferenceDefaults.EXPERT_MODE_INTERACTIVE_SETUP_ASSISTANT
        }

    override fun toggleSetupAssistant() {
        preferences.update(Keys.isExpertModeInteractiveSetupAssistantEnabled) {
            if (it == null) {
                !PreferenceDefaults.EXPERT_MODE_INTERACTIVE_SETUP_ASSISTANT
            } else {
                !it
            }
        }
    }

    override val isSystemBridgeConnected: Flow<Boolean> =
        systemBridgeConnectionManager.connectionState
            .map { it is SystemBridgeConnectionState.Connected }

    override val isSystemBridgeStarting: Flow<Boolean> =
        systemBridgeSetupController.isStarting

    override val showStartError: Flow<Unit> =
        systemBridgeSetupController.showStartError

    override val isNotificationPermissionGranted: Flow<Boolean> =
        permissionAdapter.isGrantedFlow(Permission.POST_NOTIFICATIONS)

    override val isLocalNetworkPermissionGranted: Flow<Boolean> =
        permissionAdapter.isGrantedFlow(Permission.ACCESS_LOCAL_NETWORK)

    @OptIn(ExperimentalCoroutinesApi::class)
    @RequiresApi(Build.VERSION_CODES.R)
    override val nextSetupStep: Flow<SystemBridgeSetupStep> =
        isSystemBridgeConnected.flatMapLatest { isConnected ->
            if (isConnected) {
                flowOf(SystemBridgeSetupStep.STARTED)
            } else {
                adbAutoStartEligibility.flatMapLatest { adbAutoStartEligibility ->
                    when (adbAutoStartEligibility) {
                        AdbAutoStartEligibility.ELIGIBLE ->
                            flowOf(SystemBridgeSetupStep.START_SERVICE)

                        AdbAutoStartEligibility.CHECKING -> emptyFlow()

                        AdbAutoStartEligibility.WIRELESS_DEBUGGING_ENABLED ->
                            getNextStepFlow(isWirelessDebuggingDiscovered = true)

                        AdbAutoStartEligibility.NOT_ELIGIBLE ->
                            getNextStepFlow(isWirelessDebuggingDiscovered = false)
                    }
                }
            }
        }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun getNextStepFlow(
        isWirelessDebuggingDiscovered: Boolean,
    ): Flow<SystemBridgeSetupStep> =
        accessibilityServiceAdapter.state.flatMapLatest { accessibilityServiceState ->
            combine(hasSamsungAutoBlocker, isSamsungAutoBlockerDismissed) {
                    hasAutoBlocker,
                    isDismissed,
                ->
                hasAutoBlocker && !isDismissed
            }.flatMapLatest { needsSamsungAutoBlockerStep ->
                combine(
                    isNotificationPermissionGranted,
                    isLocalNetworkPermissionGranted,
                    combine(
                        systemBridgeSetupController.isDeveloperOptionsEnabled,
                        isDeveloperOptionsSkipped,
                    ) { isEnabled, isSkipped -> isEnabled || isSkipped },
                    networkAdapter.isWifiConnected,
                    combine(
                        systemBridgeSetupController.isWirelessDebuggingEnabled,
                        isWirelessDebuggingSkipped,
                    ) { isEnabled, isSkipped ->
                        isEnabled || isSkipped || isWirelessDebuggingDiscovered
                    },
                ) {
                        isNotificationGranted,
                        isLocalNetworkGranted,
                        isDeveloperOptionsEnabled,
                        isWifiConnected,
                        isWirelessDebuggingEnabled,
                    ->
                    getNextStep(
                        accessibilityServiceState = accessibilityServiceState,
                        needsSamsungAutoBlockerStep = needsSamsungAutoBlockerStep,
                        isNotificationPermissionGranted = isNotificationGranted,
                        isLocalNetworkPermissionGranted = isLocalNetworkGranted,
                        isDeveloperOptionsEnabled = isDeveloperOptionsEnabled,
                        isWifiConnected = isWifiConnected,
                        isWirelessDebuggingEnabled = isWirelessDebuggingEnabled,
                    )
                }
            }
        }

    override val isRootGranted: Flow<Boolean> = suAdapter.isRootGranted.map { it ?: false }

    override val shizukuSetupState: Flow<ShizukuSetupState> = combine(
        shizukuAdapter.isInstalled,
        shizukuAdapter.isStarted,
        permissionAdapter.isGrantedFlow(Permission.SHIZUKU),
    ) { isInstalled, isStarted, isPermissionGranted ->
        when {
            isPermissionGranted -> ShizukuSetupState.PERMISSION_GRANTED
            isStarted -> ShizukuSetupState.STARTED
            isInstalled -> ShizukuSetupState.INSTALLED
            else -> ShizukuSetupState.NOT_FOUND
        }
    }

    override fun openShizukuApp() {
        shizukuAdapter.openShizukuApp()
    }

    override fun requestShizukuPermission() {
        permissionAdapter.request(Permission.SHIZUKU)
    }

    override fun requestNotificationPermission() {
        permissionAdapter.request(Permission.POST_NOTIFICATIONS)
    }

    override fun requestLocalNetworkPermission() {
        permissionAdapter.request(Permission.ACCESS_LOCAL_NETWORK)
    }

    override fun stopSystemBridge() {
        // Save that they've stopped the system bridge so when the app process launches again
        // it will set the isStoppedByUser to true.
        preferences.set(Keys.isSystemBridgeStoppedByUser, true)

        systemBridgeConnectionManager.stopSystemBridge()
    }

    override fun enableAccessibilityService() {
        accessibilityServiceAdapter.start()
    }

    override fun enableDeveloperOptions() {
        systemBridgeSetupController.enableDeveloperOptions()
    }

    override fun launchDeveloperOptions() {
        systemBridgeSetupController.launchDeveloperOptions()
    }

    override val xiaomiAdbSecuritySettingsEnabled: Flow<Boolean> =
        systemBridgeSetupController.xiaomiAdbSecuritySettingsEnabled

    override fun connectWifiNetwork() {
        networkAdapter.connectWifiNetwork()
    }

    override fun enableWirelessDebugging() {
        systemBridgeSetupController.enableWirelessDebugging()
    }

    @RequiresApi(Build.VERSION_CODES.R)
    override fun pairWirelessAdb() {
        systemBridgeSetupController.launchPairingAssistant()
    }

    override fun startSystemBridgeWithRoot() {
        startSystemBridge {
            systemBridgeSetupController.startWithRoot()
        }
    }

    override fun startSystemBridgeWithShizuku() {
        startSystemBridge { systemBridgeSetupController.startWithShizuku() }
    }

    override fun startSystemBridgeWithAdb() {
        startSystemBridge {
            systemBridgeSetupController.startWithAdb()
        }
    }

    override fun autoStartSystemBridgeWithAdb() {
        systemBridgeSetupController.autoStartWithAdb()
    }

    private fun startSystemBridge(block: () -> Unit) {
        preferences.set(Keys.systemBridgeLastManualStartTime, clock.unixTimestamp())
        preferences.set(Keys.isSystemBridgeEmergencyKilled, false)
        preferences.set(Keys.isSystemBridgeStoppedByUser, false)
        block.invoke()
    }

    override fun isInfoDismissed(): Boolean {
        return preferences.get(Keys.isExpertModeInfoDismissed).map { it ?: false }.firstBlocking()
    }

    override fun dismissInfo() {
        preferences.set(Keys.isExpertModeInfoDismissed, true)
    }

    override val isAutoStartBootAllowed: Flow<Boolean> =
        permissionAdapter.isGrantedFlow(Permission.ROOT).flatMapLatest { isRooted ->
            if (isRooted) {
                flowOf(true)
            } else {
                permissionAdapter.isGrantedFlow(Permission.WRITE_SECURE_SETTINGS)
            }
        }

    override val isAutoStartBlockedByAndroid: Flow<Boolean> =
        permissionAdapter.isGrantedFlow(Permission.ROOT).flatMapLatest { isRooted ->
            if (isRooted) {
                flowOf(false)
            } else {
                permissionAdapter.isGrantedFlow(Permission.WRITE_SECURE_SETTINGS).map {
                    it && systemBridgeSetupController.isAdbSettingsWriteBlocked()
                }
            }
        }

    override val isAutoStartBootEnabled: Flow<Boolean> =
        isAutoStartBootAllowed.flatMapLatest { isAllowed ->
            if (isAllowed) {
                preferences.get(Keys.isSystemBridgeKeepAliveEnabled)
                    .map { it ?: PreferenceDefaults.EXPERT_MODE_KEEP_ALIVE }
            } else {
                flowOf(false)
            }
        }

    override fun toggleAutoStartBoot() {
        preferences.update(Keys.isSystemBridgeKeepAliveEnabled) {
            !(it ?: PreferenceDefaults.EXPERT_MODE_KEEP_ALIVE)
        }
    }

    override val isEmergencyStopEnabled: Flow<Boolean> =
        preferences.get(Keys.isSystemBridgeEmergencyStopEnabled)
            .map { it ?: PreferenceDefaults.SYSTEM_BRIDGE_EMERGENCY_STOP_ENABLED }

    override fun toggleEmergencyStop() {
        preferences.update(Keys.isSystemBridgeEmergencyStopEnabled) {
            !(it ?: PreferenceDefaults.SYSTEM_BRIDGE_EMERGENCY_STOP_ENABLED)
        }
    }

    /**
     * This applies to older Android versions (tested on Android 11 and 13).
     * Having the "Default USB Configuration" in developer options set to something other
     * than "No data transfer" causes the system bridge (ADB) process to be killed when the device
     * is locked. Not 100% sure what the mechanic is but it can be reproduced by pressing the
     * power button. On Android 15 this is not the case because it seems like turning on
     * wireless debugging or ADB resets the setting to "No data transfer".
     */
    override fun isCompatibleUsbModeSelected(): KMResult<Boolean> {
        return systemBridgeConnectionManager
            .run { systemBridge ->
                // The USB setting does not matter if the system bridge is running as root
                // because it doesn't rely on the ADB process.
                systemBridge.processUid == Process.ROOT_UID ||
                    systemBridge.usbScreenUnlockedFunctions.toInt() == 0
            }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun getNextStep(
        accessibilityServiceState: AccessibilityServiceState,
        needsSamsungAutoBlockerStep: Boolean,
        isNotificationPermissionGranted: Boolean,
        isLocalNetworkPermissionGranted: Boolean,
        isDeveloperOptionsEnabled: Boolean,
        isWifiConnected: Boolean,
        isWirelessDebuggingEnabled: Boolean,
    ): SystemBridgeSetupStep {
        return when {
            accessibilityServiceState != AccessibilityServiceState.ENABLED ->
                SystemBridgeSetupStep.ACCESSIBILITY_SERVICE

            !isNotificationPermissionGranted -> SystemBridgeSetupStep.NOTIFICATION_PERMISSION

            !isLocalNetworkPermissionGranted ->
                SystemBridgeSetupStep.ACCESS_LOCAL_NETWORK_PERMISSION

            needsSamsungAutoBlockerStep -> SystemBridgeSetupStep.SAMSUNG_AUTO_BLOCKER

            // Wireless debugging can not be enabled without developer options being enabled.
            // Check both because the developer options setting can be redacted. See #2289.
            !isDeveloperOptionsEnabled && !isWirelessDebuggingEnabled ->
                SystemBridgeSetupStep.DEVELOPER_OPTIONS

            !isWifiConnected -> SystemBridgeSetupStep.WIFI_NETWORK

            !isWirelessDebuggingEnabled -> SystemBridgeSetupStep.WIRELESS_DEBUGGING

            isWirelessDebuggingEnabled -> SystemBridgeSetupStep.ADB_PAIRING

            else -> SystemBridgeSetupStep.START_SERVICE
        }
    }

    override suspend fun getShellStartCommand(): KMResult<String> {
        return systemBridgeSetupController.getShellStartCommand()
    }
}

interface SystemBridgeSetupUseCase {
    val isWarningUnderstood: Flow<Boolean>
    fun onUnderstoodWarning()

    fun isInfoDismissed(): Boolean
    fun dismissInfo()

    val isAutoStartBootEnabled: Flow<Boolean>
    val isAutoStartBootAllowed: Flow<Boolean>

    /**
     * Whether Android stops Key Mapper turning on wireless debugging when auto starting.
     * Always false when rooted. See #2341.
     */
    val isAutoStartBlockedByAndroid: Flow<Boolean>
    fun toggleAutoStartBoot()

    val isEmergencyStopEnabled: Flow<Boolean>
    fun toggleEmergencyStop()

    val isSetupAssistantEnabled: Flow<Boolean>
    fun toggleSetupAssistant()

    val isSystemBridgeConnected: Flow<Boolean>
    val isSystemBridgeStarting: Flow<Boolean>
    val showStartError: Flow<Unit>
    val nextSetupStep: Flow<SystemBridgeSetupStep>

    val isRootGranted: Flow<Boolean>

    val shizukuSetupState: Flow<ShizukuSetupState>
    fun openShizukuApp()
    fun requestShizukuPermission()

    val isNotificationPermissionGranted: Flow<Boolean>
    fun requestNotificationPermission()

    val isLocalNetworkPermissionGranted: Flow<Boolean>
    fun requestLocalNetworkPermission()

    val hasSamsungAutoBlocker: Flow<Boolean>
    fun openSamsungAutoBlockerSettings()

    fun stopSystemBridge()
    fun enableAccessibilityService()
    fun enableDeveloperOptions()
    fun skipDeveloperOptionsStep()
    fun skipWirelessDebuggingStep()
    fun launchDeveloperOptions()
    fun connectWifiNetwork()
    fun enableWirelessDebugging()
    fun pairWirelessAdb()
    fun startSystemBridgeWithRoot()
    fun startSystemBridgeWithShizuku()
    fun startSystemBridgeWithAdb()
    fun autoStartSystemBridgeWithAdb()

    val xiaomiAdbSecuritySettingsEnabled: Flow<Boolean>

    fun isCompatibleUsbModeSelected(): KMResult<Boolean>

    suspend fun getShellStartCommand(): KMResult<String>
}

enum class AdbAutoStartEligibility {
    ELIGIBLE,
    CHECKING,
    NOT_ELIGIBLE,

    /**
     * Wireless debugging was found with mDNS but ADB is not paired.
     */
    WIRELESS_DEBUGGING_ENABLED,
}
