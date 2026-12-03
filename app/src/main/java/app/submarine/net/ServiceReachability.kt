package app.submarine.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.flow
import org.json.JSONObject
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import java.util.concurrent.ConcurrentHashMap

data class ProbeResult(val available: Boolean, val elapsedMs: Long? = null, val timeout: Boolean = false)
data class NetworkStatus(val access: ServiceAccess = ServiceAccess.CHECKING, val google: ProbeResult? = null, val disk: ProbeResult? = null)

enum class ServiceAccess { CHECKING, GOOGLE, DISK_ONLY, UNREACHABLE }
fun serviceAccess(google: Boolean, disk: Boolean) = when {
    google -> ServiceAccess.GOOGLE
    disk -> ServiceAccess.DISK_ONLY
    else -> ServiceAccess.UNREACHABLE
}

/** Reachability only: a Disk 401 proves the API responded, not that file transfers work. */
class ServiceReachability(context: Context) {
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    val states = flow {
        coroutineScope {
            val changes = Channel<Unit>(Channel.CONFLATED)
            val knownCapabilities = ConcurrentHashMap<Network, Int>()
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) { changes.trySend(Unit) }
                override fun onLost(network: Network) { knownCapabilities.remove(network); changes.trySend(Unit) }
                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                    val bits = listOf(
                        NetworkCapabilities.NET_CAPABILITY_INTERNET,
                        NetworkCapabilities.NET_CAPABILITY_VALIDATED,
                        NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL
                    ).fold(0) { flags, capability ->
                        (flags shl 1) or if (capabilities.hasCapability(capability)) 1 else 0
                    }
                    if (knownCapabilities.put(network, bits) != bits) changes.trySend(Unit)
                }
            }
            connectivity.registerDefaultNetworkCallback(callback)
            var status = NetworkStatus()
            var unsuccessful = 0
            try {
                while(isActive) {
                    val results = Channel<Pair<Boolean,ProbeResult>>(2)
                    launch(Dispatchers.IO) { results.send(true to probe(true)) }
                    launch(Dispatchers.IO) { results.send(false to probe(false)) }
                    var google: Boolean? = null
                    var disk: Boolean? = null
                    repeat(2) {
                        val (isGoogle, available) = results.receive()
                        if(isGoogle) google = available.available else disk = available.available
                        val access = when {
                            google == true -> ServiceAccess.GOOGLE
                            disk == true -> ServiceAccess.DISK_ONLY
                            google == false && disk == false -> ServiceAccess.UNREACHABLE
                            else -> status.access
                        }
                        status = if(isGoogle) status.copy(access = access,google = available) else status.copy(access = access,disk = available)
                        emit(status)
                    }
                    results.close()
                    unsuccessful = if (status.access == ServiceAccess.GOOGLE) 0 else (unsuccessful + 1).coerceAtMost(4)
                    val interval = reachabilityInterval(unsuccessful)
                    if (withTimeoutOrNull(interval) { changes.receive() } != null) unsuccessful = 0
                    delay(500) // Coalesce network handover notifications.
                }
            } finally {
                connectivity.unregisterNetworkCallback(callback)
                changes.close()
            }
        }
    }

    suspend fun checkOnce():ServiceAccess=coroutineScope {
        val google=async(Dispatchers.IO) { probe(true).available }
        val disk=async(Dispatchers.IO) { probe(false).available }
        serviceAccess(google.await(),disk.await())
    }

    internal suspend fun diskAvailable(network: Network): Boolean =
        withContext(Dispatchers.IO) { probe(google = false, network = network).available }

    private fun probe(google: Boolean, network: Network? = null): ProbeResult {
        val started = android.os.SystemClock.elapsedRealtime()
        val url = if(google) "https://www.google.com/generate_204" else "https://cloud-api.yandex.net/v1/disk/"
        val endpoint = URL(url)
        val connection = try {
            (network?.openConnection(endpoint) ?: endpoint.openConnection()) as HttpsURLConnection
        } catch (_: Exception) {
            return ProbeResult(false)
        }
        return try {
            connection.connectTimeout = 5_000
            connection.readTimeout = 5_000
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.setRequestProperty("Accept", "application/json")
            val available = if(google) connection.responseCode == 204
            else {
                // No account/token is sent. Do not mistake a login page for the Disk API.
                connection.responseCode == 401 &&
                    connection.contentType.orEmpty().contains("application/json") &&
                    connection.errorStream?.use {
                        val bytes = java.io.ByteArrayOutputStream()
                        val buffer = ByteArray(1024)
                        while(true) {
                            val count = it.read(buffer)
                            if(count < 0) break
                            if(bytes.size() + count > 4096) return@use false
                            bytes.write(buffer,0,count)
                        }
                        JSONObject(bytes.toString("UTF-8")).optString("error") == "UnauthorizedError"
                    } == true
            }
            ProbeResult(available,android.os.SystemClock.elapsedRealtime()-started)
        } catch(_: java.net.SocketTimeoutException) { ProbeResult(false,timeout = true) }
        catch(_: Exception) { ProbeResult(false) } finally { connection.disconnect() }
    }
}

internal fun reachabilityInterval(unsuccessful: Int): Long =
    if (unsuccessful <= 0) 60_000L else minOf(30_000L, 5_000L shl (unsuccessful - 1).coerceAtMost(3))
