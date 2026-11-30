package io.github.sds100.keymapper.sysbridge.adb

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.preference.PreferenceManager
import androidx.annotation.RequiresApi
import androidx.core.content.getSystemService
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.sds100.keymapper.common.utils.KMError
import io.github.sds100.keymapper.common.utils.KMResult
import io.github.sds100.keymapper.common.utils.Success
import io.github.sds100.keymapper.common.utils.success
import io.github.sds100.keymapper.common.utils.then
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber

@RequiresApi(Build.VERSION_CODES.R)
@Singleton
class AdbManagerImpl @Inject constructor(@ApplicationContext private val ctx: Context) :
    AdbManager {
    companion object {
        private const val LOCALHOST = "127.0.0.1"

        /**
         * The port used by network ADB ("adb tcpip 5555"). Some Android TV devices keep it
         * turned on after rebooting, such as the Xiaomi TV Box S (3rd gen).
         */
        private const val NETWORK_ADB_PORT = 5555
        private const val NETWORK_ADB_CONNECT_TIMEOUT_MS = 500
    }

    private val isTvDevice: Boolean by lazy {
        ctx.getSystemService<UiModeManager>()?.currentModeType ==
            Configuration.UI_MODE_TYPE_TELEVISION
    }

    /**
     * Wireless debugging can not be paired on Android TV because the pairing code
     * is only accepted while the pairing screen is open, and there is no heads up notification
     * to type it into. Network ADB does not need pairing. The first connection shows the
     * "Allow debugging?" prompt on the TV instead.
     */
    override suspend fun isNetworkAdbAvailable(): Boolean {
        if (!isTvDevice) {
            return false
        }

        return withContext(Dispatchers.IO) {
            try {
                Socket().use { socket ->
                    socket.connect(
                        InetSocketAddress(LOCALHOST, NETWORK_ADB_PORT),
                        NETWORK_ADB_CONNECT_TIMEOUT_MS,
                    )
                }
                true
            } catch (_: IOException) {
                false
            }
        }
    }

    private val commandMutex: Mutex = Mutex()
    private val pairMutex: Mutex = Mutex()

    private val adbConnectMdns: AdbMdns by lazy { AdbMdns(ctx, AdbServiceType.TLS_CONNECT) }
    private val adbPairMdns: AdbMdns by lazy { AdbMdns(ctx, AdbServiceType.TLS_PAIR) }

    override suspend fun executeCommand(command: String): KMResult<String> {
        Timber.d("Execute ADB command: $command")

        val result = withContext(Dispatchers.IO) {
            return@withContext commandMutex.withLock {
                val port = if (isNetworkAdbAvailable()) {
                    NETWORK_ADB_PORT
                } else {
                    adbConnectMdns.discoverPort()
                }

                if (port == null || port == -1) {
                    return@withLock AdbError.ServerNotFound
                }

                val adbKey = getAdbKey()

                // Recreate a new client every time in case the port changes during the lifetime
                // of AdbManager
                val client: AdbClient = when (adbKey) {
                    is KMError -> return@withLock adbKey
                    is Success<AdbKey> -> AdbClient(LOCALHOST, port, adbKey.value)
                }

                return@withLock with(client) {
                    connect().then {
                        val output = buildString {
                            try {
                                client.shellCommand(command) { append(String(it)) }
                            } catch (e: Exception) {
                                Timber.e(e)
                                AdbError.Unknown(e)
                            }
                        }

                        Success(output)
                    }
                }
            }
        }

        Timber.d("Execute command result: $result")

        return result
    }

    override suspend fun pair(code: String): KMResult<Unit> {
        return pairMutex.withLock {
            val port = adbPairMdns.discoverPort() ?: return@withLock AdbError.ServerNotFound

            return@withLock getAdbKey().then { key ->
                val pairingClient = AdbPairingClient(LOCALHOST, port, code, key)

                with(pairingClient) {
                    try {
                        withContext(Dispatchers.IO) {
                            start()
                        }
                        Timber.i(
                            "Successfully paired with wireless ADB on port $port with code $code",
                        )
                        Success(Unit)
                    } catch (e: Exception) {
                        e.printStackTrace()
                        Timber.e(
                            "Failed to pair with wireless ADB on port $port with code $code: $e",
                        )
                        AdbError.PairingError
                    }
                }
            }
        }
    }

    private fun getAdbKey(): KMResult<AdbKey> {
        try {
            return AdbKey(
                PreferenceAdbKeyStore(PreferenceManager.getDefaultSharedPreferences(ctx)),
                "keymapper",
            ).success()
        } catch (e: Throwable) {
            Timber.e(e)
            return AdbError.KeyCreationError
        }
    }
}

interface AdbManager {
    /**
     * Execute an ADB command
     */
    @RequiresApi(Build.VERSION_CODES.R)
    suspend fun executeCommand(command: String): KMResult<String>

    @RequiresApi(Build.VERSION_CODES.R)
    suspend fun pair(code: String): KMResult<Unit>

    /**
     * Whether ADB commands are run over network ADB instead of wireless debugging. This
     * is only used on Android TV.
     */
    suspend fun isNetworkAdbAvailable(): Boolean
}
