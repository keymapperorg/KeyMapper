package io.github.sds100.keymapper.base.expertmode

import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import io.github.sds100.keymapper.base.BaseMainActivity
import io.github.sds100.keymapper.base.R
import io.github.sds100.keymapper.base.repositories.FakePreferenceRepository
import io.github.sds100.keymapper.base.system.notifications.NotificationController
import io.github.sds100.keymapper.base.utils.TestBuildConfigProvider
import io.github.sds100.keymapper.base.utils.TestScopeClock
import io.github.sds100.keymapper.base.utils.ui.ResourceProvider
import io.github.sds100.keymapper.base.utils.ui.ResourceProviderImpl
import io.github.sds100.keymapper.common.notifications.KMNotificationAction
import io.github.sds100.keymapper.data.Keys
import io.github.sds100.keymapper.sysbridge.manager.SystemBridgeConnectionManager
import io.github.sds100.keymapper.sysbridge.manager.SystemBridgeConnectionState
import io.github.sds100.keymapper.sysbridge.service.SystemBridgeSetupController
import io.github.sds100.keymapper.system.network.NetworkAdapter
import io.github.sds100.keymapper.system.notifications.NotificationAdapter
import io.github.sds100.keymapper.system.notifications.NotificationModel
import io.github.sds100.keymapper.system.permissions.Permission
import io.github.sds100.keymapper.system.permissions.PermissionAdapter
import io.github.sds100.keymapper.system.root.SuAdapter
import io.github.sds100.keymapper.system.shizuku.ShizukuAdapter
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.hamcrest.CoreMatchers.`is`
import org.hamcrest.MatcherAssert.assertThat
import org.hamcrest.Matchers.closeTo
import org.hamcrest.Matchers.nullValue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.InOrder
import org.mockito.junit.MockitoJUnit
import org.mockito.junit.MockitoRule
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.atLeast
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.doSuspendableAnswer
import org.mockito.kotlin.inOrder
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.mockito.verification.VerificationMode
import org.robolectric.RobolectricTestRunner

@ExperimentalCoroutinesApi
@RunWith(RobolectricTestRunner::class)
class SystemBridgeAutoStarterTest {

    @get:Rule
    val mockitoRule: MockitoRule = MockitoJUnit.rule()

    private val testDispatcher = UnconfinedTestDispatcher()
    private val testCoroutineScope = TestScope(testDispatcher)

    private lateinit var systemBridgeAutoStarter: SystemBridgeAutoStarter

    private lateinit var testScopeClock: TestScopeClock
    private lateinit var mockSuAdapter: SuAdapter
    private lateinit var mockShizukuAdapter: ShizukuAdapter
    private lateinit var mockConnectionManager: SystemBridgeConnectionManager
    private lateinit var mockSetupController: SystemBridgeSetupController
    private lateinit var fakePreferences: FakePreferenceRepository
    private lateinit var mockNetworkAdapter: NetworkAdapter
    private lateinit var mockPermissionAdapter: PermissionAdapter
    private lateinit var mockNotificationAdapter: NotificationAdapter
    private lateinit var resourceProvider: ResourceProvider
    private lateinit var testBuildConfig: TestBuildConfigProvider

    private lateinit var isRootGrantedFlow: MutableStateFlow<Boolean>
    private lateinit var shizukuIsStartedFlow: MutableStateFlow<Boolean>
    private lateinit var connectionStateFlow: MutableStateFlow<SystemBridgeConnectionState>
    private lateinit var isWifiConnectedFlow: MutableStateFlow<Boolean>
    private lateinit var writeSecureSettingsGrantedFlow: MutableStateFlow<Boolean>
    private lateinit var shizukuPermissionGrantedFlow: MutableStateFlow<Boolean>

    @Before
    fun init() {
        isRootGrantedFlow = MutableStateFlow(false)
        shizukuIsStartedFlow = MutableStateFlow(false)
        connectionStateFlow = MutableStateFlow(
            SystemBridgeConnectionState.Disconnected(
                time = testCoroutineScope.testScheduler.currentTime,
                isStoppedByUser = false,
            ),
        )
        isWifiConnectedFlow = MutableStateFlow(false)
        writeSecureSettingsGrantedFlow = MutableStateFlow(false)
        shizukuPermissionGrantedFlow = MutableStateFlow(false)

        mockSuAdapter = mock {
            on { isRootGranted } doReturn isRootGrantedFlow
        }

        mockShizukuAdapter = mock {
            on { isStarted } doReturn shizukuIsStartedFlow
        }

        mockConnectionManager = mock {
            on { connectionState } doReturn connectionStateFlow
            onBlocking { canStartSystemBridge() } doReturn true
        }

        mockSetupController = mock()
        runBlocking {
            whenever(mockSetupController.isAdbPaired()).doReturn(false)
        }

        fakePreferences = FakePreferenceRepository()

        mockNetworkAdapter = mock {
            on { isWifiConnected } doReturn isWifiConnectedFlow
        }

        mockPermissionAdapter = mock {
            on { isGrantedFlow(Permission.WRITE_SECURE_SETTINGS) } doReturn
                writeSecureSettingsGrantedFlow
            on { isGrantedFlow(Permission.SHIZUKU) } doReturn shizukuPermissionGrantedFlow
        }

        mockNotificationAdapter = mock()

        resourceProvider = ResourceProviderImpl(ApplicationProvider.getApplicationContext())

        testScopeClock = TestScopeClock(testCoroutineScope)

        testBuildConfig = TestBuildConfigProvider(sdkInt = 30)

        systemBridgeAutoStarter = SystemBridgeAutoStarter(
            coroutineScope = testCoroutineScope,
            clock = testScopeClock,
            suAdapter = mockSuAdapter,
            shizukuAdapter = mockShizukuAdapter,
            connectionManager = mockConnectionManager,
            setupController = mockSetupController,
            preferences = fakePreferences,
            networkAdapter = mockNetworkAdapter,
            permissionAdapter = mockPermissionAdapter,
            notificationAdapter = mockNotificationAdapter,
            resourceProvider = resourceProvider,
            buildConfig = testBuildConfig,
        )
    }

