package com.androidcameramcp.agent.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import com.androidcameramcp.agent.log.TraceLog
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Discover Android Camera MCP gateways advertised via mDNS / NSD.
 *
 * Service type: `_android-camera-mcp._tcp`
 * TXT keys: `path` (unused), `proto` = `1`
 *
 * Discovery is best-effort: some OEM ROMs throttle NSD, and the phone must be
 * on the same LAN. Callers should always keep a manual host/port fallback.
 */
class GatewayDiscovery(context: Context) {

    data class Gateway(
        val host: String,
        val port: Int,
        val name: String,
    )

    private val nsd = context.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val tag = "Discovery"

    /**
     * Scan for up to [timeoutMs]. Returns the list of resolved gateways found
     * (deduplicated by host:port). Empty list on timeout or if NSD is unavailable.
     */
    suspend fun discover(timeoutMs: Long = 4_000L): List<Gateway> =
        suspendCancellableCoroutine { cont ->
            val found = LinkedHashMap<String, Gateway>()
            var discoveryListener: NsdManager.DiscoveryListener? = null
            val resolveInFlight = HashSet<String>()

            fun finish() {
                try {
                    discoveryListener?.let { nsd.stopServiceDiscovery(it) }
                } catch (_: Exception) {
                }
                discoveryListener = null
                if (cont.isActive) cont.resume(found.values.toList())
            }

            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) {
                    TraceLog.d(tag, "NSD discovery started for $serviceType")
                }

                override fun onServiceFound(service: NsdServiceInfo) {
                    if (service.serviceType?.contains(SERVICE_TYPE_SHORT) != true &&
                        service.serviceType != SERVICE_TYPE
                    ) {
                        return
                    }
                    val key = "${service.serviceName}"
                    if (!resolveInFlight.add(key)) return
                    try {
                        nsd.resolveService(
                            service,
                            object : NsdManager.ResolveListener {
                                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                                    resolveInFlight.remove(key)
                                    TraceLog.d(tag, "Resolve failed for ${serviceInfo.serviceName}: $errorCode")
                                }

                                override fun onServiceResolved(info: NsdServiceInfo) {
                                    resolveInFlight.remove(key)
                                    val host = info.host?.hostAddress ?: return
                                    val port = info.port
                                    if (port <= 0 || port > 65535) return
                                    val g = Gateway(host, port, info.serviceName ?: "gateway")
                                    found["$host:$port"] = g
                                    TraceLog.i(tag, "Found gateway ${g.name} at ${g.host}:${g.port}")
                                }
                            },
                        )
                    } catch (e: Exception) {
                        resolveInFlight.remove(key)
                        TraceLog.w(tag, "resolveService failed: ${e.message}")
                    }
                }

                override fun onServiceLost(service: NsdServiceInfo) {
                    // Keep last-known; UI will re-scan.
                }

                override fun onDiscoveryStopped(serviceType: String) {
                    TraceLog.d(tag, "NSD discovery stopped")
                }

                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    TraceLog.w(tag, "NSD start failed: $errorCode")
                    finish()
                }

                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                    TraceLog.w(tag, "NSD stop failed: $errorCode")
                }
            }
            discoveryListener = listener

            try {
                nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            } catch (e: Exception) {
                TraceLog.w(tag, "discoverServices failed: ${e.message}")
                cont.resume(emptyList())
                return@suspendCancellableCoroutine
            }

            val timer = android.os.Handler(android.os.Looper.getMainLooper())
            val stopRunnable = Runnable { finish() }
            timer.postDelayed(stopRunnable, timeoutMs)

            cont.invokeOnCancellation {
                timer.removeCallbacks(stopRunnable)
                try {
                    discoveryListener?.let { nsd.stopServiceDiscovery(it) }
                } catch (_: Exception) {
                }
            }
        }

    companion object {
        /** Full DNS-SD type including protocol. */
        const val SERVICE_TYPE = "_android-camera-mcp._tcp."
        const val SERVICE_TYPE_SHORT = "_android-camera-mcp._tcp"
    }
}
