package io.nekohasekai.sagernet.utils

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import io.nekohasekai.sagernet.ktx.app
import io.nekohasekai.sagernet.ktx.listenForPackageChanges
import moe.matsuri.nb4a.plugin.Plugins
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

object PackageCache {

    @Volatile
    lateinit var installedPackages: Map<String, PackageInfo>

    @Volatile
    lateinit var installedPluginPackages: Map<String, PackageInfo>

    @Volatile
    lateinit var installedApps: Map<String, ApplicationInfo>

    @Volatile
    lateinit var packageMap: Map<String, Int>

    @Volatile
    var uidMap: Map<Int, HashSet<String>> = emptyMap()

    private val uidLock = Any()
    private val fullLock = Any()
    private val receiverRegistered = AtomicBoolean(false)

    @Volatile
    private var uidMapLoaded = false

    @Volatile
    private var fullLoaded = false

    private fun ensureReceiverRegistered() {
        if (!receiverRegistered.compareAndSet(false, true)) return
        app.listenForPackageChanges(false) {
            if (fullLoaded) {
                reload()
            } else if (uidMapLoaded) {
                reloadUidMap()
            }
            labelMap.clear()
        }
    }

    // Legacy entry point kept for compatibility
    fun register() {
        awaitLoadSync()
    }

    /**
     * Lightweight UID <-> packageName index using [PackageManager.getInstalledApplications] with
     * flags=0 (no permissions, providers, or metadata Bundles). Used by `:bg` per-app routing
     * to avoid holding tens of MBs of PackageInfo/metaData objects in background service RAM.
     */
    @SuppressLint("InlinedApi")
    fun reloadUidMap() {
        synchronized(uidLock) {
            val installed = app.packageManager.getInstalledApplications(0)
            val newPkgMap = HashMap<String, Int>(installed.size)
            val newUidMap = HashMap<Int, HashSet<String>>(installed.size)
            for (info in installed) {
                newPkgMap[info.packageName] = info.uid
                newUidMap.getOrPut(info.uid) { HashSet() }.add(info.packageName)
            }
            packageMap = newPkgMap
            uidMap = newUidMap
            uidMapLoaded = true
        }
    }

    fun awaitUidMapSync() {
        if (uidMapLoaded) return
        ensureReceiverRegistered()
        if (!uidMapLoaded) {
            reloadUidMap()
        }
    }

    @SuppressLint("InlinedApi")
    fun reload() {
        synchronized(fullLock) {
            val rawPackageInfo = app.packageManager.getInstalledPackages(
                PackageManager.MATCH_UNINSTALLED_PACKAGES
                        or PackageManager.GET_PERMISSIONS
                        or PackageManager.GET_PROVIDERS
                        or PackageManager.GET_META_DATA
            )

            installedPackages = rawPackageInfo.filter {
                when (it.packageName) {
                    "android" -> true
                    else -> it.requestedPermissions?.contains(Manifest.permission.INTERNET) == true
                }
            }.associateBy { it.packageName }

            installedPluginPackages = rawPackageInfo.filter {
                Plugins.isExe(it)
            }.associateBy { it.packageName }

            val installed = app.packageManager.getInstalledApplications(PackageManager.GET_META_DATA)
            installedApps = installed.associateBy { it.packageName }
            val newPkgMap = HashMap<String, Int>(installed.size)
            val newUidMap = HashMap<Int, HashSet<String>>(installed.size)
            for (info in installed) {
                newPkgMap[info.packageName] = info.uid
                newUidMap.getOrPut(info.uid) { HashSet() }.add(info.packageName)
            }
            synchronized(uidLock) {
                packageMap = newPkgMap
                uidMap = newUidMap
                uidMapLoaded = true
            }
            fullLoaded = true
        }
    }

    operator fun get(uid: Int) = uidMap[uid]
    operator fun get(packageName: String) = if (uidMapLoaded) packageMap[packageName] else null

    fun awaitLoadSync() {
        if (fullLoaded) return
        ensureReceiverRegistered()
        if (!fullLoaded) {
            reload()
        }
    }

    private val labelMap = ConcurrentHashMap<String, String>()
    fun loadLabel(packageName: String): String {
        labelMap[packageName]?.let { return it }
        awaitLoadSync()
        val info = installedApps[packageName] ?: return packageName
        val label = info.loadLabel(app.packageManager).toString()
        labelMap[packageName] = label
        return label
    }

}
