package io.github.sds100.keymapper.sysbridge.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.ext.SdkExtensions
import androidx.annotation.RequiresApi
import java.io.IOException
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import timber.log.Timber

/**
 * This uses mDNS to scan for the ADB pairing and connection ports.
 */
@RequiresApi(Build.VERSION_CODES.R)
internal class AdbMdns(ctx: Context, private val serviceType: AdbServiceType) {

    private val nsdManager: NsdManager = ctx.getSystemService(NsdManager::class.java)

    private var serviceDiscoveredChannel: Channel<NsdServiceInfo>? = null

    /**
     * Only one service can be resolved at a time.
     * A null value is sent if the service failed to resolve.
     */
    private var serviceResolvedChannel: Channel<NsdServiceInfo?>? = null

    private val isDiscovering: MutableStateFlow<Boolean> = MutableStateFlow(false)

    private val resolveListener: NsdManager.ResolveListener = object : NsdManager.ResolveListener {
        override fun onResolveFailed(nsdServiceInfo: NsdServiceInfo, i: Int) {
            serviceResolvedChannel?.trySendBlocking(null)
        }

        override fun onServiceResolved(nsdServiceInfo: NsdServiceInfo) {
            Timber.d(
                "onServiceResolved: ${nsdServiceInfo.serviceName} ${nsdServiceInfo.host} ${nsdServiceInfo.port} ${nsdServiceInfo.serviceType}",
            )
            serviceResolvedChannel?.trySendBlocking(nsdServiceInfo)
        }

        override fun onResolutionStopped(serviceInfo: NsdServiceInfo) {
            super.onResolutionStopped(serviceInfo)

            serviceResolvedChannel?.trySendBlocking(null)
        }

        override fun onStopResolutionFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
            super.onStopResolutionFailed(serviceInfo, errorCode)

            serviceResolvedChannel?.trySendBlocking(null)
        }
    }

    private val discoveryListener: NsdManager.DiscoveryListener =
        object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {
                Timber.d("onDiscoveryStarted: $serviceType")
                isDiscovering.update { true }
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Timber.d("onStartDiscoveryFailed: $serviceType, $errorCode")
                isDiscovering.update { false }
            }

            override fun onDiscoveryStopped(serviceType: String) {
                Timber.d("onDiscoveryStopped: $serviceType")
                isDiscovering.update { false }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Timber.d("onStopDiscoveryFailed: $serviceType, $errorCode")
                isDiscovering.update { false }
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                Timber.d(
                    "onServiceFound: ${serviceInfo.serviceName} ${serviceInfo.host} ${serviceInfo.port} ${serviceInfo.serviceType}",
                )

                // You can only resolve one service at a time and they can take some time to resolve.
                serviceDiscoveredChannel?.trySendBlocking(serviceInfo)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                Timber.d("onServiceLost: ${serviceInfo.serviceName}")
            }
        }

    suspend fun discoverPort(timeout: Duration = 10.seconds): Int? {
        val port = withContext(Dispatchers.IO) {
            discoverPortInternal(timeout)
        }
        return port
    }

    private suspend fun discoverPortInternal(timeout: Duration): Int? {
        var port: Int? = null

        cleanup()

        // Wait for it to stop discovering
        isDiscovering.first { !it }

        serviceDiscoveredChannel = Channel(capacity = 10)
        serviceResolvedChannel = Channel(capacity = 1)

        nsdManager.discoverServices(
            serviceType.id,
            NsdManager.PROTOCOL_DNS_SD,
            discoveryListener,
        )

        try {
            withTimeout(timeout) {
                while (port == null) {
                    val service = serviceDiscoveredChannel?.receive()
                    nsdManager.resolveService(service, resolveListener)

                    val resolvedService = serviceResolvedChannel?.receive() ?: continue

                    val isLocalNetwork = NetworkInterface.getNetworkInterfaces()
                        .asSequence()
                        .any { networkInterface ->
                            networkInterface.inetAddresses
                                .asSequence()
                                .any { resolvedService.host.hostAddress == it.hostAddress }
                        }

                    if (isLocalNetwork && isPortAvailable(resolvedService.port)) {
                        Timber.d("Discovered ADB port: ${resolvedService.port}")
                        port = resolvedService.port
                    } else if (service != null) {
                        Timber.d("Stale ADB port ${resolvedService.port}, resolving again")
                        delay(500.milliseconds)
                        serviceDiscoveredChannel?.trySend(service)
                    }
                }
            }
        } catch (e: TimeoutCancellationException) {
            Timber.e(e, "Timed out discovering ADB port")
        } catch (e: CancellationException) {
            // Rethrow so the caller stops too. The finally block still stops discovering.
            throw e
        } catch (e: Exception) {
            Timber.e(e, "Failed to discover ADB port")
        } finally {
            cleanup()
        }

        return port
    }

    private fun cleanup() {
        runCatching {
            if (SdkExtensions.getExtensionVersion(Build.VERSION_CODES.TIRAMISU) >= 7) {
                nsdManager.stopServiceResolution(resolveListener)
            }
        }

        runCatching {
            nsdManager.stopServiceDiscovery(discoveryListener)
        }

        serviceResolvedChannel?.cancel()
        serviceDiscoveredChannel?.cancel()
    }

    private fun isPortAvailable(port: Int): Boolean {
        return try {
            ServerSocket().use {
                it.bind(InetSocketAddress("127.0.0.1", port), 1)
                false
            }
        } catch (e: IOException) {
            true
        }
    }
}
