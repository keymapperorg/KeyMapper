package io.github.sds100.keymapper.base.expertmode

import android.annotation.SuppressLint
import android.os.Build
import androidx.core.app.NotificationCompat
import io.github.sds100.keymapper.base.BaseMainActivity
import io.github.sds100.keymapper.base.BuildConfig
import io.github.sds100.keymapper.base.R
import io.github.sds100.keymapper.base.system.notifications.NotificationController.Companion.CHANNEL_SETUP_ASSISTANT
import io.github.sds100.keymapper.base.system.notifications.NotificationController.Companion.ID_SYSTEM_BRIDGE_STATUS
import io.github.sds100.keymapper.base.utils.ui.ResourceProvider
import io.github.sds100.keymapper.common.BuildConfigProvider
import io.github.sds100.keymapper.common.notifications.KMNotificationAction
import io.github.sds100.keymapper.common.utils.Clock
import io.github.sds100.keymapper.data.Keys
import io.github.sds100.keymapper.data.PreferenceDefaults
import io.github.sds100.keymapper.data.repositories.PreferenceRepository
import io.github.sds100.keymapper.sysbridge.manager.SystemBridgeConnectionManager
import io.github.sds100.keymapper.sysbridge.manager.SystemBridgeConnectionState
import io.github.sds100.keymapper.sysbridge.manager.isConnected
import io.github.sds100.keymapper.sysbridge.service.SystemBridgeSetupController
import io.github.sds100.keymapper.system.network.NetworkAdapter
import io.github.sds100.keymapper.system.notifications.NotificationAdapter
import io.github.sds100.keymapper.system.notifications.NotificationModel
import io.github.sds100.keymapper.system.permissions.Permission
import io.github.sds100.keymapper.system.permissions.PermissionAdapter
import io.github.sds100.keymapper.system.root.SuAdapter
import io.github.sds100.keymapper.system.shizuku.ShizukuAdapter
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/**
 * This class handles auto starting the system bridge when Key Mapper is launched and when
 * the System Bridge is killed not due to the user.
 */
