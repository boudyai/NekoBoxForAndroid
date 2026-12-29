package io.nekohasekai.sagernet.bg

import android.Manifest
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.net.IpPrefix
import android.net.ProxyInfo
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import io.nekohasekai.sagernet.*
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.fmt.LOCALHOST
import io.nekohasekai.sagernet.fmt.hysteria.HysteriaBean
import io.nekohasekai.sagernet.ktx.*
import io.nekohasekai.sagernet.ui.VpnRequestActivity
import android.net.VpnService as BaseVpnService

class VpnService : BaseVpnService(),
    BaseService.Interface {

    companion object {

        const val PRIVATE_VLAN4_CLIENT = "172.19.0.1"
        const val PRIVATE_VLAN4_ROUTER = "172.19.0.2"
        const val FAKEDNS_VLAN4_CLIENT = "198.18.0.0"
        const val PRIVATE_VLAN6_CLIENT = "fdfe:dcba:9876::1"
        const val PRIVATE_VLAN6_ROUTER = "fdfe:dcba:9876::2"

    }

    var conn: ParcelFileDescriptor? = null

    private var metered = false

    override var upstreamInterfaceName: String? = null

    override suspend fun startProcesses() {
        DataStore.vpnService = this
        super.startProcesses() // launch proxy instance
    }

    override var wakeLock: PowerManager.WakeLock? = null

    override fun acquireWakeLock(timeoutMs: Long) {
        releaseWakeLock()
        wakeLock = SagerNet.power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "sagernet:vpn")
            .apply {
                setReferenceCounted(false)
                acquire(timeoutMs)
            }
    }

    @Suppress("EXPERIMENTAL_API_USAGE")
    override suspend fun killProcesses() {
        conn?.close()
        conn = null
        super.killProcesses()
    }

    override fun onBind(intent: Intent) = when (intent.action) {
        SERVICE_INTERFACE -> super<BaseVpnService>.onBind(intent)
        else -> super<BaseService.Interface>.onBind(intent)
    }

    override val data = BaseService.Data(this)
    override val tag = "SagerNetVpnService"
    override fun createNotification(profileName: String) =
        ServiceNotification(this, profileName, "service-vpn")

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val alwaysOn = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && isAlwaysOn
        val isVpnSystemStart = intent?.action == SERVICE_INTERFACE
        if (DataStore.serviceMode == Key.MODE_VPN || alwaysOn || isVpnSystemStart) {
            if (prepare(this) != null) {
                if (data.notification == null) {
                    runCatching { data.notification = createNotification("") }
                }
                runCatching {
                    startActivity(
                        Intent(
                            this, VpnRequestActivity::class.java
                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            } else {
                val result = super<BaseService.Interface>.onStartCommand(intent, flags, startId)
                return if (alwaysOn) Service.START_STICKY else result
            }
        } else if (data.notification == null) {
            runCatching { data.notification = createNotification("") }
        }
        stopRunner()
        return Service.START_NOT_STICKY
    }

    inner class NullConnectionException : NullPointerException(),
        BaseService.ExpectedException {
        override fun getLocalizedMessage() = getString(R.string.reboot_required)
    }

    fun startVpn(tunOptionsJson: String, tunPlatformOptionsJson: String): Int {
        val tunOptions = VpnTunConfig.parseTunOptions(tunOptionsJson, DataStore.mtu)
        val ipv6Mode = DataStore.ipv6Mode
        val alwaysOn = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && isAlwaysOn
        val lockdown = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && isLockdownEnabled
        val runningInProfile = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            runCatching { SagerNet.user.isProfile }.getOrDefault(false)
        val hasSecondaryProfiles = Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM &&
            runCatching { SagerNet.user.userProfiles.size > 1 }.getOrDefault(false)

        if (alwaysOn || lockdown || runningInProfile || hasSecondaryProfiles) {
            Logs.d(
                "VPN start context: alwaysOn=$alwaysOn, lockdown=$lockdown, " +
                    "inProfile=$runningInProfile, multiProfile=$hasSecondaryProfiles"
            )
        }

        val legacyBypassRoutes =
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU && DataStore.bypassLan && !lockdown) {
                resources.getStringArray(R.array.bypass_private_route).toList()
            } else {
                emptyList()
            }

        val routePlan = VpnTunConfig.planRoutes(
            tunOptions = tunOptions,
            apiLevel = Build.VERSION.SDK_INT,
            bypassLan = DataStore.bypassLan,
            ipv6Mode = ipv6Mode,
            isLockdownEnabled = lockdown,
            legacyBypassPrivateRoutes = legacyBypassRoutes,
        )

        val builder = Builder()
            .setConfigureIntent(SagerNet.configureIntent(this))
            .setSession(getString(R.string.app_name))
            .setMtu(routePlan.mtu)

        // Addresses (parsed from tunOptionsJson as the single source of truth)
        for (addr in routePlan.addresses) {
            builder.addAddress(addr.address, addr.prefixLength)
        }

        // DNS servers
        for (dns in routePlan.dnsServers) {
            builder.addDnsServer(dns)
        }

        // Include routes
        for (route in routePlan.includeRoutes) {
            builder.addRoute(route.address, route.prefixLength)
        }

        // Exclude routes on API 33+ (replaces legacy 155-entry static CIDR complement)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            for (exclude in routePlan.excludeRoutes) {
                val inet = TunPrefix.parseNumericInetAddress(exclude.address) ?: continue
                builder.excludeRoute(IpPrefix(inet, exclude.prefixLength))
            }
        }

        updateUnderlyingNetwork(builder)

        // Per-app routing
        val selfPackage = packageName
        val proxyApps = DataStore.proxyApps
        var bypass = DataStore.bypass
        val needBypassRootUid = data.proxy?.config?.trafficMap?.values?.any {
            it.firstOrNull()?.hysteriaBean?.protocol == HysteriaBean.PROTOCOL_FAKETCP
        } == true

        val customIncludePackages = tunOptions.includePackages
        val customExcludePackages = tunOptions.excludePackages

        if (proxyApps || needBypassRootUid || customIncludePackages.isNotEmpty() || customExcludePackages.isNotEmpty()) {
            val individual = mutableSetOf<String>()
            val allApps by lazy {
                runCatching {
                    packageManager.getInstalledPackages(PackageManager.GET_PERMISSIONS).filter {
                        when (it.packageName) {
                            selfPackage -> false
                            "android" -> true
                            else -> it.requestedPermissions?.contains(Manifest.permission.INTERNET) == true
                        }
                    }.map { it.packageName }
                }.getOrElse {
                    Logs.w(it)
                    emptyList()
                }
            }

            when {
                proxyApps -> {
                    individual.addAll(DataStore.individual.split('\n').map { it.trim() }.filter { it.isNotEmpty() })
                    if (bypass && needBypassRootUid) {
                        val individualNew = allApps.toMutableList()
                        individualNew.removeAll(individual)
                        individual.clear()
                        individual.addAll(individualNew)
                        bypass = false
                    }
                }

                needBypassRootUid -> {
                    individual.addAll(allApps)
                    bypass = false
                }

                customIncludePackages.isNotEmpty() -> {
                    individual.addAll(customIncludePackages)
                    bypass = false
                }

                else -> {
                    individual.addAll(customExcludePackages)
                    bypass = true
                }
            }

            if (lockdown && bypass) {
                Logs.w("Lockdown VPN is enabled; skipping per-app bypass list to avoid blocking apps")
            } else {
                if (hasSecondaryProfiles && !runningInProfile && !bypass) {
                    Logs.d("Allow-list VPN active on multi-profile device; Private Space apps remain isolated to their profile")
                }

                val added = mutableListOf<String>()
                individual.apply {
                    // Keep NekoBox itself routed through VPN when in allow-list mode; never disallow self.
                    remove(selfPackage)
                    if (!bypass) add(selfPackage)
                }.forEach { pkg ->
                    try {
                        if (bypass) {
                            builder.addDisallowedApplication(pkg)
                        } else {
                            builder.addAllowedApplication(pkg)
                        }
                        added.add(pkg)
                    } catch (ex: PackageManager.NameNotFoundException) {
                        Logs.w(ex)
                    }
                }

                if (bypass) {
                    Logs.d("Add bypass: ${added.joinToString(", ")}")
                } else {
                    Logs.d("Add allow: ${added.joinToString(", ")}")
                }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val platformHttpProxy = VpnTunConfig.parsePlatformHttpProxy(tunPlatformOptionsJson)
            if (platformHttpProxy != null) {
                builder.setHttpProxy(
                    ProxyInfo.buildDirectProxy(
                        platformHttpProxy.server,
                        platformHttpProxy.serverPort,
                        platformHttpProxy.bypassDomains
                    )
                )
            } else if (DataStore.appendHttpProxy) {
                builder.setHttpProxy(ProxyInfo.buildDirectProxy(LOCALHOST, DataStore.mixedPort))
            }

            metered = DataStore.meteredNetwork
            builder.setMetered(metered)
        }

        conn = builder.establish() ?: throw NullConnectionException()

        return conn!!.fd
    }

    fun updateUnderlyingNetwork(builder: Builder? = null) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
            val network = SagerNet.underlyingNetwork
            val networks = network?.let { arrayOf(it) }
            if (builder != null) {
                if (networks != null) {
                    builder.setUnderlyingNetworks(networks)
                }
            } else {
                setUnderlyingNetworks(networks)
            }
        }
    }

    override fun onRevoke() = stopRunner()

    override fun onDestroy() {
        releaseWakeLock()
        DataStore.vpnService = null
        super.onDestroy()
        data.binder.close()
    }
}