    private fun InOrder.verifyNotificationText(verificationMode: VerificationMode, text: String) {
        val argument = argumentCaptor<NotificationModel>()
        verify(mockNotificationAdapter, verificationMode).showNotification(argument.capture())

        assertThat(
            argument.firstValue.text,
            `is`(text),
        )
    }

    @Test
    fun `auto start time is saved as unix timestamp`() = runTest(testDispatcher) {
        fakePreferences.set(Keys.isSystemBridgeKeepAliveEnabled, true)
        fakePreferences.set(Keys.isSystemBridgeUsed, true)

        whenever(mockSetupController.isAdbPaired()).thenReturn(true)
        isWifiConnectedFlow.value = true
        writeSecureSettingsGrantedFlow.value = true

        systemBridgeAutoStarter.init()
        advanceUntilIdle()

        val actual = fakePreferences.get(Keys.systemBridgeLastAutoStartTime).first()
        assertThat(actual!!.toDouble(), closeTo(testScopeClock.unixTimestamp().toDouble(), 5.0))
    }

    @Test
    fun `auto start within 60 seconds of booting`() = runTest(testDispatcher) {
        fakePreferences.set(Keys.isSystemBridgeKeepAliveEnabled, true)
        fakePreferences.set(Keys.isSystemBridgeUsed, true)

        whenever(mockSetupController.isAdbPaired()).thenReturn(true)
        isWifiConnectedFlow.value = true
        writeSecureSettingsGrantedFlow.value = true

        systemBridgeAutoStarter.init()
        advanceUntilIdle()

        verify(mockSetupController).autoStartWithAdb()
    }

    @Test
    fun `auto start 5 minutes after booting`() = runTest(testDispatcher) {
        fakePreferences.set(Keys.isSystemBridgeKeepAliveEnabled, true)
        fakePreferences.set(Keys.isSystemBridgeUsed, true)

        whenever(mockSetupController.isAdbPaired()).thenReturn(true)
        isWifiConnectedFlow.value = true
        writeSecureSettingsGrantedFlow.value = true

        advanceTimeBy(310_000)
        systemBridgeAutoStarter.init()
        advanceUntilIdle()

        verify(mockSetupController).autoStartWithAdb()
    }

    @Test
    fun `do not auto start with ADB if WRITE_SECURE_SETTINGS is denied`() =
        runTest(testDispatcher) {
            advanceTimeBy(5000L)
            fakePreferences.set(Keys.isSystemBridgeKeepAliveEnabled, true)

            writeSecureSettingsGrantedFlow.value = false
            isWifiConnectedFlow.value = false

            systemBridgeAutoStarter.init()
            advanceUntilIdle()

            verify(mockSetupController, never()).autoStartWithAdb()
        }

    @Test
    fun `do not auto start with ADB if wifi is disconnected`() = runTest(testDispatcher) {
        fakePreferences.set(Keys.isSystemBridgeKeepAliveEnabled, true)
        writeSecureSettingsGrantedFlow.value = true
        isWifiConnectedFlow.value = false

        systemBridgeAutoStarter.init()
        advanceUntilIdle()

        verify(mockSetupController, never()).autoStartWithAdb()
    }

    @Test
    fun `auto start with shizuku on Android 10`() = runTest(testDispatcher) {
        fakePreferences.set(Keys.isSystemBridgeKeepAliveEnabled, true)
        fakePreferences.set(Keys.isSystemBridgeUsed, true)

        testBuildConfig.sdkInt = 29
        isRootGrantedFlow.value = false
        shizukuIsStartedFlow.value = true
        shizukuPermissionGrantedFlow.value = true

        systemBridgeAutoStarter.init()
        advanceUntilIdle()

        verify(mockConnectionManager).startWithShizuku()
    }

    @Test
    fun `auto start with root on Android 9`() = runTest(testDispatcher) {
        fakePreferences.set(Keys.isSystemBridgeKeepAliveEnabled, true)
        fakePreferences.set(Keys.isSystemBridgeUsed, true)

        testBuildConfig.sdkInt = 28
        isRootGrantedFlow.value = true

        systemBridgeAutoStarter.init()
        advanceUntilIdle()

        verify(mockConnectionManager).startWithRoot()
    }

