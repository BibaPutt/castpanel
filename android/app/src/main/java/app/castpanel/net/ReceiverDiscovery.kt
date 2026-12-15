package app.castpanel.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class DiscoveredReceiver(
    val name: String,
    val host: String,
    val port: Int,
    /** TXT record "v" from the receiver, e.g. "1". */
    val version: String? = null,
)

/**
 * mDNS discovery of `_castpanel._tcp` receivers (PLAN.md §5.2, M1).
 * Acceptance target: a receiver shows up in < 2 s on the same Wi-Fi.
 * Timestamps are logged under tag CastPanelDiscovery for gate evidence.
 */
class ReceiverDiscovery(context: Context) {
    private val appContext = context.applicationContext
    private val nsdManager =
        appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifiManager =
        appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager

    private val _receivers = MutableStateFlow<List<DiscoveredReceiver>>(emptyList())
    val receivers: StateFlow<List<DiscoveredReceiver>> = _receivers.asStateFlow()

    private val _discovering = MutableStateFlow(false)
    val discovering: StateFlow<Boolean> = _discovering.asStateFlow()

    private var multicastLock: WifiManager.MulticastLock? = null
    private var listener: NsdManager.DiscoveryListener? = null

    fun start() {
        if (_discovering.value) return
        multicastLock = wifiManager.createMulticastLock("castpanel-mdns").apply {
            setReferenceCounted(false)
            acquire()
        }
        val startedAt = System.currentTimeMillis()
        val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.e(TAG, "start failed type=$serviceType code=$errorCode")
                _discovering.value = false
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "stop failed type=$serviceType code=$errorCode")
            }

            override fun onDiscoveryStarted(serviceType: String) {
                _discovering.value = true
                Log.i(TAG, "discovery started at $startedAt")
            }

            override fun onDiscoveryStopped(serviceType: String) {
                _discovering.value = false
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                Log.i(TAG, "found ${serviceInfo.serviceName} -> resolving")
                @Suppress("DEPRECATION")
                nsdManager.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                        Log.w(TAG, "resolve failed ${serviceInfo.serviceName} code=$errorCode")
                    }

                    @Suppress("DEPRECATION")
                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                        val host = serviceInfo.host?.hostAddress ?: return
                        val receiver = DiscoveredReceiver(
                            name = serviceInfo.serviceName,
                            host = host,
                            port = serviceInfo.port,
                            version = serviceInfo
                                .attributes[VERSION_ATTR]?.let { String(it) },
                        )
                        val elapsed = System.currentTimeMillis() - startedAt
                        Log.i(
                            TAG,
                            "resolved name=${receiver.name} host=$host port=${receiver.port} " +
                                "in ${elapsed}ms from discovery start",
                        )
                        _receivers.update { current ->
                            (current.filterNot { it.host == host && it.port == receiver.port } +
                                receiver).sortedBy { it.name }
                        }
                    }
                })
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                Log.i(TAG, "lost ${serviceInfo.serviceName}")
                _receivers.update { current ->
                    current.filterNot { it.name == serviceInfo.serviceName }
                }
            }
        }
        listener = discoveryListener
        try {
            @Suppress("DEPRECATION")
            nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
        } catch (e: Exception) {
            Log.e(TAG, "discoverServices threw", e)
            _discovering.value = false
        }
    }

    fun stop() {
        listener?.let {
            try {
                nsdManager.stopServiceDiscovery(it)
            } catch (e: Exception) {
                Log.w(TAG, "stopServiceDiscovery threw", e)
            }
        }
        listener = null
        _discovering.value = false
        multicastLock?.let {
            if (it.isHeld) it.release()
        }
        multicastLock = null
    }

    private companion object {
        const val TAG = "CastPanelDiscovery"
        const val SERVICE_TYPE = "_castpanel._tcp."
        const val VERSION_ATTR = "v"
    }
}
