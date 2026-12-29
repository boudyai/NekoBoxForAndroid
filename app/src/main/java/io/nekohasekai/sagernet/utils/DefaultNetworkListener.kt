package io.nekohasekai.sagernet.utils

import android.annotation.TargetApi
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.ktx.Logs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.actor
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap

object DefaultNetworkListener {
    private sealed class NetworkMessage {
        class Start(val key: Any, val listener: (Network?) -> Unit) : NetworkMessage()
        class Get : NetworkMessage() {
            val response = CompletableDeferred<Network>()
        }

        class Stop(val key: Any) : NetworkMessage()

        class Put(val network: Network) : NetworkMessage()
        class Update(val network: Network) : NetworkMessage()
        class Lost(val network: Network) : NetworkMessage()
    }

    private val capabilityMaskCache = ConcurrentHashMap<Network, Int>()

    private fun computeRelevantCapabilitiesMask(caps: NetworkCapabilities): Int {
        var mask = 0
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) mask = mask or (1 shl 0)
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) mask = mask or (1 shl 1)
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) mask = mask or (1 shl 2)
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) mask = mask or (1 shl 3)
        if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) mask = mask or (1 shl 4)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_CONGESTED)
        ) {
            mask = mask or (1 shl 5)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_BANDWIDTH_CONSTRAINED)
        ) {
            mask = mask or (1 shl 6)
        }
        return mask
    }

    @Suppress("OPT_IN_USAGE")
    private val networkActor = GlobalScope.actor<NetworkMessage>(
        context = Dispatchers.Unconfined,
        capacity = Channel.UNLIMITED,
    ) {
        val listeners = mutableMapOf<Any, (Network?) -> Unit>()
        var network: Network? = null
        val pendingRequests = arrayListOf<NetworkMessage.Get>()

        fun dispatchAll(net: Network?) {
            for (listener in listeners.values.toList()) {
                runCatching { listener(net) }.onFailure { Logs.w(it) }
            }
        }

        for (message in channel) when (message) {
            is NetworkMessage.Start -> {
                if (listeners.isEmpty()) register()
                listeners[message.key] = message.listener
                if (network != null) {
                    runCatching { message.listener(network) }.onFailure { Logs.w(it) }
                }
            }

            is NetworkMessage.Get -> {
                if (listeners.isEmpty()) {
                    message.response.completeExceptionally(
                        IllegalStateException("Getting network without any listeners is not supported")
                    )
                } else if (network == null) {
                    pendingRequests += message
                } else {
                    message.response.complete(network)
                }
            }

            is NetworkMessage.Stop -> if (listeners.isNotEmpty() &&
                listeners.remove(message.key) != null && listeners.isEmpty()
            ) {
                network = null
                pendingRequests.forEach {
                    it.response.completeExceptionally(UnknownHostException("Network listener stopped"))
                }
                pendingRequests.clear()
                unregister()
            }

            is NetworkMessage.Put -> {
                network = message.network
                pendingRequests.forEach { it.response.complete(message.network) }
                pendingRequests.clear()
                dispatchAll(network)
            }

            is NetworkMessage.Update -> if (network == message.network) {
                dispatchAll(network)
            }

            is NetworkMessage.Lost -> if (network == message.network) {
                network = null
                dispatchAll(null)
            }
        }
    }

    suspend fun start(key: Any, listener: (Network?) -> Unit) =
        networkActor.send(NetworkMessage.Start(key, listener))

    fun startAsync(key: Any, listener: (Network?) -> Unit) {
        networkActor.trySend(NetworkMessage.Start(key, listener))
    }

    suspend fun get() = if (fallback) @TargetApi(23) {
        SagerNet.connectivity.activeNetwork
            ?: throw UnknownHostException() // failed to listen, return current if available
    } else NetworkMessage.Get().run {
        networkActor.send(this)
        response.await()
    }

    suspend fun stop(key: Any) = networkActor.send(NetworkMessage.Stop(key))

    fun stopAsync(key: Any) {
        networkActor.trySend(NetworkMessage.Stop(key))
    }

    // NB: this runs in ConnectivityThread, and this behavior cannot be changed until API 26
    private object Callback : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            capabilityMaskCache.remove(network)
            networkActor.trySend(NetworkMessage.Put(network))
        }

        override fun onCapabilitiesChanged(
            network: Network, networkCapabilities: NetworkCapabilities
        ) {
            // Ignore noisy RSSI / link-speed / bandwidth estimate ticks that do not change
            // transport type or metered/congested/constrained flags.
            val newMask = computeRelevantCapabilitiesMask(networkCapabilities)
            val prevMask = capabilityMaskCache.put(network, newMask)
            if (prevMask == newMask) return
            networkActor.trySend(NetworkMessage.Update(network))
        }

        override fun onLinkPropertiesChanged(
            network: Network, linkProperties: LinkProperties
        ) {
            networkActor.trySend(NetworkMessage.Update(network))
        }

        override fun onLost(network: Network) {
            capabilityMaskCache.remove(network)
            networkActor.trySend(NetworkMessage.Lost(network))
        }
    }

    @Volatile
    private var fallback = false
    private val request = NetworkRequest.Builder().apply {
        addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
        if (Build.VERSION.SDK_INT == 23) { // workarounds for OEM bugs
            removeCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            removeCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
        }
    }.build()
    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * Unfortunately registerDefaultNetworkCallback is going to return VPN interface since Android P DP1:
     * https://android.googlesource.com/platform/frameworks/base/+/dda156ab0c5d66ad82bdcf76cda07cbc0a9c8a2e
     *
     * This makes doing a requestNetwork with REQUEST necessary so that we don't get ALL possible networks that
     * satisfies default network capabilities but only THE default network. Unfortunately, we need to have
     * android.permission.CHANGE_NETWORK_STATE to be able to call requestNetwork.
     *
     * Source: https://android.googlesource.com/platform/frameworks/base/+/2df4c7d/services/core/java/com/android/server/ConnectivityService.java#887
     */
    private fun register() {
        try {
            fallback = false
            capabilityMaskCache.clear()
            when (Build.VERSION.SDK_INT) {
                in 31..Int.MAX_VALUE -> @TargetApi(31) {
                    SagerNet.connectivity.registerBestMatchingNetworkCallback(
                        request, Callback, mainHandler
                    )
                }

                in 28 until 31 -> @TargetApi(28) { // we want REQUEST here instead of LISTEN
                    SagerNet.connectivity.requestNetwork(request, Callback, mainHandler)
                }

                in 26 until 28 -> @TargetApi(26) {
                    SagerNet.connectivity.registerDefaultNetworkCallback(Callback, mainHandler)
                }

                in 24 until 26 -> @TargetApi(24) {
                    SagerNet.connectivity.registerDefaultNetworkCallback(Callback)
                }

                else -> {
                    SagerNet.connectivity.requestNetwork(request, Callback)
                    // known bug on API 23: https://stackoverflow.com/a/33509180/2245107
                }
            }
        } catch (e: Exception) {
            Logs.w(e)
            fallback = true
        }
    }

    private fun unregister() {
        capabilityMaskCache.clear()
        runCatching {
            SagerNet.connectivity.unregisterNetworkCallback(Callback)
        }
    }
}