    @Test
    fun `auto start from pre version 4 when rooted and it was never used before`() =
        runTest(testDispatcher) {
            isRootGrantedFlow.value = true
            fakePreferences.set(Keys.isSystemBridgeUsed, null)
            fakePreferences.set(Keys.handledUpgradeToExpertMode, null)

            systemBridgeAutoStarter.init()
            advanceUntilIdle()

            verify(mockConnectionManager).startWithRoot()
        }

    @Test
    fun `auto start from pre version 4 when shizuku is started and it was never used before`() =
        runTest(testDispatcher) {
            shizukuIsStartedFlow.value = true
            shizukuPermissionGrantedFlow.value = true
            fakePreferences.set(Keys.isSystemBridgeUsed, null)
            fakePreferences.set(Keys.handledUpgradeToExpertMode, null)

            systemBridgeAutoStarter.init()
            advanceUntilIdle()

            verify(mockConnectionManager).startWithShizuku()
        }

    @Test
    fun `set key event actions to use system bridge when upgrading to version 4 and rooted`() =
        runTest(testDispatcher) {
            isRootGrantedFlow.value = true
            fakePreferences.set(Keys.isSystemBridgeUsed, null)
            fakePreferences.set(Keys.handledUpgradeToExpertMode, null)

            systemBridgeAutoStarter.init()
            advanceUntilIdle()

            assertThat(fakePreferences.get(Keys.keyEventActionsUseSystemBridge).first(), `is`(true))
        }

    @Test
    fun `set key event actions to use system bridge when upgrading to version 4 and shizuku is started`() =
        runTest(testDispatcher) {
            shizukuIsStartedFlow.value = true
            shizukuPermissionGrantedFlow.value = true
            fakePreferences.set(Keys.isSystemBridgeUsed, null)
            fakePreferences.set(Keys.handledUpgradeToExpertMode, null)

            systemBridgeAutoStarter.init()
            advanceUntilIdle()

            assertThat(fakePreferences.get(Keys.keyEventActionsUseSystemBridge).first(), `is`(true))
        }

    @Test
    fun `prioritize auto starting with root if shizuku also started`() = runTest(testDispatcher) {
        advanceTimeBy(1_000_000L)
        isRootGrantedFlow.value = true
        shizukuIsStartedFlow.value = true
        shizukuPermissionGrantedFlow.value = true
        fakePreferences.set(Keys.isSystemBridgeUsed, true)

        systemBridgeAutoStarter.init()
        advanceUntilIdle()

        verify(mockConnectionManager).startWithRoot()
    }

    @Test
    fun `do not auto start from pre version 4 when shizuku permission granted but not started`() =
        runTest(testDispatcher) {
            advanceTimeBy(1_000_000L)
            shizukuIsStartedFlow.value = false
            shizukuPermissionGrantedFlow.value = true

            systemBridgeAutoStarter.init()
            advanceUntilIdle()

            verify(mockConnectionManager, never()).startWithShizuku()
        }

    @Test
    fun `do not auto start or start the cooldown when the storage is unavailable`() =
        runTest(testDispatcher) {
            advanceTimeBy(1_000_000L)
            whenever(mockConnectionManager.canStartSystemBridge()).thenReturn(false)
            isRootGrantedFlow.value = true
            fakePreferences.set(Keys.isSystemBridgeEmergencyKilled, false)
            fakePreferences.set(Keys.isSystemBridgeUsed, true)

            systemBridgeAutoStarter.init()
            advanceUntilIdle()

            verify(mockConnectionManager, never()).startWithRoot()
            assertThat(
                fakePreferences.get(Keys.systemBridgeLastAutoStartTime).first(),
                `is`(nullValue()),
            )
        }

    @Test
    fun `auto start with root`() = runTest(testDispatcher) {
        advanceTimeBy(1_000_000L)
        isRootGrantedFlow.value = true
        fakePreferences.set(Keys.isSystemBridgeEmergencyKilled, false)
        fakePreferences.set(Keys.isSystemBridgeUsed, true)

        systemBridgeAutoStarter.init()
        advanceUntilIdle()

        verify(mockConnectionManager).startWithRoot()
    }

    @Test
    fun `do not auto start when emergency killed`() = runTest(testDispatcher) {
        isRootGrantedFlow.value = true
        fakePreferences.set(Keys.isSystemBridgeEmergencyKilled, true)
        fakePreferences.set(Keys.handledUpgradeToExpertMode, true)

        systemBridgeAutoStarter.init()
        advanceUntilIdle()

        verify(mockConnectionManager, never()).startWithRoot()
        verify(mockConnectionManager, never()).startWithShizuku()
        verify(mockSetupController, never()).autoStartWithAdb()
    }

    @Test
    fun `auto start with shizuku when shizuku is available`() = runTest(testDispatcher) {
        fakePreferences.set(Keys.isSystemBridgeKeepAliveEnabled, true)
        fakePreferences.set(Keys.isSystemBridgeUsed, true)
        shizukuIsStartedFlow.value = true
        shizukuPermissionGrantedFlow.value = true

        systemBridgeAutoStarter.init()
        advanceUntilIdle()

        verify(mockConnectionManager).startWithShizuku()
    }

