package io.github.sds100.keymapper.sysbridge.manager

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.os.Build
import android.os.DeadObjectException
import android.os.IBinder
import android.os.IBinder.DeathRecipient
import android.os.Process
import android.os.RemoteException
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.sds100.keymapper.common.BuildConfigProvider
import io.github.sds100.keymapper.common.models.isSuccess
import io.github.sds100.keymapper.common.utils.KMError
import io.github.sds100.keymapper.common.utils.KMResult
import io.github.sds100.keymapper.common.utils.SettingsUtils
import io.github.sds100.keymapper.common.utils.Success
import io.github.sds100.keymapper.common.utils.firstBlocking
import io.github.sds100.keymapper.common.utils.onFailure
import io.github.sds100.keymapper.common.utils.valueOrNull
import io.github.sds100.keymapper.data.Keys
import io.github.sds100.keymapper.data.repositories.PreferenceRepository
import io.github.sds100.keymapper.sysbridge.ISystemBridge
import io.github.sds100.keymapper.sysbridge.starter.SystemBridgeStarter
import io.github.sds100.keymapper.sysbridge.utils.SystemBridgeError
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * This class handles starting, stopping and (dis)connecting to the system bridge.
 */
@Singleton
class SystemBridgeConnectionManagerImpl @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val coroutineScope: CoroutineScope,
    private val preferences: PreferenceRepository,
    private val starter: SystemBridgeStarter,
    private val buildConfigProvider: BuildConfigProvider,
) : SystemBridgeConnectionManager {

    companion object {
        private const val TAG = "SystemBridgeConnectionManagerImpl"

        /**
         * The shared storage that the starter files are copied to usually becomes available again
         * within a minute, so stop retrying after that rather than trying forever.
         */
        private const val REFRESH_STARTER_SCRIPT_ATTEMPTS = 6
        private const val REFRESH_STARTER_SCRIPT_RETRY_DELAY_MS = 10000L
    }

    private val systemBridgeLock: Any = Any()
    private var systemBridgeFlow: MutableStateFlow<ISystemBridge?> = MutableStateFlow(null)

    override val connectionState: MutableStateFlow<SystemBridgeConnectionState> =
        MutableStateFlow(
            SystemBridgeConnectionState.Disconnected(
                time = SystemClock.elapsedRealtime(),
                // Get whether the user previously stopped the system bridge.
                isStoppedByUser =
                preferences.get(Keys.isSystemBridgeStoppedByUser).firstBlocking() ?: false,
            ),
        )
    private var isExpectedDeath: Boolean = false

    private val deathRecipient: DeathRecipient = DeathRecipient {
        synchronized(systemBridgeLock) {
            if (isExpectedDeath) {
                Timber.w("System bridge killed by user.")
            } else {
                Timber.e("System Bridge has died")
            }

            systemBridgeFlow.update { null }

            connectionState.update {
                SystemBridgeConnectionState.Disconnected(
                    time = SystemClock.elapsedRealtime(),
                    isStoppedByUser = isExpectedDeath,
                )
            }

            isExpectedDeath = false
        }
    }

    init {
        // Refresh the starter script because the paths to the apk and libs may
        // have changed.
        coroutineScope.launch {
            repeat(REFRESH_STARTER_SCRIPT_ATTEMPTS) { attempt ->
                if (attempt > 0) {
                    delay(REFRESH_STARTER_SCRIPT_RETRY_DELAY_MS)
                }

                // There is nowhere to copy the starter files to while the shared storage is
                // unavailable, so try again shortly instead of giving up.
                if (!starter.canStartSystemBridge()) {
                    return@repeat
                }

                try {
                    starter.refreshStarterScript()
                } catch (e: Exception) {
                    Timber.e("Failed to refresh system bridge starter script. $e")
                }

                return@launch
            }

            Timber.w("Gave up refreshing the system bridge starter script. Storage is unavailable.")
        }
    }

    fun pingBinder(): Boolean {
        synchronized(systemBridgeLock) {
            return systemBridgeFlow.value?.asBinder()?.pingBinder() == true
        }
    }

    /**
     * This is called by the SystemBridgeBinderProvider content provider.
     */
    @SuppressLint("LogNotTimber")
    fun onBinderReceived(binder: IBinder) {
        val systemBridge = ISystemBridge.Stub.asInterface(binder)

        // Can not use Timber because the content provider is called before the application's
        // onCreate where the Timber Tree is installed. The content provider then
        // calls this message.
        Log.i(TAG, "Received system bridge binder")

        synchronized(systemBridgeLock) {
            if (systemBridge.versionCode == buildConfigProvider.versionCode) {
                // Only link to death if it is the same version code so restarting it
                // doesn't send a death message
                systemBridge.asBinder().linkToDeath(deathRecipient, 0)

                preventSystemBridgeKilling(systemBridge)

                // Only expose the system bridge to others once all killing has
                // been prevented. Otherwise, there can be race conditions with
                // granting or checking the permissions in preventSystemBridgeKilling().
                this.systemBridgeFlow.update { systemBridge }

                connectionState.update {
                    SystemBridgeConnectionState.Connected(
                        time = SystemClock.elapsedRealtime(),
                    )
                }

                // Use Timber here even though it may not be planted. The Application class
                // will check whether it is connected when it plants the Timber tree.
                Timber.i("ConnectionManager: System bridge connected")
            } else {
                // Can not use Timber because the content provider is called before the application's
                // onCreate where the Timber Tree is installed. The content provider then
                // calls this message.
                Log.w(
                    TAG,
                    "System Bridge version mismatch! Restarting it. App: ${buildConfigProvider.versionCode}, System Bridge: ${systemBridge.versionCode}",
                )

                coroutineScope.launch(Dispatchers.IO) {
                    restartSystemBridge(systemBridge)
                }
            }
        }
    }

    override fun restartSystemBridge() {
        coroutineScope.launch {
            systemBridgeFlow.value?.let { restartSystemBridge(it) }
        }
    }

    @SuppressLint("LogNotTimber")
    private suspend fun restartSystemBridge(systemBridge: ISystemBridge) {
        starter.startSystemBridgeWithLock(
            commandExecutor = { command ->
                try {
                    val result = systemBridge.executeCommand(command, 10000L)!!
                    if (result.isSuccess()) {
                        Success(result.stdout)
                    } else {
                        KMError.Exception(
                            Exception(
                                "Command failed with exit code ${result.exitCode}: ${result.stdout}",
                            ),
                        )
                    }
                } catch (_: DeadObjectException) {
                    // This exception is expected since it is killing the system bridge
                    Success("")
                } catch (e: Exception) {
                    KMError.Exception(e)
                }
            },
        ).onFailure { error ->
            Log.e(TAG, "Failed to restart System Bridge: $error")
        }
    }

    override fun <T> run(block: (ISystemBridge) -> T): KMResult<T> {
        try {
            val systemBridge = systemBridgeFlow.value ?: return SystemBridgeError.Disconnected

            return Success(block(systemBridge))
        } catch (e: RemoteException) {
            Timber.e(e, "RemoteException when running block with System Bridge")
            return KMError.Exception(e)
        }
    }

    override fun stopSystemBridge() {
        synchronized(systemBridgeLock) {
            isExpectedDeath = true

            try {
                systemBridgeFlow.value?.destroy()
            } catch (e: RemoteException) {
                // This is expected to throw an exception because the destroy() method kills
                // the process.
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    override suspend fun startWithAdb() {
        starter.startWithAdb()
    }

    private fun preventSystemBridgeKilling(systemBridge: ISystemBridge) {
        // WARNING! Granting some permissions (e.g READ_LOGS) will cause the system to kill
        // the app process and restart it. This is normal, expected behavior and can not be
        // worked around. Do not grant any other permissions automatically here.

        if (!isWriteSecureSettingsGranted()) {
            grantWriteSecureSettings(systemBridge)
        }

        val isShellProcess = systemBridge.processUid == Process.SHELL_UID

        // Only turn on the ADB options to prevent killing if it is running under
        // the ADB shell user
        if (isShellProcess) {
            // Disable automatic revoking of ADB pairings
            putGlobalSetting(systemBridge, SettingsUtils.ADB_ALLOWED_CONNECTION_TIME_SETTING, 0)

            // Enable USB debugging so the Shell user can keep running in the background
            // even when disconnected from the WiFi network
            putGlobalSetting(systemBridge, SettingsUtils.ADB_USB_SETTING, 1)
        }

        val isMiuiOptimisationEnabled =
            SettingsUtils.getGlobalSetting<Int>(ctx, SettingsUtils.MIUI_OPTIMIZATION_SETTING)
                .valueOrNull() == 1

        if (isMiuiOptimisationEnabled) {
            putGlobalSetting(systemBridge, SettingsUtils.MIUI_OPTIMIZATION_SETTING, 0)
        }
    }

    /**
     * Write the setting with Key Mapper first and fall back to the System Bridge.
     *
     * See issue #2341. Android 17 QPR3 requires MANAGE_DEBUGGING to write ADB settings, which
     * Key Mapper can not have but the Shell user does.
     */
    private fun putGlobalSetting(systemBridge: ISystemBridge, name: String, value: Int) {
        if (SettingsUtils.putGlobalSetting(ctx, name, value) is Success) {
            return
        }

        try {
            if (!systemBridge.putSetting("global", name, value.toString())) {
                Timber.e("Failed to write setting $name with System Bridge")
            }
        } catch (e: RemoteException) {
            Timber.e("Failed to write setting $name with System Bridge. $e")
        }
    }

    private fun isWriteSecureSettingsGranted(): Boolean = ContextCompat.checkSelfPermission(
        ctx,
        Manifest.permission.WRITE_SECURE_SETTINGS,
    ) == PERMISSION_GRANTED

    private fun grantWriteSecureSettings(systemBridge: ISystemBridge) {
        val deviceId: Int =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ctx.deviceId
            } else {
                -1
            }

        try {
            systemBridge.grantPermission(Manifest.permission.WRITE_SECURE_SETTINGS, deviceId)
            Timber.i("Granted WRITE_SECURE_SETTINGS permission with System Bridge")
        } catch (e: Exception) {
            Timber.w("Failed to grant WRITE_SECURE_SETTINGS: $e")
        }
    }

    override suspend fun startWithRoot() {
        starter.startWithRoot()
    }

    override suspend fun startWithShizuku() {
        starter.startWithShizuku()
    }

    override suspend fun getShellStartCommand(): KMResult<String> {
        return starter.getStartCommand()
    }

    override suspend fun canStartSystemBridge(): Boolean {
        return starter.canStartSystemBridge()
    }
}

@SuppressLint("ObsoleteSdkInt")
interface SystemBridgeConnectionManager {
    // Do not require min API to check the state.
    val connectionState: StateFlow<SystemBridgeConnectionState>

    fun <T> run(block: (ISystemBridge) -> T): KMResult<T>

    fun stopSystemBridge()

    fun restartSystemBridge()

    suspend fun startWithRoot()

    suspend fun startWithShizuku()

    suspend fun startWithAdb()

    suspend fun getShellStartCommand(): KMResult<String>

    /**
     * Whether starting the system bridge can be attempted at all. This is false while there is
     * nowhere to copy the starter files to because the shared storage is unavailable, which can
     * happen at any point while the device is running.
     */
    suspend fun canStartSystemBridge(): Boolean
}

fun SystemBridgeConnectionManager.isConnected(): Boolean {
    return connectionState.value is SystemBridgeConnectionState.Connected
}

suspend fun SystemBridgeConnectionManager.awaitConnected() {
    connectionState
        .filterIsInstance<SystemBridgeConnectionState.Connected>()
        .first()
}