@Singleton
class SystemBridgeAutoStarter @Inject constructor(
    private val coroutineScope: CoroutineScope,
    private val buildConfig: BuildConfigProvider,
    private val clock: Clock,
    private val suAdapter: SuAdapter,
    private val shizukuAdapter: ShizukuAdapter,
    private val connectionManager: SystemBridgeConnectionManager,
    private val setupController: SystemBridgeSetupController,
    private val preferences: PreferenceRepository,
    private val networkAdapter: NetworkAdapter,
    private val permissionAdapter: PermissionAdapter,
    private val notificationAdapter: NotificationAdapter,
    private val resourceProvider: ResourceProvider,
) : ResourceProvider by resourceProvider {

    private enum class AutoStartType {
        ADB,
        SHIZUKU,
        ROOT,
    }

    private sealed class AutoStartEligibility {
        data class Eligible(val type: AutoStartType) : AutoStartEligibility()
        sealed class NotEligible : AutoStartEligibility() {
            data object WiFiDisconnected : NotEligible()
            data object AutoStartCooldown : NotEligible()
            data object WriteSecureSettingsRevoked : NotEligible()
            data object AdbUnpaired : NotEligible()

            /**
             * Android 18+ denies Key Mapper turning on wireless debugging. See #2341.
             */
            data object WirelessDebuggingOff : NotEligible()
            data object ShizukuRootRequired : NotEligible()
            data object SystemBridgeStoppedByUser : NotEligible()
            data object NotUsedBefore : NotEligible()
            data object EmergencyKilled : NotEligible()
            data object AutoStartDisabled : NotEligible()
            data object SystemBridgeConnected : NotEligible()
        }
    }

    // Use flatMapLatest so that any calls to ADB are only done if strictly necessary.
    @SuppressLint("NewApi")
    @OptIn(ExperimentalCoroutinesApi::class)
    private val autoStartTypeFlow: Flow<AutoStartEligibility> =
        suAdapter.isRootGranted
            .filterNotNull()
            .flatMapLatest { isRooted ->
                if (isRooted) {
                    return@flatMapLatest flowOf(AutoStartEligibility.Eligible(AutoStartType.ROOT))
                }

                val useShizukuFlow =
                    combine(
                        shizukuAdapter.isStarted,
                        permissionAdapter.isGrantedFlow(Permission.SHIZUKU),
                    ) { isStarted, isGranted ->
                        isStarted && isGranted
                    }

                useShizukuFlow.flatMapLatest { useShizuku ->
                    if (useShizuku) {
                        Timber.i("autoStartTypeFlow: Use shizuku")
                        flowOf(AutoStartEligibility.Eligible(AutoStartType.SHIZUKU))
                    } else if (buildConfig.sdkInt >= Build.VERSION_CODES.R) {
                        Timber.i("autoStartTypeFlow: Do not use shizuku")
                        combine(
                            permissionAdapter.isGrantedFlow(Permission.WRITE_SECURE_SETTINGS),
                            networkAdapter.isWifiConnected,
                        ) { isWriteSecureSettingsGranted, isWifiConnected ->
                            Timber.i(
                                "autoStartTypeFlow: Write secure settings: $isWriteSecureSettingsGranted, Wifi connected: $isWifiConnected",
                            )
                            when {
                                !isWifiConnected -> {
                                    AutoStartEligibility.NotEligible.WiFiDisconnected
                                }

                                !isWriteSecureSettingsGranted -> {
                                    AutoStartEligibility.NotEligible.WriteSecureSettingsRevoked
                                }

                                isAdbPaired == false ||
                                    !setupController.isAdbPaired()
                                        .also { isAdbPaired = it } -> {
                                    // The pairing check fails if wireless debugging is off and
                                    // Key Mapper can't turn it on.
                                    if (setupController.isAdbSettingsWriteBlocked()) {
                                        AutoStartEligibility.NotEligible.WirelessDebuggingOff
                                    } else {
                                        AutoStartEligibility.NotEligible.AdbUnpaired
                                    }
                                }

                                else -> {
                                    AutoStartEligibility.Eligible(AutoStartType.ADB)
                                }
                            }
                        }
                    } else {
                        flowOf(AutoStartEligibility.NotEligible.ShizukuRootRequired)
                    }
                }
            }

    /**
     * This emits values when the system bridge needs restarting after it being killed.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val autoStartFlow: Flow<AutoStartEligibility> =
        connectionManager.connectionState.flatMapLatest { connectionState ->
            if (connectionState is SystemBridgeConnectionState.Connected) {
                // Reset this flag so it checks its paired next time.
                isAdbPaired = null
            }

            getAutoStartEligibility(connectionState)
        }

    /**
     * Null if it hasn't been checked before or it is cleared so it is checked again.
     */
    private var isAdbPaired: Boolean? = null

    /**
     * Whether the system bridge can be restarted once more despite being auto started less than
     * 5 minutes ago, because something else can kill it once while booting (see issue #2305).
     * This is deliberately not persisted and starts as false. If a loop also kills Key Mapper's
     * process then the new process must still be stopped by the persisted auto start time.
     */
    private var canQuickRetry: Boolean = false

    /**
     * This must only be called once in the application lifecycle
     */
    fun init() {
        coroutineScope.launch {
            Timber.i(
                "SystemBridgeAutoStarter init: time since boot=${clock.elapsedRealtime() / 1000} seconds. unix timestamp=${clock.unixTimestamp()}",
            )

            if (BuildConfig.DEBUG && connectionManager.isConnected()) {
                delay(1.seconds)
                // This is useful when developing and need to restart the system bridge
                // after making changes to it.
                Timber.w("Restarting system bridge on debug build.")

                connectionManager.restartSystemBridge()
            }

            // Wait 5 seconds for the system bridge to potentially connect itself to Key Mapper
            // before deciding whether to start it.
            delay(5.seconds)

            handleAutoStartFromPreVersion4()

            // The flow below must not start it a second time if that auto start failed.
            canQuickRetry = false

            autoStartFlow
                .distinctUntilChanged() // Must come before the filterNotNull
                .collectLatest(::processAutoStartEligibility)
        }
    }

    private suspend fun getAutoStartEligibility(
        connectionState: SystemBridgeConnectionState,
    ): Flow<AutoStartEligibility> {
        return when {
            connectionState !is SystemBridgeConnectionState.Disconnected ->
                flowOf(AutoStartEligibility.NotEligible.SystemBridgeConnected)

            connectionState.isStoppedByUser ->
                flowOf(AutoStartEligibility.NotEligible.SystemBridgeStoppedByUser)

            !getIsUsedBefore() -> flowOf(AutoStartEligibility.NotEligible.NotUsedBefore)

            getIsStoppedByUser() ->
                flowOf(AutoStartEligibility.NotEligible.SystemBridgeStoppedByUser)

            isSystemBridgeEmergencyKilled() ->
                flowOf(AutoStartEligibility.NotEligible.EmergencyKilled)

            !isAutoStartEnabled() -> flowOf(AutoStartEligibility.NotEligible.AutoStartDisabled)

            isWithinAutoStartCooldown() ->
                flowOf(AutoStartEligibility.NotEligible.AutoStartCooldown)

            else -> autoStartTypeFlow
        }
    }

    private suspend fun processAutoStartEligibility(eligibility: AutoStartEligibility) {
        when (eligibility) {
            is AutoStartEligibility.Eligible -> autoStart(eligibility.type)

            AutoStartEligibility.NotEligible.AutoStartCooldown -> {
                // Do not autostart if the system bridge was killed shortly after.
                // This prevents infinite loops happening.
                Timber.w(
                    "Not auto starting the system bridge because it was last auto started less than 5 mins ago",
                )
                showSystemBridgeKilledNotification(
                    getString(R.string.system_bridge_died_notification_not_restarting_text),
                )
            }

            AutoStartEligibility.NotEligible.WiFiDisconnected ->
                // Do not show the notification it previously determined that ADB
                // was not paired correctly. This prevents the wifi disconnected notification
                // from repeatedly showing every time the phone disconnects from WiFi. Connecting
                // to WiFi won't fix the problem so stop spamming the user.
                if (isAdbPaired != false) {
                    showWiFiDisconnectedNotification()
                }

            AutoStartEligibility.NotEligible.AdbUnpaired -> showAutoStartFailedNotification()

            AutoStartEligibility.NotEligible.WirelessDebuggingOff -> {
                showEnableWirelessDebuggingNotification(5.minutes)

                if (buildConfig.sdkInt >= Build.VERSION_CODES.R &&
                    setupController.awaitWirelessDebugging(5.minutes)
                ) {
                    // Check the pairing again now wireless debugging is on.
                    isAdbPaired = null
                    autoStart(AutoStartType.ADB)
                }
            }

            else -> {
                Timber.w("Not auto starting the system bridge: $eligibility")
            }
        }
    }

    private suspend fun handleAutoStartFromPreVersion4() {
        @Suppress("DEPRECATION")
        val upgradedFromPreVersion4 =
            preferences.get(Keys.handledUpgradeToExpertMode).first() == null

        if (!upgradedFromPreVersion4) {
            return
        }

        val isRooted: Boolean = withTimeoutOrNull(1.seconds) {
            suAdapter.isRootGranted.filterNotNull().first()
        } ?: false

        if (isRooted) {
            Timber.i(
                "Auto starting system bridge because upgraded from pre version 4.0 and was rooted",
            )

            autoStart(AutoStartType.ROOT)
            preferences.set(Keys.handledUpgradeToExpertMode, true)
            preferences.set(Keys.keyEventActionsUseSystemBridge, true)
            return
        }

        // Try Shizuku after the root check because root is more reliable.
        val isShizukuStarted: Boolean = shizukuAdapter.isStarted.value

        if (isShizukuStarted) {
            Timber.i(
                "Auto starting system bridge because upgraded from pre version 4.0 and Shizuku was started",
            )

            autoStart(AutoStartType.SHIZUKU)
            preferences.set(Keys.handledUpgradeToExpertMode, true)
            preferences.set(Keys.keyEventActionsUseSystemBridge, true)
            return
        }
    }

    private suspend fun autoStart(type: AutoStartType) {
        if (connectionManager.isConnected()) {
            Timber.i("Not auto starting with $type because already connected.")
            return
        }

        // Return before setting the auto start time, otherwise the cooldown would block
        // auto starting again once the storage becomes available.
        if (!connectionManager.canStartSystemBridge()) {
            Timber.w("Not auto starting with $type because the storage is unavailable.")
            return
        }

        // This must be read before saving the new auto start time below.
        canQuickRetry = !hasRecentAutoStart()

        // This must use the unix timestamp and not a time relative to the uptime of the device.
        // Otherwise, it may not autostart on reboot if it started earlier than when it last auto
        // started relative to the last boot.
        preferences.set(Keys.systemBridgeLastAutoStartTime, clock.unixTimestamp())

        when (type) {
            AutoStartType.ADB -> {
                Timber.i("Auto starting system bridge with ADB")
                showAutoStartNotification(
                    getString(
                        R.string.expert_mode_setup_notification_auto_start_system_bridge_adb_text,
                    ),
                )

                setupController.autoStartWithAdb()
            }

            AutoStartType.SHIZUKU -> {
                Timber.i("Auto starting system bridge with Shizuku")
                showAutoStartNotification(
                    getString(
                        R.string.expert_mode_setup_notification_auto_start_system_bridge_shizuku,
                    ),
                )
                connectionManager.startWithShizuku()
            }

            AutoStartType.ROOT -> {
                Timber.i("Auto starting system bridge with root")
                showAutoStartNotification(
                    getString(
                        R.string.expert_mode_setup_notification_auto_start_system_bridge_root_text,
                    ),
                )
                connectionManager.startWithRoot()
            }
        }

        // Wait 30 seconds for it to start, and if not then show failed notification.
        try {
            withTimeout(30.seconds) {
                connectionManager.connectionState.first {
                    it is SystemBridgeConnectionState.Connected
                }
            }

            showSystemBridgeStartedNotification()
        } catch (_: TimeoutCancellationException) {
            showAutoStartFailedNotification()
        }
    }

    private suspend fun getIsUsedBefore(): Boolean {
        return preferences.get(Keys.isSystemBridgeUsed).first() ?: false
    }

    private suspend fun getIsStoppedByUser(): Boolean {
        return preferences.get(Keys.isSystemBridgeStoppedByUser).first() ?: false
    }

    private suspend fun isSystemBridgeEmergencyKilled(): Boolean {
        return preferences.get(Keys.isSystemBridgeEmergencyKilled).first() == true
    }

    /**
     * Whether the system bridge died less than 5 minutes after the previous time it was
     * auto started and the one quick retry has been used.
     */
    private suspend fun isWithinAutoStartCooldown(): Boolean {
        return hasRecentAutoStart() && !canQuickRetry
    }

    /**
     * Whether the system bridge was auto started less than 5 minutes ago and the user has not
     * started it manually since.
     */
    private suspend fun hasRecentAutoStart(): Boolean {
        val lastAutoStartTime = preferences.get(Keys.systemBridgeLastAutoStartTime).first()
        val lastManualStartTime = preferences.get(Keys.systemBridgeLastManualStartTime).first()
        val currentTime = clock.unixTimestamp()

        if (lastAutoStartTime == null) {
            return false
        }

        // If the user started it manually after the last auto start then ignore the cooldown.
        if (lastManualStartTime != null &&
            lastManualStartTime >= lastAutoStartTime
        ) {
            return false
        }

        return currentTime >= lastAutoStartTime &&
            currentTime - lastAutoStartTime < (5 * 60)
    }

    private suspend fun isAutoStartEnabled(): Boolean {
        return preferences.get(Keys.isSystemBridgeKeepAliveEnabled)
            .map { it ?: PreferenceDefaults.EXPERT_MODE_KEEP_ALIVE }
            .first()
    }

    private fun showSystemBridgeKilledNotification(text: String) {
        val model = NotificationModel(
            id = ID_SYSTEM_BRIDGE_STATUS,
            channel = CHANNEL_SETUP_ASSISTANT,
            title = getString(R.string.system_bridge_died_notification_title),
            text = text,
            icon = R.drawable.offline_bolt_24px,
            showOnLockscreen = true,
            onGoing = false,
            priority = NotificationCompat.PRIORITY_MAX,
            autoCancel = true,
            onClickAction = KMNotificationAction.Activity.MainActivity(
                BaseMainActivity.ACTION_START_SYSTEM_BRIDGE,
            ),
            bigTextStyle = true,
        )
        notificationAdapter.showNotification(model)
    }

    private fun showAutoStartNotification(text: String) {
        val model = NotificationModel(
            id = ID_SYSTEM_BRIDGE_STATUS,
            title = getString(
                R.string.expert_mode_setup_notification_auto_start_system_bridge_title,
            ),
            text = text,
            channel = CHANNEL_SETUP_ASSISTANT,
            icon = R.drawable.offline_bolt_24px,
            priority = NotificationCompat.PRIORITY_MAX,
            onGoing = true,
            showIndeterminateProgress = true,
            showOnLockscreen = true,
        )

        notificationAdapter.showNotification(model)
    }

    private fun showWiFiDisconnectedNotification() {
        val model = NotificationModel(
            id = ID_SYSTEM_BRIDGE_STATUS,
            title = getString(
                R.string.system_bridge_wifi_disconnected_notification_title,
            ),
            text = getString(R.string.system_bridge_wifi_disconnected_notification_text),
            onClickAction = KMNotificationAction.Activity.MainActivity(
                BaseMainActivity.ACTION_START_SYSTEM_BRIDGE,
            ),
            channel = CHANNEL_SETUP_ASSISTANT,
            icon = R.drawable.offline_bolt_24px,
            priority = NotificationCompat.PRIORITY_MAX,
            onGoing = false,
            showOnLockscreen = true,
        )

        notificationAdapter.showNotification(model)
    }

    private fun showAutoStartFailedNotification() {
        val model = NotificationModel(
            id = ID_SYSTEM_BRIDGE_STATUS,
            title = getString(
                R.string.expert_mode_setup_notification_start_system_bridge_failed_title,
            ),
            text = getString(
                R.string.expert_mode_setup_notification_start_system_bridge_failed_text,
            ),
            channel = CHANNEL_SETUP_ASSISTANT,
            icon = R.drawable.offline_bolt_24px,
            onGoing = false,
            showOnLockscreen = true,
            autoCancel = true,
            priority = NotificationCompat.PRIORITY_MAX,
            onClickAction = KMNotificationAction.Activity.MainActivity(
                BaseMainActivity.ACTION_START_SYSTEM_BRIDGE,
            ),
        )

        notificationAdapter.showNotification(model)
    }

    private fun showEnableWirelessDebuggingNotification(timeout: Duration) {
        val model = NotificationModel(
            id = ID_SYSTEM_BRIDGE_STATUS,
            title = getString(R.string.expert_mode_enable_wireless_debugging_notification_title),
            text = getString(R.string.expert_mode_enable_wireless_debugging_notification_text),
            channel = CHANNEL_SETUP_ASSISTANT,
            icon = R.drawable.offline_bolt_24px,
            onGoing = false,
            showOnLockscreen = true,
            autoCancel = true,
            priority = NotificationCompat.PRIORITY_MAX,
            onClickAction = KMNotificationAction.Activity.WirelessDebuggingSettings,
            bigTextStyle = true,
            timeoutMs = timeout.inWholeMilliseconds,
        )

        notificationAdapter.showNotification(model)
    }

    private fun showSystemBridgeStartedNotification() {
        val model = NotificationModel(
            id = ID_SYSTEM_BRIDGE_STATUS,
            title = getString(R.string.expert_mode_setup_notification_system_bridge_started_title),
            text = getString(R.string.expert_mode_setup_notification_system_bridge_started_text),
            channel = CHANNEL_SETUP_ASSISTANT,
            icon = R.drawable.offline_bolt_24px,
            onGoing = false,
            showOnLockscreen = false,
            autoCancel = true,
            timeoutMs = 5000,
        )

        notificationAdapter.showNotification(model)
    }
}