    @Test
    fun `auto start with Shizuku if Shizuku takes a minute to connect`() = runTest(testDispatcher) {
        fakePreferences.set(Keys.isSystemBridgeKeepAliveEnabled, true)
        fakePreferences.set(Keys.isSystemBridgeUsed, true)

        // Initially Shizuku is disconnected, and is connected 50 seconds after booting
        // The permission reads as denied until the binder is received.
        shizukuIsStartedFlow.value = false
        shizukuPermissionGrantedFlow.value = false

        inOrder(mockConnectionManager) {
            systemBridgeAutoStarter.init()
            advanceTimeBy(50000)
            verify(mockConnectionManager, never()).startWithShizuku()

            // Shizuku starts
            shizukuIsStartedFlow.value = true
            shizukuPermissionGrantedFlow.value = true

            advanceTimeBy(20000)
            verify(mockConnectionManager).startWithShizuku()
        }
    }

    @Test
    fun `auto start with ADB if WiFi takes a minute to connect`() = runTest(testDispatcher) {
        fakePreferences.set(Keys.isSystemBridgeKeepAliveEnabled, true)
        fakePreferences.set(Keys.isSystemBridgeUsed, true)

        whenever(mockSetupController.isAdbPaired()).thenReturn(true)
        writeSecureSettingsGrantedFlow.value = true

        // Initially the wifi is disconnected, and is connected 50 seconds after booting
        isWifiConnectedFlow.value = false

        inOrder(mockSetupController) {
            systemBridgeAutoStarter.init()
            advanceTimeBy(50000)
            verify(mockSetupController, never()).autoStartWithAdb()

            // Connect to Wi-Fi network
            isWifiConnectedFlow.value = true

            advanceTimeBy(20000)
            verify(mockSetupController).autoStartWithAdb()
        }
    }

    @Test
    fun `do not auto start when auto start is disabled`() = runTest(testDispatcher) {
        fakePreferences.set(Keys.isSystemBridgeKeepAliveEnabled, false)
        fakePreferences.set(Keys.handledUpgradeToExpertMode, true)
        isRootGrantedFlow.value = true

        systemBridgeAutoStarter.init()
        advanceUntilIdle()

        verify(mockConnectionManager, never()).startWithRoot()
        verify(mockConnectionManager, never()).startWithShizuku()
        verify(mockSetupController, never()).autoStartWithAdb()
    }

    @Test
    fun `do not auto start when already connected`() = runTest(testDispatcher) {
        fakePreferences.set(Keys.isSystemBridgeKeepAliveEnabled, true)
        systemBridgeAutoStarter.init()
        advanceTimeBy(5000)

        // The system bridge connects during init()
        connectionStateFlow.value = SystemBridgeConnectionState.Connected(time = 1000)

        advanceUntilIdle()

        verify(mockConnectionManager, never()).startWithRoot()
        verify(mockConnectionManager, never()).startWithShizuku()
        verify(mockSetupController, never()).autoStartWithAdb()
    }

    @Test
    fun `show notification when auto starting`() = runTest(testDispatcher) {
        fakePreferences.set(Keys.isSystemBridgeKeepAliveEnabled, true)
        fakePreferences.set(Keys.isSystemBridgeUsed, true)

        whenever(mockSetupController.isAdbPaired()).thenReturn(true)
        isWifiConnectedFlow.value = true
        writeSecureSettingsGrantedFlow.value = true

        inOrder(mockNotificationAdapter) {
            systemBridgeAutoStarter.init()
            advanceTimeBy(10000)

            // Show the notification that it is auto starting
            verify(mockNotificationAdapter).showNotification(any())

            // Set the state as connected within the timeout
            connectionStateFlow.value = SystemBridgeConnectionState.Connected(time = 10000)
            advanceUntilIdle()
            // Do not show another notification after the timeout
            verify(mockNotificationAdapter, never()).showNotification(any())
        }
    }

    @Test
    fun `show wifi disconnected notification when auto starting`() = runTest(testDispatcher) {
        fakePreferences.set(Keys.isSystemBridgeKeepAliveEnabled, true)
        fakePreferences.set(Keys.isSystemBridgeUsed, true)
        isWifiConnectedFlow.value = false
        writeSecureSettingsGrantedFlow.value = true

        inOrder(mockNotificationAdapter) {
            systemBridgeAutoStarter.init()
            advanceTimeBy(10000)

            val expectedModel = NotificationModel(
                id = NotificationController.ID_SYSTEM_BRIDGE_STATUS,
                channel = NotificationController.CHANNEL_SETUP_ASSISTANT,
                title = resourceProvider.getString(
                    R.string.system_bridge_wifi_disconnected_notification_title,
                ),
                text = resourceProvider.getString(
                    R.string.system_bridge_wifi_disconnected_notification_text,
                ),
                icon = R.drawable.offline_bolt_24px,
                onClickAction = KMNotificationAction.Activity.MainActivity(
                    action = BaseMainActivity.ACTION_START_SYSTEM_BRIDGE,
                ),
                priority = NotificationCompat.PRIORITY_MAX,
                showOnLockscreen = true,
                onGoing = false,
            )
            verify(mockNotificationAdapter).showNotification(expectedModel)
        }
    }

