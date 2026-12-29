package moe.matsuri.nb4a

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.system.Os
import androidx.annotation.RequiresApi
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.bg.ServiceNotification
import io.nekohasekai.sagernet.bg.VpnService
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.SagerDatabase
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import io.nekohasekai.sagernet.utils.DefaultNetworkListener
import io.nekohasekai.sagernet.utils.PackageCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import libcore.BoxPlatformInterface
import libcore.InterfaceUpdateListener
import libcore.Libcore
import libcore.NB4AInterface
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class NativeInterface : BoxPlatformInterface, NB4AInterface {

    companion object {
        // Standard Linux IFF_* bitmask constants (matching libcore/link_flags_unix.go)
        private const val IFF_UP = 0x1
        private const val IFF_BROADCAST = 0x2
        private const val IFF_LOOPBACK = 0x8
        private const val IFF_POINTOPOINT = 0x10
        private const val IFF_RUNNING = 0x40
        private const val IFF_MULTICAST = 0x1000
    }

    private data class DefaultInterfaceSnapshot(
        val name: String,
        val index: Int,
        val isExpensive: Boolean,
        val isConstrained: Boolean,
        val addressesKey: String,
    )

    private class MonitorHandle(
        val listener: InterfaceUpdateListener,
        val closed: AtomicBoolean = AtomicBoolean(false),
        @Volatile var lastSnapshot: DefaultInterfaceSnapshot? = null,
    )

    // Keyed by monotonic Go monitor ID (Long), never by gomobile JNI proxy reference,
    // because gobind allocates a fresh Java proxy wrapper on each Go -> Java call.
    private val interfaceMonitors = ConcurrentHashMap<Long, MonitorHandle>()
    private val monitorScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    //  libbox interface

    override fun autoDetectInterfaceControl(fd: Int) {
        val vpn = DataStore.vpnService
        if (vpn != null) {
            if (!vpn.protect(fd)) {
                throw IllegalStateException("VpnService.protect($fd) failed")
            }
        } else if (DataStore.serviceMode == Key.MODE_VPN || DataStore.baseService is VpnService) {
            throw IllegalStateException("VpnService is not running while in VPN mode")
        }
    }

    override fun openTun(singTunOptionsJson: String, tunPlatformOptionsJson: String): Long {
        if (DataStore.vpnService == null) {
            throw Exception("no VpnService")
        }
        return DataStore.vpnService!!.startVpn(singTunOptionsJson, tunPlatformOptionsJson).toLong()
    }

    override fun useProcFS(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    override fun findConnectionOwner(
        ipProto: Int, srcIp: String, srcPort: Int, destIp: String, destPort: Int
    ): Int {
        return SagerNet.connectivity.getConnectionOwnerUid(
            ipProto, InetSocketAddress(srcIp, srcPort), InetSocketAddress(destIp, destPort)
        )
    }

    override fun packageNameByUid(uid: Int): String {
        PackageCache.awaitUidMapSync()

        if (uid <= 1000L) {
            return "android"
        }

        val packageNames = PackageCache.uidMap[uid]
        if (!packageNames.isNullOrEmpty()) for (packageName in packageNames) {
            return packageName
        }

        error("unknown uid $uid")
    }

    override fun uidByPackageName(packageName: String): Int {
        PackageCache.awaitUidMapSync()
        return PackageCache[packageName] ?: 0
    }

    // TODO: 'getter for connectionInfo: WifiInfo!' is deprecated
    @Suppress("DEPRECATION")
    override fun wifiState(): String = runCatching {
        val wifiManager =
            app.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                ?: return@runCatching ""
        val connectionInfo = wifiManager.connectionInfo ?: return@runCatching ""
        "${connectionInfo.ssid.orEmpty()},${connectionInfo.bssid.orEmpty()}"
    }.getOrDefault("")

    override fun startDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        val monitorId = listener.id()
        val handle = MonitorHandle(listener)
        val previous = interfaceMonitors.put(monitorId, handle)
        if (previous != null) {
            previous.closed.set(true)
            DefaultNetworkListener.stopAsync(previous)
        }

        // Populate initial default interface synchronously so sing-box NetworkManager has
        // a live underlying interface before StartStatePostStart (avoids startup NetworkPause).
        val initialNetwork = SagerNet.underlyingNetwork ?: findBestNonVpnNetwork()
        val initial = resolveDefaultInterfaceSnapshot(initialNetwork)
        if (initial != null && initial.index >= 0 && initial.name.isNotEmpty() && !handle.closed.get()) {
            handle.lastSnapshot = initial
            runCatching {
                listener.updateDefaultInterface(
                    initial.name,
                    initial.index,
                    initial.isExpensive,
                    initial.isConstrained,
                    DataStore.networkChangeResetConnections,
                )
            }.onFailure { Logs.w(it) }
        }

        DefaultNetworkListener.startAsync(handle) { network ->
            if (handle.closed.get()) return@startAsync
            monitorScope.launch {
                if (handle.closed.get()) return@launch
                val snap = resolveDefaultInterfaceSnapshot(network) ?: return@launch
                if (handle.closed.get()) return@launch
                if (handle.lastSnapshot == snap) return@launch
                handle.lastSnapshot = snap
                runCatching {
                    listener.updateDefaultInterface(
                        snap.name,
                        snap.index,
                        snap.isExpensive,
                        snap.isConstrained,
                        DataStore.networkChangeResetConnections,
                    )
                }.onFailure { Logs.w(it) }
            }
        }
    }

    override fun closeDefaultInterfaceMonitor(listener: InterfaceUpdateListener) {
        val handle = interfaceMonitors.remove(listener.id()) ?: return
        handle.closed.set(true)
        DefaultNetworkListener.stopAsync(handle)
    }

    @Suppress("DEPRECATION")
    override fun getInterfaces(): String {
        val cm = SagerNet.connectivity
        val seenNames = HashSet<String>()
        val result = JSONArray()

        val candidates = LinkedHashSet<Network>()
        SagerNet.underlyingNetwork?.let { candidates.add(it) }
        runCatching { cm.allNetworks }.getOrNull()?.let { candidates.addAll(it) }

        for (network in candidates) {
            val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull() ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            val lp = runCatching { cm.getLinkProperties(network) }.getOrNull() ?: continue
            val ifName = lp.interfaceName?.takeIf { it.isNotBlank() } ?: continue
            if (!seenNames.add(ifName)) continue

            val netIf = runCatching { NetworkInterface.getByName(ifName) }.getOrNull()
            val ifIndex = resolveInterfaceIndex(ifName, netIf)
            if (ifIndex <= 0) continue

            val mtu = when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && lp.mtu > 0 -> lp.mtu
                netIf != null -> runCatching { netIf.mtu }.getOrDefault(0)
                else -> 0
            }

            val flags = resolveInterfaceFlags(netIf)
            val addresses = JSONArray()
            for (linkAddr in lp.linkAddresses) {
                val hostAddr = linkAddr.address?.hostAddress?.substringBefore('%') ?: continue
                addresses.put("$hostAddr/${linkAddr.prefixLength}")
            }

            val dnsServers = JSONArray()
            for (dns in lp.dnsServers) {
                val hostAddr = dns.hostAddress?.substringBefore('%') ?: continue
                dnsServers.put(hostAddr)
            }

            val gateways = JSONArray()
            for (route in lp.routes) {
                if (!route.isDefaultRoute) continue
                val gw = route.gateway?.hostAddress?.substringBefore('%') ?: continue
                if (gw != "0.0.0.0" && gw != "::") {
                    gateways.put(gw)
                }
            }

            val ifType = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Libcore.InterfaceTypeWIFI
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Libcore.InterfaceTypeCellular
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> Libcore.InterfaceTypeEthernet
                else -> Libcore.InterfaceTypeOther
            }
            val metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            val constrained = isNetworkConstrained(caps)

            result.put(
                JSONObject().apply {
                    put("index", ifIndex)
                    put("mtu", mtu)
                    put("name", ifName)
                    put("addresses", addresses)
                    put("flags", flags)
                    put("type", ifType)
                    put("dns_servers", dnsServers)
                    put("gateways", gateways)
                    put("metered", metered)
                    put("constrained", constrained)
                }
            )
        }
        return result.toString()
    }

    @Suppress("DEPRECATION")
    private fun findBestNonVpnNetwork(): Network? {
        val cm = SagerNet.connectivity
        val active = runCatching { cm.activeNetwork }.getOrNull()
        if (active != null) {
            val caps = runCatching { cm.getNetworkCapabilities(active) }.getOrNull()
            if (caps != null && !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                return active
            }
        }
        val all = runCatching { cm.allNetworks }.getOrNull() ?: return null
        return all.firstOrNull { net ->
            val caps = runCatching { cm.getNetworkCapabilities(net) }.getOrNull()
            caps != null &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }
    }

    /**
     * Resolves a physical network into a snapshot for Go's DefaultInterfaceMonitor.
     * Returns `null` when [network] is our own VPN transport (e.g., API 24-27 callbacks)
     * so callers ignore it instead of falsely triggering NetworkPause.
     */
    private fun resolveDefaultInterfaceSnapshot(network: Network?): DefaultInterfaceSnapshot? {
        if (network == null) {
            return DefaultInterfaceSnapshot("", -1, false, false, "")
        }
        val cm = SagerNet.connectivity
        val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
        if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) {
            return null
        }
        val lp = runCatching { cm.getLinkProperties(network) }.getOrNull()
            ?: return DefaultInterfaceSnapshot("", -1, false, false, "")
        val ifName = lp.interfaceName?.takeIf { it.isNotBlank() }
            ?: return DefaultInterfaceSnapshot("", -1, false, false, "")
        val netIf = runCatching { NetworkInterface.getByName(ifName) }.getOrNull()
        val ifIndex = resolveInterfaceIndex(ifName, netIf)
        if (ifIndex <= 0) {
            return DefaultInterfaceSnapshot("", -1, false, false, "")
        }
        val isExpensive = caps?.let {
            !it.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        } ?: runCatching { cm.isActiveNetworkMetered }.getOrDefault(false)
        val isConstrained = isNetworkConstrained(caps)
        val addressesKey = lp.linkAddresses.mapNotNull { la ->
            la.address?.hostAddress?.substringBefore('%')?.let { "$it/${la.prefixLength}" }
        }.sorted().joinToString(",")
        return DefaultInterfaceSnapshot(ifName, ifIndex, isExpensive, isConstrained, addressesKey)
    }

    private fun resolveInterfaceIndex(ifName: String, netIf: NetworkInterface?): Int {
        val osIdx = runCatching { Os.if_nametoindex(ifName) }.getOrDefault(0)
        if (osIdx > 0) return osIdx
        return runCatching { netIf?.index ?: -1 }.getOrDefault(-1)
    }

    private fun resolveInterfaceFlags(netIf: NetworkInterface?): Int {
        if (netIf == null) return IFF_UP or IFF_RUNNING
        var flags = 0
        if (runCatching { netIf.isUp }.getOrDefault(true)) {
            flags = flags or IFF_UP or IFF_RUNNING
        }
        if (runCatching { netIf.isLoopback }.getOrDefault(false)) {
            flags = flags or IFF_LOOPBACK
        }
        if (runCatching { netIf.isPointToPoint }.getOrDefault(false)) {
            flags = flags or IFF_POINTOPOINT
        }
        if (runCatching { netIf.supportsMulticast() }.getOrDefault(false)) {
            flags = flags or IFF_MULTICAST
        }
        val hasBroadcast = runCatching {
            netIf.interfaceAddresses.any { it.broadcast != null }
        }.getOrDefault(false)
        if (hasBroadcast) {
            flags = flags or IFF_BROADCAST
        }
        return if (flags == 0) (IFF_UP or IFF_RUNNING) else flags
    }

    private fun isNetworkConstrained(caps: NetworkCapabilities?): Boolean {
        val cm = SagerNet.connectivity
        val dataSaver = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N &&
            runCatching {
                cm.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
            }.getOrDefault(false)
        if (dataSaver) return true
        if (caps == null) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_CONGESTED)
        ) {
            return true
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM &&
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_BANDWIDTH_CONSTRAINED)
        ) {
            return true
        }
        return false
    }

    // nb4a interface

    override fun useOfficialAssets(): Boolean {
        return DataStore.rulesProvider == 0
    }

    override fun selector_OnProxySelected(selectorTag: String, tag: String) {
        if (selectorTag != "proxy") {
            Logs.d("other selector: $selectorTag")
            return
        }
        Libcore.resetAllConnections(true)
        DataStore.baseService?.apply {
            runOnDefaultDispatcher {
                val id = data.proxy!!.config.profileTagMap
                    .filterValues { it == tag }.keys.firstOrNull() ?: -1
                val ent = SagerDatabase.proxyDao.getById(id) ?: return@runOnDefaultDispatcher
                // traffic & title
                data.proxy?.apply {
                    looper?.selectMain(id)
                    displayProfileName = ServiceNotification.genTitle(ent)
                    data.notification?.postNotificationTitle(displayProfileName)
                }
                // post binder
                data.binder.broadcast { b ->
                    b.cbSelectorUpdate(id)
                }
            }
        }
    }

}
