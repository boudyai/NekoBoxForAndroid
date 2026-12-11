package io.nekohasekai.sagernet.bg.proto

import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.ServiceNotification
import io.nekohasekai.sagernet.database.ProxyEntity
import io.nekohasekai.sagernet.ktx.Logs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import moe.matsuri.nb4a.utils.JavaUtil

class ProxyInstance(profile: ProxyEntity, var service: BaseService.Interface? = null) :
    BoxInstance(profile) {

    var notTmp = true

    var lastSelectorGroupId = -1L
    var displayProfileName = ServiceNotification.genTitle(profile)

    // for TrafficLooper
    @Volatile
    var looper: TrafficLooper? = null
    private var looperScope: CoroutineScope? = null

    override fun buildConfig() {
        super.buildConfig()
        lastSelectorGroupId = super.config.selectorGroupId
        //
        if (notTmp) Logs.d(config.config)
        if (notTmp && BuildConfig.DEBUG) Logs.d(JavaUtil.gson.toJson(config.trafficMap))
    }

    // only use this in temporary instance
    fun buildConfigTmp() {
        notTmp = false
        buildConfig()
    }

    override suspend fun init() {
        super.init()
        pluginConfigs.forEach { (_, plugin) ->
            val (_, content) = plugin
            Logs.d(content)
        }
    }

    override suspend fun loadConfig() {
        super.loadConfig()
    }

    override fun launch() {
        box.setAsMain()
        super.launch() // start box
        service?.let { svc ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            looperScope = scope
            val l = TrafficLooper(svc.data, scope)
            looper = l
            l.start()
        }
    }

    suspend fun closeAsync() {
        // Stop and join TrafficLooper BEFORE closing Go box to prevent use-after-close
        val l = looper
        looper = null
        val scope = looperScope
        looperScope = null
        try {
            l?.stop()
        } finally {
            scope?.cancel()
        }
        withContext(Dispatchers.IO) {
            super.close()
        }
    }

    override fun close() {
        val l = looper
        looper = null
        val scope = looperScope
        looperScope = null
        if (l != null) {
            runBlocking(Dispatchers.IO) {
                try {
                    l.stop()
                } finally {
                    scope?.cancel()
                }
            }
        } else {
            scope?.cancel()
        }
        super.close()
    }
}