    /**
     * See #2341.
     */
    @Test
    fun `show wireless debugging notification and auto start once it is turned on when Android blocks turning it on`() =
        runTest(testDispatcher) {
            fakePreferences.set(Keys.isSystemBridgeKeepAliveEnabled, true)
            fakePreferences.set(Keys.isSystemBridgeUsed, true)
            writeSecureSettingsGrantedFlow.value = true
            isWifiConnectedFlow.value = true
            whenever(mockSetupController.isAdbSettingsWriteBlocked()).thenReturn(true)

            val wirelessDebuggingTurnedOn = CompletableDeferred<Boolean>()

            whenever(mockSetupController.awaitWirelessDebugging(5.minutes))
                .doSuspendableAnswer { wirelessDebuggingTurnedOn.await() }

            systemBridgeAutoStarter.init()
            advanceTimeBy(6000.milliseconds)

            val argument = argumentCaptor<NotificationModel>()
            verify(mockNotificationAdapter).showNotification(argument.capture())
            assertThat(
                argument.firstValue.onClickAction,
                `is`(KMNotificationAction.Activity.WirelessDebuggingSettings),
            )
            verify(mockSetupController, never()).autoStartWithAdb()

            wirelessDebuggingTurnedOn.complete(true)
            advanceTimeBy(1000.milliseconds)

            verify(mockSetupController).autoStartWithAdb()
        }

    @Test
    fun `do not auto start if wireless debugging is not turned on when Android blocks turning it on`() =
        runTest(testDispatcher) {
            fakePreferences.set(Keys.isSystemBridgeKeepAliveEnabled, true)
            fakePreferences.set(Keys.isSystemBridgeUsed, true)
            writeSecureSettingsGrantedFlow.value = true
            isWifiConnectedFlow.value = true
            whenever(mockSetupController.isAdbSettingsWriteBlocked()).thenReturn(true)
            whenever(mockSetupController.awaitWirelessDebugging(5.minutes)).thenReturn(false)

            systemBridgeAutoStarter.init()
            advanceUntilIdle()

            verify(mockSetupController).awaitWirelessDebugging(5.minutes)
            verify(mockSetupController, never()).autoStartWithAdb()
        }

    @Test
    fun `show failed notification when connection times out`() = runTest(testDispatcher) {
        isRootGrantedFlow.value = true
        fakePreferences.set(Keys.isSystemBridgeEmergencyKilled, false)
        fakePreferences.set(Keys.isSystemBridgeUsed, true)
        connectionStateFlow.value =
            SystemBridgeConnectionState.Disconnected(time = 0, isStoppedByUser = false)

        systemBridgeAutoStarter.init()
        // The system bridge remains disconnected
        advanceUntilIdle()

        verify(mockConnectionManager).startWithRoot()
        verify(mockNotificationAdapter, atLeast(1)).showNotification(any())
    }

    @Test
    fun `do not auto start when connected`() = runTest(testDispatcher) {
        advanceTimeBy(1_000_000L)
        val connectedState = SystemBridgeConnectionState.Connected(time = 1000)
        connectionStateFlow.value = connectedState
        isRootGrantedFlow.value = true

        systemBridgeAutoStarter.init()
        advanceUntilIdle()

        verify(mockConnectionManager, never()).startWithRoot()
        verify(mockConnectionManager, never()).startWithShizuku()
        verify(mockSetupController, never()).autoStartWithAdb()
    }

    @Test
    fun `do not auto restart when disconnected by the user`() = runTest(testDispatcher) {
        advanceTimeBy(5000L)
        fakePreferences.set(Keys.isSystemBridgeKeepAliveEnabled, true)
        fakePreferences.set(Keys.isSystemBridgeUsed, true)
        isRootGrantedFlow.value = true

        inOrder(mockConnectionManager, mockSetupController) {
            systemBridgeAutoStarter.init()
            advanceTimeBy(100_000)
            verify(mockConnectionManager).startWithRoot()

            // Disconnect the system bridge. Expected is true
            connectionStateFlow.value = SystemBridgeConnectionState.Disconnected(
                time = 1_000_000L,
                isStoppedByUser = true,
            )

            advanceUntilIdle()

            verify(mockConnectionManager, never()).startWithRoot()
            verify(mockConnectionManager, never()).startWithShizuku()
            verify(mockSetupController, never()).autoStartWithAdb()
        }
    }

    @Test
    fun `only auto restart once if killed repeatedly within 5 minutes of auto starting`() =
        runTest(testDispatcher) {
            fakePreferences.set(Keys.isSystemBridgeKeepAliveEnabled, true)
            fakePreferences.set(Keys.isSystemBridgeUsed, true)
            fakePreferences.set(Keys.handledUpgradeToExpertMode, true)

            isRootGrantedFlow.value = true
            fakePreferences.set(
                Keys.systemBridgeLastManualStartTime,
                // 10 minutes before
                testScopeClock.unixTimestamp() - 600,
            )

            inOrder(mockConnectionManager) {
                systemBridgeAutoStarter.init()
                advanceTimeBy(6000)
                // Try auto starting when the process launches
                verify(mockConnectionManager).startWithRoot()
                connectionStateFlow.value = SystemBridgeConnectionState.Connected(time = 6000)

                advanceUntilIdle()
                // It is killed unexpectedly straight after auto starting
                connectionStateFlow.value = SystemBridgeConnectionState.Disconnected(
                    time = 7000,
                    isStoppedByUser = false,
                )

                advanceUntilIdle()
                // It gets one quick retry
                verify(mockConnectionManager).startWithRoot()
                connectionStateFlow.value = SystemBridgeConnectionState.Connected(time = 8000)

                advanceUntilIdle()
                // It is killed again
                connectionStateFlow.value = SystemBridgeConnectionState.Disconnected(
                    time = 9000,
                    isStoppedByUser = false,
                )

                advanceUntilIdle()
                verify(mockConnectionManager, never()).startWithRoot()
            }
        }

