package com.imperialreader.data.sharing

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import android.content.pm.PackageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class LocalOnlyHotspotSession internal constructor(
    val ssid: String,
    val passphrase: String,
    val host: String,
    private val reservation: WifiManager.LocalOnlyHotspotReservation
) : AutoCloseable {
    override fun close() {
        reservation.close()
    }
}

object NearbyWifiTransfer {
    fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 33) {
            arrayOf("android.permission.NEARBY_WIFI_DEVICES")
        } else {
            arrayOf(
                "android.permission.ACCESS_FINE_LOCATION",
                "android.permission.ACCESS_COARSE_LOCATION"
            )
        }

    fun hasWifiConnection(context: Context): Boolean {
        val connectivity = context.applicationContext.getSystemService(ConnectivityManager::class.java)
            ?: return false
        val network = connectivity.activeNetwork ?: return false
        return connectivity.getNetworkCapabilities(network)
            ?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    }

    suspend fun startHotspot(context: Context): LocalOnlyHotspotSession {
        requirePermission(context)
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
            ?: throw IOException("This device does not provide Wi-Fi")
        val reservation = try {
            awaitHotspot(wifi)
        } catch (e: SecurityException) {
            throw permissionError(e)
        }
        try {
            @Suppress("DEPRECATION")
            val config = reservation.wifiConfiguration
                ?: throw IOException("Android did not provide hotspot credentials")
            val ssid = config.SSID.trim('"')
            val passphrase = config.preSharedKey?.trim('"')
                ?: throw IOException("Android did not provide a secure hotspot passphrase")
            if (ssid.isBlank() || passphrase.length !in 8..63) {
                throw IOException("Android provided invalid hotspot credentials")
            }
            val host = awaitHotspotAddress()
            return LocalOnlyHotspotSession(ssid, passphrase, host, reservation)
        } catch (e: Exception) {
            reservation.close()
            if (e is IOException) throw e
            throw IOException("Could not prepare the temporary Wi-Fi hotspot", e)
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    suspend fun joinHotspot(
        context: Context,
        descriptor: LocalTransferDescriptor
    ): AutoCloseable {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            throw IOException("Joining a temporary hotspot from a share code requires Android 10 or later")
        }
        requirePermission(context)
        if (descriptor.transport != LocalTransferDescriptor.TRANSPORT_HOTSPOT ||
            descriptor.expiresAt <= System.currentTimeMillis()
        ) throw IOException("The hotspot transfer code is invalid or expired")
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java)
            ?: throw IOException("This device does not provide Wi-Fi")
        requireWifiEnabled(wifi.isWifiEnabled)
        val ssid = descriptor.wifiSsid ?: throw IOException("The transfer code has no hotspot name")
        val passphrase = descriptor.wifiPassphrase
            ?: throw IOException("The transfer code has no hotspot passphrase")
        return try {
            awaitNetwork(context.applicationContext, ssid, passphrase)
        } catch (e: SecurityException) {
            throw permissionError(e)
        } catch (e: TimeoutCancellationException) {
            throw IOException("Timed out joining the sender's hotspot. Keep both devices nearby and retry.", e)
        }
    }

    private fun requirePermission(context: Context) {
        if (requiredPermissions().any {
                ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
            }
        ) {
            val description = if (Build.VERSION.SDK_INT >= 33) {
                "Nearby devices"
            } else {
                "Location"
            }
            throw IOException("$description permissions are required for hotspot transfers. Allow them and retry.")
        }
    }

    private fun permissionError(cause: SecurityException) =
        IOException("Nearby Wi-Fi permission was denied. Allow the requested permission and retry.", cause)

    private suspend fun awaitHotspot(
        wifi: WifiManager
    ): WifiManager.LocalOnlyHotspotReservation = withContext(Dispatchers.Main.immediate) {
        suspendCancellableCoroutine { continuation ->
            val active = AtomicReference<WifiManager.LocalOnlyHotspotReservation?>()
            val callback = object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                    active.set(reservation)
                    if (continuation.isActive) continuation.resume(reservation) else reservation.close()
                }

                override fun onStopped() {
                    if (continuation.isActive) {
                        continuation.resumeWithException(IOException("The temporary hotspot stopped"))
                    }
                }

                override fun onFailed(reason: Int) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(IOException(hotspotFailure(reason)))
                    }
                }
            }
            continuation.invokeOnCancellation { active.getAndSet(null)?.close() }
            try {
                wifi.startLocalOnlyHotspot(callback, Handler(Looper.getMainLooper()))
            } catch (e: SecurityException) {
                continuation.resumeWithException(permissionError(e))
            } catch (e: IllegalStateException) {
                continuation.resumeWithException(IOException("Android could not start a temporary hotspot", e))
            }
        }
    }

    private suspend fun awaitHotspotAddress(): String = withContext(Dispatchers.IO) {
        try {
            withTimeout(HOTSPOT_ADDRESS_TIMEOUT_MS) {
                while (true) {
                    val addresses = privateIpv4Addresses()
                    selectHotspotAddress(addresses)?.let { return@withTimeout it }
                    delay(150)
                }
                @Suppress("UNREACHABLE_CODE")
                ""
            }
        } catch (e: TimeoutCancellationException) {
            throw IOException("Android started the hotspot but did not expose its local address", e)
        }
    }

    internal fun selectHotspotAddress(addresses: List<String>): String? {
        val unique = addresses.distinct()
        return listOf("192.168.43.", "192.168.49.", "192.168.137.")
            .asSequence()
            .flatMap { prefix -> unique.asSequence().filter { it.startsWith(prefix) } }
            .firstOrNull()
            ?: unique.singleOrNull()
    }

    private fun privateIpv4Addresses(): List<String> {
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
        return interfaces.toList()
            .filter { networkInterface ->
                runCatching {
                    networkInterface.isUp && !networkInterface.isLoopback &&
                        listOf("tun", "tap", "ppp", "wg", "utun", "tailscale")
                            .none { networkInterface.name.lowercase().startsWith(it) }
                }.getOrDefault(false)
            }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .filter { it.isSiteLocalAddress && !it.isLoopbackAddress && !it.isLinkLocalAddress }
            .mapNotNull { it.hostAddress }
            .distinct()
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private suspend fun awaitNetwork(
        context: Context,
        ssid: String,
        passphrase: String
    ): AutoCloseable = withContext(Dispatchers.Main.immediate) {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
            ?: throw IOException("Android networking is unavailable")
        val previousNetwork = connectivity.boundNetworkForProcess
        suspendCancellableCoroutine { continuation ->
            val callbackRef = AtomicReference<ConnectivityManager.NetworkCallback?>()
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (!continuation.isActive) return
                    if (!connectivity.bindProcessToNetwork(network)) {
                        continuation.resumeWithException(IOException("Could not route the transfer over the hotspot"))
                        runCatching { connectivity.unregisterNetworkCallback(this) }
                        return
                    }
                    val binding = AutoCloseable {
                        connectivity.bindProcessToNetwork(previousNetwork)
                        runCatching { connectivity.unregisterNetworkCallback(this) }
                    }
                    if (continuation.isActive) continuation.resume(binding) else binding.close()
                }

                override fun onUnavailable() {
                    if (continuation.isActive) {
                        continuation.resumeWithException(
                            IOException("Hotspot connection was declined or unavailable")
                        )
                    }
                    runCatching { connectivity.unregisterNetworkCallback(this) }
                }
            }
            callbackRef.set(callback)
            continuation.invokeOnCancellation {
                runCatching { connectivity.bindProcessToNetwork(previousNetwork) }
                callbackRef.getAndSet(null)?.let { runCatching { connectivity.unregisterNetworkCallback(it) } }
            }
            try {
                val specifier = WifiNetworkSpecifier.Builder()
                    .setSsid(ssid)
                    .setWpa2Passphrase(passphrase)
                    .build()
                val request = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .setNetworkSpecifier(specifier)
                    .build()
                connectivity.requestNetwork(request, callback, HOTSPOT_JOIN_TIMEOUT_MS)
            } catch (e: SecurityException) {
                continuation.resumeWithException(permissionError(e))
                runCatching { connectivity.unregisterNetworkCallback(callback) }
            } catch (e: IllegalArgumentException) {
                continuation.resumeWithException(IOException("Android rejected the hotspot details", e))
                runCatching { connectivity.unregisterNetworkCallback(callback) }
            }
        }
    }

    internal fun requireWifiEnabled(isWifiEnabled: Boolean) {
        if (!isWifiEnabled) {
            throw IOException("Turn on Wi-Fi on the receiving device, then retry joining the sender's hotspot.")
        }
    }

    private fun hotspotFailure(reason: Int): String =
        "Android could not start a temporary hotspot (error $reason). Check Wi-Fi and tethering settings, then retry."

    private const val HOTSPOT_ADDRESS_TIMEOUT_MS = 8_000L
    private const val HOTSPOT_JOIN_TIMEOUT_MS = 60_000
}
