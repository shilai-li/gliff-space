package com.gliff.space.core

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Nearby Linux / Omarchy host discovered via LAN mDNS (`_ssh._tcp.`).
 */
data class DiscoveredLanHost(
    val serviceName: String,
    val hostAddress: String,
    val port: Int
) {
    val key: String get() = "$hostAddress:$port"
}

/**
 * Zero-dependency LAN SSH host discovery using Android's `NsdManager` (`_ssh._tcp.`).
 *
 * Runs only while the launch screen or host editor is visible so active remote-desktop streaming
 * pays zero background multicast or battery cost.
 */
class LanHostDiscovery(
    context: Context,
    private val onHostsChanged: (List<DiscoveredLanHost>) -> Unit
) {
    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val callbackExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "gliff-nsd").apply { isDaemon = true }
    }
    private val discovered = ConcurrentHashMap<String, DiscoveredLanHost>()
    private val serviceCallbacks = ConcurrentHashMap<String, NsdManager.ServiceInfoCallback>()

    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var running = false

    @Synchronized
    fun start() {
        if (running) return
        val mgr = nsdManager ?: return
        running = true
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                Log.d(TAG, "LAN SSH discovery started ($regType)")
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                val name = serviceInfo.serviceName ?: return
                if (serviceCallbacks.containsKey(name)) return
                val infoCb = object : NsdManager.ServiceInfoCallback {
                    override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                        serviceCallbacks.remove(name)
                    }

                    override fun onServiceUpdated(resolved: NsdServiceInfo) {
                        val addr = pickBestAddress(resolved.hostAddresses) ?: return
                        val port = resolved.port.takeIf { it in 1..65535 } ?: 22
                        val item = DiscoveredLanHost(
                            serviceName = resolved.serviceName.ifBlank { addr },
                            hostAddress = addr,
                            port = port
                        )
                        discovered[name] = item
                        emitSnapshot()
                    }

                    override fun onServiceLost() {
                        discovered.remove(name)
                        emitSnapshot()
                    }

                    override fun onServiceInfoCallbackUnregistered() {
                        serviceCallbacks.remove(name)
                    }
                }
                serviceCallbacks[name] = infoCb
                runCatching {
                    mgr.registerServiceInfoCallback(serviceInfo, callbackExecutor, infoCb)
                }.onFailure {
                    serviceCallbacks.remove(name)
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                val name = serviceInfo.serviceName ?: return
                serviceCallbacks.remove(name)?.let { cb ->
                    runCatching { mgr.unregisterServiceInfoCallback(cb) }
                }
                if (discovered.remove(name) != null) {
                    emitSnapshot()
                }
            }

            override fun onDiscoveryStopped(serviceType: String) {
                Log.d(TAG, "LAN SSH discovery stopped")
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "LAN SSH discovery start failed: $errorCode")
                stop()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "LAN SSH discovery stop failed: $errorCode")
            }
        }
        discoveryListener = listener
        runCatching {
            mgr.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure { err ->
            Log.w(TAG, "Failed to start NsdManager discovery", err)
            running = false
            discoveryListener = null
        }
    }

    @Synchronized
    fun stop() {
        if (!running) return
        running = false
        val mgr = nsdManager
        discoveryListener?.let { listener ->
            runCatching { mgr?.stopServiceDiscovery(listener) }
        }
        discoveryListener = null
        serviceCallbacks.values.forEach { cb ->
            runCatching { mgr?.unregisterServiceInfoCallback(cb) }
        }
        serviceCallbacks.clear()
        discovered.clear()
    }

    fun release() {
        stop()
        callbackExecutor.shutdownNow()
    }

    private fun emitSnapshot() {
        val list = discovered.values
            .distinctBy { it.key }
            .sortedWith(compareBy({ it.serviceName.lowercase() }, { it.hostAddress }))
        onHostsChanged(list)
    }

    companion object {
        private const val TAG = "LanHostDiscovery"
        private const val SERVICE_TYPE = "_ssh._tcp."

        internal fun pickBestAddress(addresses: List<InetAddress>): String? {
            val valid = addresses.filterNot { it.isLoopbackAddress || it.isLinkLocalAddress }
            val ipv4 = valid.firstOrNull { it is Inet4Address }
            val chosen = ipv4 ?: valid.firstOrNull() ?: return null
            return chosen.hostAddress?.substringBefore('%')
        }
    }
}