    @Test
    fun `quick retry is available again if the system bridge runs for longer than the cooldown`() =
        runTest(testDispatcher) {
            fakePreferences.set(Keys.isSystemBridgeKeepAliveEnabled, true)
            fakePreferences.set(Keys.isSystemBridgeUsed, true)
            fakePreferences.set(Keys.handledUpgradeToExpertMode, true)

            isRootGrantedFlow.value = true

            inOrder(mockConnectionManager) {
                systemBridgeAutoStarter.init()
                advanceTimeBy(6000)
                verify(mockConnectionManager).startWithRoot()
                connectionStateFlow.value = SystemBridgeConnectionState.Connected(time = 6000)
                advanceUntilIdle()

                // Killed straight after, so the quick retry is used.
                connectionStateFlow.value = SystemBridgeConnectionState.Disconnected(
                    time = 7000,
                    isStoppedByUser = false,
                )
                advanceUntilIdle()
                verify(mockConnectionManager).startWithRoot()
                connectionStateFlow.value = SystemBridgeConnectionState.Connected(time = 8000)
                advanceUntilIdle()

                // Runs for 6 minutes and is then killed.
                fakePreferences.set(
                    Keys.systemBridgeLastAutoStartTime,
                    testScopeClock.unixTimestamp() - 360,
                )
                connectionStateFlow.value = SystemBridgeConnectionState.Disconnected(
                    time = 9000,
                    isStoppedByUser = false,
                )
                advanceUntilIdle()
                verify(mockConnectionManager).startWithRoot()
                connectionStateFlow.value = SystemBridgeConnectionState.Connected(time = 10000)
                advanceUntilIdle()

                // Killed straight after, and the quick retry is available again.
                connectionStateFlow.value = SystemBridgeConnectionState.Disconnected(
                    time = 11000,
                    isStoppedByUser = false,
                )
                advanceUntilIdle()
                verify(mockConnectionManager).startWithRoot()
            }
        }

    @Test
    fun `auto restart if the user started it manually after the quick retry`() =
        runTest(testDispatcher) {
            fakePreferences.set(Keys.isSystemBridgeKeepAliveEnabled, true)
            fakePreferences.set(Keys.isSystemBridgeUsed, true)
            fakePreferences.set(Keys.handledUpgradeToExpertMode, true)

            isRootGrantedFlow.value = true

            inOrder(mockConnectionManager) {
                systemBridgeAutoStarter.init()
                advanceTimeBy(6000)
                verify(mockConnectionManager).startWithRoot()
                connectionStateFlow.value = SystemBridgeConnectionState.Connected(time = 6000)
                advanceUntilIdle()

                // Killed straight after, so the quick retry is used.
                connectionStateFlow.value = SystemBridgeConnectionState.Disconnected(
                    time = 7000,
                    isStoppedByUser = false,
                )
                advanceUntilIdle()
                verify(mockConnectionManager).startWithRoot()
                connectionStateFlow.value = SystemBridgeConnectionState.Connected(time = 8000)
                advanceUntilIdle()

                fakePreferences.set(
                    Keys.systemBridgeLastManualStartTime,
                    testScopeClock.unixTimestamp(),
                )

                connectionStateFlow.value = SystemBridgeConnectionState.Disconnected(
                    time = 9000,
                    isStoppedByUser = false,
                )
                advanceUntilIdle()
                verify(mockConnectionManager).startWithRoot()
            }
        }

    @Test
    fun `do not auto start on launch within 5 minutes of an auto start by the previous process`() =
        runTest(testDispatcher) {
            fakePreferences.set(Keys.isSystemBridgeKeepAliveEnabled, true)
            fakePreferences.set(Keys.isSystemBridgeUsed, true)
            fakePreferences.set(Keys.handledUpgradeToExpertMode, true)
            fakePreferences.set(
                Keys.systemBridgeLastAutoStartTime,
                // 1 minute before
                testScopeClock.unixTimestamp() - 60,
            )

            isRootGrantedFlow.value = true

            systemBridgeAutoStarter.init()
            advanceTimeBy(6000)

            verify(mockConnectionManager, never()).startWithRoot()
        }

    @Test
    fun `auto start within 5 minutes of the last auto start if the user started it manually in between`() =
        runTest(testDispatcher) {
            fakePreferences.set(Keys.isSystemBridgeKeepAliveEnabled, true)
            fakePreferences.set(Keys.isSystemBridgeUsed, true)
            fakePreferences.set(Keys.handledUpgradeToExpertMode, true)

            fakePreferences.set(
                Keys.systemBridgeLastManualStartTime,
                // 2 minutes before
                testScopeClock.unixTimestamp() - 120,
            )
            fakePreferences.set(
                Keys.systemBridgeLastAutoStartTime,
                // 3 minutes before
                testScopeClock.unixTimestamp() - 180,
            )
            isRootGrantedFlow.value = true

            inOrder(mockConnectionManager) {
                systemBridgeAutoStarter.init()
                advanceTimeBy(6000)
                verify(mockConnectionManager).startWithRoot()
            }
        }

