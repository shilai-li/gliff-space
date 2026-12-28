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
    val port: Int,
    val isPairingServer: Boolean = false
) {
    val key: String get() = "${if (isPairingServer) "pair" else "ssh"}:$hostAddress:$port"
    val sshKey: String get() = "$hostAddress:$port"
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

    private var sshDiscoveryListener: NsdManager.DiscoveryListener? = null
    private var pairDiscoveryListener: NsdManager.DiscoveryListener? = null
    private var running = false

    @Synchronized
    fun start() {
        if (running) return
        val mgr = nsdManager ?: return
        running = true
        sshDiscoveryListener = startServiceType(mgr, SSH_SERVICE_TYPE, isPairing = false)
        pairDiscoveryListener = startServiceType(mgr, PAIR_SERVICE_TYPE, isPairing = true)
    }

    private fun startServiceType(
        mgr: NsdManager,
        serviceType: String,
        isPairing: Boolean
    ): NsdManager.DiscoveryListener? {
        val prefix = if (isPairing) "pair:" else "ssh:"
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                Log.d(TAG, "LAN mDNS discovery started ($regType)")
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                val name = serviceInfo.serviceName ?: return
                val mapKey = "$prefix$name"
                if (serviceCallbacks.containsKey(mapKey)) return
                val infoCb = object : NsdManager.ServiceInfoCallback {
                    override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                        serviceCallbacks.remove(mapKey)
                    }

                    override fun onServiceUpdated(resolved: NsdServiceInfo) {
                        val addr = pickBestAddress(resolved.hostAddresses) ?: return
                        val defaultPort = if (isPairing) 0 else 22
                        val port = resolved.port.takeIf { it in 1..65535 } ?: defaultPort
                        if (port <= 0) return
                        val item = DiscoveredLanHost(
                            serviceName = resolved.serviceName.ifBlank { addr },
                            hostAddress = addr,
                            port = port,
                            isPairingServer = isPairing
                        )
                        discovered[mapKey] = item
                        emitSnapshot()
                    }

                    override fun onServiceLost() {
                        discovered.remove(mapKey)
                        emitSnapshot()
                    }

                    override fun onServiceInfoCallbackUnregistered() {
                        serviceCallbacks.remove(mapKey)
                    }
                }
                serviceCallbacks[mapKey] = infoCb
                runCatching {
                    mgr.registerServiceInfoCallback(serviceInfo, callbackExecutor, infoCb)
                }.onFailure {
                    serviceCallbacks.remove(mapKey)
                }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                val name = serviceInfo.serviceName ?: return
                val mapKey = "$prefix$name"
                serviceCallbacks.remove(mapKey)?.let { cb ->
                    runCatching { mgr.unregisterServiceInfoCallback(cb) }
                }
                if (discovered.remove(mapKey) != null) {
                    emitSnapshot()
                }
            }

            override fun onDiscoveryStopped(serviceType: String) {
                Log.d(TAG, "LAN mDNS discovery stopped ($serviceType)")
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "LAN mDNS discovery start failed ($serviceType): $errorCode")
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "LAN mDNS discovery stop failed ($serviceType): $errorCode")
            }
        }
        return runCatching {
            mgr.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
            listener
        }.onFailure { err ->
            Log.w(TAG, "Failed to start NsdManager discovery ($serviceType)", err)
        }.getOrNull()
    }

    @Synchronized
    fun stop() {
        if (!running) return
        running = false
        val mgr = nsdManager
        sshDiscoveryListener?.let { listener ->
            runCatching { mgr?.stopServiceDiscovery(listener) }
        }
        pairDiscoveryListener?.let { listener ->
            runCatching { mgr?.stopServiceDiscovery(listener) }
        }
        sshDiscoveryListener = null
        pairDiscoveryListener = null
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
            .sortedWith(
                compareByDescending<DiscoveredLanHost> { it.isPairingServer }
                    .thenBy { it.serviceName.lowercase() }
                    .thenBy { it.hostAddress }
            )
        onHostsChanged(list)
    }

    companion object {
        private const val TAG = "LanHostDiscovery"
        private const val SSH_SERVICE_TYPE = "_ssh._tcp."
        private const val PAIR_SERVICE_TYPE = "_gliffpair._tcp."

        internal fun pickBestAddress(addresses: List<InetAddress>): String? {
            val valid = addresses.filterNot { it.isLoopbackAddress || it.isLinkLocalAddress }
            val ipv4 = valid.firstOrNull { it is Inet4Address }
            val chosen = ipv4 ?: valid.firstOrNull() ?: return null
            return chosen.hostAddress?.substringBefore('%')
        }
    }
}