    @Test
    fun `show killed and not restarting notification if want to autostart again within the cooldown`() =
        runTest(testDispatcher) {
            fakePreferences.set(Keys.isSystemBridgeKeepAliveEnabled, true)
            fakePreferences.set(Keys.isSystemBridgeUsed, true)

            whenever(mockSetupController.isAdbPaired()).thenReturn(true)
            isWifiConnectedFlow.value = true
            writeSecureSettingsGrantedFlow.value = true

            inOrder(mockNotificationAdapter) {
                systemBridgeAutoStarter.init()
                advanceTimeBy(10000)

                // Show the notification that it is auto starting
                verify(mockNotificationAdapter).showNotification(any())
                connectionStateFlow.value = SystemBridgeConnectionState.Connected(time = 10000)

                // Set the state as disconnected within the timeout
                connectionStateFlow.value =
                    SystemBridgeConnectionState.Disconnected(time = 11000, isStoppedByUser = false)
                advanceTimeBy(1000)

                // The quick retry shows that it is auto starting again
                verify(mockNotificationAdapter).showNotification(any())
                connectionStateFlow.value = SystemBridgeConnectionState.Connected(time = 12000)

                // Killed again so the cooldown applies
                connectionStateFlow.value =
                    SystemBridgeConnectionState.Disconnected(time = 13000, isStoppedByUser = false)
                advanceUntilIdle()

                // Show notification
                val argument = argumentCaptor<NotificationModel>()
                verify(mockNotificationAdapter).showNotification(argument.capture())

                assertThat(
                    argument.firstValue.title,
                    `is`(
                        resourceProvider.getString(R.string.system_bridge_died_notification_title),
                    ),
                )
            }
        }

    @Test
    fun `auto restart when shizuku connects after the system bridge dies`() =
        runTest(testDispatcher) {
            fakePreferences.set(Keys.isSystemBridgeKeepAliveEnabled, true)
            fakePreferences.set(Keys.isSystemBridgeUsed, true)

            // Shizuku is not started initially
            shizukuIsStartedFlow.value = false
            shizukuPermissionGrantedFlow.value = true

            // System bridge was already running when Key Mapper process launched
            connectionStateFlow.value = SystemBridgeConnectionState.Connected(time = 0)

            inOrder(mockConnectionManager) {
                systemBridgeAutoStarter.init()
                advanceUntilIdle()

                // If it dies, then it will wait for shizuku to connect
                connectionStateFlow.value =
                    SystemBridgeConnectionState.Disconnected(time = 3000, isStoppedByUser = false)

                advanceTimeBy(2000)
                verify(mockConnectionManager, never()).startWithShizuku()

                shizukuIsStartedFlow.value = true
                advanceUntilIdle()

                verify(mockConnectionManager).startWithShizuku()
            }
        }

    @Test
    fun `do not auto start when shizuku is connected if system bridge was stopped by the user`() =
        runTest(testDispatcher) {
            fakePreferences.set(Keys.isSystemBridgeKeepAliveEnabled, true)
            fakePreferences.set(Keys.isSystemBridgeUsed, true)

            // Shizuku is not started initially
            shizukuIsStartedFlow.value = false
            shizukuPermissionGrantedFlow.value = true

            // System bridge was already running when Key Mapper process launched
            connectionStateFlow.value = SystemBridgeConnectionState.Connected(time = 0)

            inOrder(mockConnectionManager) {
                systemBridgeAutoStarter.init()
                advanceUntilIdle()

                // The user stopped the system bridge
                connectionStateFlow.value =
                    SystemBridgeConnectionState.Disconnected(time = 3000, isStoppedByUser = true)

                advanceTimeBy(2000)
                verify(mockConnectionManager, never()).startWithShizuku()

                shizukuIsStartedFlow.value = true
                advanceUntilIdle()

                // Do not start it when shizuku connects
                verify(mockConnectionManager, never()).startWithShizuku()
            }
        }

    @Test
    fun `auto restart when wifi is connected after the system bridge dies`() =
        runTest(testDispatcher) {
            fakePreferences.set(Keys.isSystemBridgeKeepAliveEnabled, true)
            fakePreferences.set(Keys.isSystemBridgeUsed, true)

            // WiFi is not connected initially
            isWifiConnectedFlow.value = false
            writeSecureSettingsGrantedFlow.value = true
            whenever(mockSetupController.isAdbPaired()).thenReturn(true)

            // System bridge was already running when Key Mapper process launched
            connectionStateFlow.value = SystemBridgeConnectionState.Connected(time = 0)

            inOrder(mockSetupController) {
                systemBridgeAutoStarter.init()
                advanceUntilIdle()

                // If it dies, then it will wait for wifi to connect
                connectionStateFlow.value =
                    SystemBridgeConnectionState.Disconnected(time = 2000, isStoppedByUser = false)

                advanceTimeBy(2000)
                verify(mockSetupController, never()).autoStartWithAdb()

                isWifiConnectedFlow.value = true
                advanceUntilIdle()

                verify(mockSetupController).autoStartWithAdb()
            }
        }

    @Test
    fun `do not auto start with Shizuku on launch if it was never used before`() =
        runTest(testDispatcher) {
            fakePreferences.set(Keys.isSystemBridgeUsed, null)
            fakePreferences.set(Keys.handledUpgradeToExpertMode, true)
            shizukuIsStartedFlow.value = true
            shizukuPermissionGrantedFlow.value = true

            systemBridgeAutoStarter.init()
            advanceUntilIdle()

            verify(mockConnectionManager, never()).startWithRoot()
            verify(mockConnectionManager, never()).startWithShizuku()
            verify(mockSetupController, never()).autoStartWithAdb()
        }

    @Test
    fun `do not auto restart if keep alive is disabled while it is connected`() =
        runTest(testDispatcher) {
            fakePreferences.set(Keys.isSystemBridgeUsed, true)
            fakePreferences.set(Keys.isSystemBridgeKeepAliveEnabled, true)
            isRootGrantedFlow.value = true

            inOrder(mockConnectionManager) {
                systemBridgeAutoStarter.init()
                advanceTimeBy(6000)

                connectionStateFlow.value = SystemBridgeConnectionState.Connected(time = 6000)
                verify(mockConnectionManager).startWithRoot()

                // The user disabled keep alive while system bridge is running
                fakePreferences.set(Keys.isSystemBridgeKeepAliveEnabled, false)
                // The system bridge dies
                connectionStateFlow.value =
                    SystemBridgeConnectionState.Disconnected(time = 7000, isStoppedByUser = false)

                advanceTimeBy(2000)

                // The system bridge should not be auto restarted.
                verify(mockConnectionManager, never()).startWithRoot()
            }
        }

    /**
     * See #2099
     */
    @Test
    fun `Show notification that ADB pairing is broken the first time it connects to wifi and never again on subsequent (dis)connections`() {
        runTest(testDispatcher) {
            fakePreferences.set(Keys.isSystemBridgeKeepAliveEnabled, true)
            fakePreferences.set(Keys.isSystemBridgeUsed, true)

            writeSecureSettingsGrantedFlow.value = true

            // WiFi is disconnected initially
            isWifiConnectedFlow.value = false

            // Must not be stopped by user. This reproduces the case that it was previously working, but they rebooted and it is not any more. Or they deleted the ADB pairing.
            connectionStateFlow.value =
                SystemBridgeConnectionState.Disconnected(time = 0L, isStoppedByUser = false)
            whenever(mockSetupController.isAdbPaired()).thenReturn(false)

            inOrder(mockNotificationAdapter) {
                systemBridgeAutoStarter.init()

                advanceUntilIdle()
                verifyNotificationText(times(1), "Your phone must be connected to a WiFi network")

                isWifiConnectedFlow.value = true
                advanceUntilIdle()

                verifyNotificationText(
                    times(1),
                    "Tap to set up again. Try ADB pairing and rebooting your phone if it repeatedly fails.",
                )

                isWifiConnectedFlow.value = false

                advanceUntilIdle()

                // No more notifications should be sent when disconnecting from WiFi.
                verifyNoMoreInteractions()
            }
        }
    }

    /**
     * See #2099. The system dialog asking whether to trust this wifi network for wireless ADB should
     * not show every time the phone connects to a new wifi network. Key Mapper was causing
     * this to show because it was checking whether ADB was paired by starting wireless ADB.
     */
    @Test
    fun `do not check ADB is paired if system bridge is running and connecting to a new network`() {
        runTest(testDispatcher) {
            fakePreferences.set(Keys.isSystemBridgeKeepAliveEnabled, true)
            fakePreferences.set(Keys.isSystemBridgeUsed, true)
            writeSecureSettingsGrantedFlow.value = true

            // WiFi is disconnected initially
            isWifiConnectedFlow.value = false

            connectionStateFlow.value =
                SystemBridgeConnectionState.Disconnected(time = 0L, isStoppedByUser = false)

            inOrder(mockSetupController) {
                systemBridgeAutoStarter.init()
                advanceUntilIdle()

                // Connect to WiFi. It should check whether ADB is paired
                isWifiConnectedFlow.value = true
                advanceUntilIdle()
                verify(mockSetupController, times(1)).isAdbPaired()

                // Disconnect and connect WiFi again. It should not check ADB is paired again.
                isWifiConnectedFlow.value = false
                advanceUntilIdle()
                isWifiConnectedFlow.value = true
                advanceUntilIdle()

                // It should never check for ADB being paired
                verify(mockSetupController, never()).isAdbPaired()

                // The user sets up the system bridge again
                connectionStateFlow.value =
                    SystemBridgeConnectionState.Connected(time = 0L)
                advanceUntilIdle()

                // The system bridge disconnects for some reason and the app then checks whether
                // ADB is paired again because it was working again.
                connectionStateFlow.value =
                    SystemBridgeConnectionState.Disconnected(time = 0L, isStoppedByUser = false)
                advanceUntilIdle()
                verify(mockSetupController, times(1)).isAdbPaired()
            }
        }
    }
}
