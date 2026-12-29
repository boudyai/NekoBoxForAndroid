package io.nekohasekai.sagernet.bg.proto

import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.aidl.SpeedDisplayData
import io.nekohasekai.sagernet.aidl.TrafficData
import io.nekohasekai.sagernet.bg.BaseService
import io.nekohasekai.sagernet.bg.SagerConnection
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.ProfileManager
import io.nekohasekai.sagernet.fmt.TAG_BYPASS
import io.nekohasekai.sagernet.fmt.TAG_PROXY
import io.nekohasekai.sagernet.ktx.Logs
import io.nekohasekai.sagernet.ktx.runOnDefaultDispatcher
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

class TrafficLooper(
    val data: BaseService.Data,
    private val sc: CoroutineScope,
) {

    private var job: Job? = null
    private val idMap = ConcurrentHashMap<Long, TrafficUpdater.TrafficLooperData>() // id to 1 data
    private val tagMap = ConcurrentHashMap<String, TrafficUpdater.TrafficLooperData>() // tag to 1 data
    private val wakeChannel = Channel<Unit>(Channel.CONFLATED)
    private val uiAttachEpoch = AtomicLong(0L)
    private val boxPowerLock = Any()
    private val baseDelayMs: Long = DataStore.speedInterval.toLong()
    private val showNotificationSpeed: Boolean = baseDelayMs > 0L

    // Initialized eagerly at construction so screen/Doze/UI callbacks arriving before loop() starts are never dropped.
    private val powerPolicy = TrafficPowerPolicy(
        baseIntervalMs = baseDelayMs.coerceAtLeast(1000L),
        initialScreenInteractive = SagerNet.power.isInteractive,
        initialDozeMode = SagerNet.power.isDeviceIdleMode,
        initialForegroundUi = data.binder.callbackIdMap.containsValue(
            SagerConnection.CONNECTION_ID_MAIN_ACTIVITY_FOREGROUND
        ),
        showNotificationSpeed = showNotificationSpeed,
    )

    private fun syncBoxSleepStateLocked() {
        val box = data.proxy?.takeIf { it.isInitialized() }?.box ?: return
        if (powerPolicy.isBoxSleeping()) {
            runCatching { box.sleep() }
        } else {
            runCatching { box.wake() }
        }
    }

    fun onScreenInteractiveChanged(interactive: Boolean) {
        val signal = powerPolicy.setScreenInteractive(interactive)
        if (interactive) {
            synchronized(boxPowerLock) { syncBoxSleepStateLocked() }
        }
        if (signal) {
            wakeChannel.trySend(Unit)
        }
    }

    fun onDozeChanged(doze: Boolean) {
        val signal = powerPolicy.setDozeMode(doze)
        synchronized(boxPowerLock) { syncBoxSleepStateLocked() }
        if (signal) {
            wakeChannel.trySend(Unit)
        }
    }

    fun onUiForegroundChanged(foreground: Boolean) {
        val signal = powerPolicy.setForegroundUi(foreground)
        if (foreground) {
            synchronized(boxPowerLock) { syncBoxSleepStateLocked() }
        }
        if (signal) {
            if (foreground) uiAttachEpoch.incrementAndGet()
            wakeChannel.trySend(Unit)
        }
    }

    fun onForegroundUiAttached() {
        uiAttachEpoch.incrementAndGet()
        val signal = powerPolicy.onForegroundUiAttached()
        synchronized(boxPowerLock) { syncBoxSleepStateLocked() }
        if (signal) {
            wakeChannel.trySend(Unit)
        }
    }

    suspend fun stop() {
        job?.cancelAndJoin()
        job = null
        // finally traffic post
        if (!DataStore.profileTrafficStatistics) return
        val traffic = mutableMapOf<Long, TrafficData>()
        withContext(Dispatchers.IO) {
            data.proxy?.config?.trafficMap?.forEach { (_, ents) ->
                for (ent in ents) {
                    val item = idMap[ent.id] ?: continue
                    ent.rx = item.rx
                    ent.tx = item.tx
                    ProfileManager.updateProfile(ent) // update DB
                    traffic[ent.id] = TrafficData(
                        id = ent.id,
                        rx = ent.rx,
                        tx = ent.tx,
                    )
                }
            }
        }
        data.binder.broadcast { b ->
            for (t in traffic) {
                b.cbTrafficUpdate(t.value)
            }
        }
        Logs.d("finally traffic post done")
    }

    fun start() {
        job = sc.launch { loop() }
    }

    var selectorNowId = -114514L
    var selectorNowFakeTag = ""

    fun selectMain(id: Long) {
        Logs.d("select traffic count $TAG_PROXY to $id, old id is $selectorNowId")
        val oldData = idMap[selectorNowId]
        val newData = idMap[id] ?: return
        oldData?.apply {
            tag = selectorNowFakeTag
            ignore = true
            // post traffic when switch
            if (DataStore.profileTrafficStatistics) {
                data.proxy?.config?.trafficMap?.get(tag)?.firstOrNull()?.let {
                    it.rx = rx
                    it.tx = tx
                    runOnDefaultDispatcher {
                        ProfileManager.updateProfile(it) // update DB
                    }
                }
            }
        }
        selectorNowFakeTag = newData.tag
        selectorNowId = id
        newData.apply {
            tag = TAG_PROXY
            ignore = false
        }
    }

    private suspend fun loop() {
        val delayMs = baseDelayMs.coerceAtLeast(1000L)
        val showDirectSpeed = DataStore.showDirectSpeed
        val profileTrafficStatistics = DataStore.profileTrafficStatistics

        val policy = powerPolicy

        var trafficUpdater: TrafficUpdater? = null
        var proxy: ProxyInstance?

        // for display
        val itemBypass = TrafficUpdater.TrafficLooperData(tag = TAG_BYPASS)
        val lastSentRx = HashMap<Long, Long>()
        val lastSentTx = HashMap<Long, Long>()
        var seenUiAttachEpoch = uiAttachEpoch.get()
        var lastSleepMs = delayMs

        while (currentCoroutineContext().isActive) {
            // Completely suspend polling while in Doze, screen-off sleep, or background with speed off.
            if (trafficUpdater != null && policy.shouldPause()) {
                // Drain any stale wake signal before suspending cleanly until state changes.
                while (wakeChannel.tryReceive().isSuccess) {
                    if (!policy.shouldPause()) break
                }
                if (policy.shouldPause()) {
                    wakeChannel.receive()
                    if (!currentCoroutineContext().isActive) return
                    if (!policy.shouldPause()) {
                        trafficUpdater.drainAndResetTimestamps()
                        lastSleepMs = delayMs
                    }
                    continue
                }
            }

            proxy = data.proxy
            if (proxy == null) {
                delay(delayMs)
                continue
            }

            if (trafficUpdater == null) {
                if (!proxy.isInitialized()) {
                    delay(delayMs)
                    continue
                }
                idMap.clear()
                tagMap.clear()
                idMap[-1] = itemBypass
                //
                val tags = hashSetOf(TAG_PROXY, TAG_BYPASS)
                proxy.config.trafficMap.forEach { (tag, ents) ->
                    tags.add(tag)
                    for (ent in ents) {
                        val item = TrafficUpdater.TrafficLooperData(
                            tag = tag,
                            rx = ent.rx,
                            tx = ent.tx,
                            rxBase = ent.rx,
                            txBase = ent.tx,
                            ignore = proxy.config.selectorGroupId >= 0L,
                        )
                        idMap[ent.id] = item
                        tagMap[tag] = item
                        Logs.d("traffic count $tag to ${ent.id}")
                    }
                }
                if (proxy.config.selectorGroupId >= 0L) {
                    selectMain(proxy.config.mainEntId)
                }
                //
                trafficUpdater = TrafficUpdater(
                    box = proxy.box, items = idMap.values.toList()
                )
                proxy.box.setV2rayStats(tags.joinToString("\n"))
                // Re-evaluate pause/sleep immediately after initializing counters (e.g. speedInterval == 0)
                if (policy.shouldPause()) continue
            }

            // On transition to screen-off (without waiting 30-60 min for Doze), drain pre-screen-off
            // bytes and wait one quiet window before deciding whether to enter core sleep.
            val graceMs = policy.consumeScreenOffGraceDelayMs()
            if (graceMs > 0L) {
                trafficUpdater.drainAndResetTimestamps()
                while (wakeChannel.tryReceive().isSuccess) {
                    if (!policy.isScreenOffAwaitingSleep()) break
                }
                if (!policy.isScreenOffAwaitingSleep()) {
                    continue
                }
                var remainingMs = graceMs
                var stateChanged = false
                while (remainingMs > 0L && currentCoroutineContext().isActive) {
                    val waitStart = System.nanoTime() / 1_000_000L
                    val woke = withTimeoutOrNull(remainingMs) {
                        wakeChannel.receive()
                        true
                    } ?: false
                    val waited = (System.nanoTime() / 1_000_000L - waitStart).coerceAtLeast(0L)
                    remainingMs -= waited
                    if (woke) {
                        if (!policy.isScreenOffAwaitingSleep()) {
                            stateChanged = true
                            break
                        }
                    } else {
                        break
                    }
                }
                if (!currentCoroutineContext().isActive) return
                if (stateChanged || !policy.isScreenOffAwaitingSleep()) {
                    continue
                }
                lastSleepMs = graceMs
            }

            val hasTraffic = trafficUpdater.updateAllBatch()
            if (!currentCoroutineContext().isActive) return

            val decision = policy.evaluateTick(hasTraffic, lastSleepMs)

            if (decision.enterBoxSleep) {
                synchronized(boxPowerLock) {
                    if (policy.isBoxSleeping()) {
                        runCatching { proxy.box.sleep() }
                    }
                }
                continue
            }

            // add all non-bypass to "main"
            var mainTxRate = 0L
            var mainRxRate = 0L
            var mainTx = 0L
            var mainRx = 0L
            tagMap.forEach { (_, it) ->
                if (!it.ignore) {
                    mainTxRate += it.txRate
                    mainRxRate += it.rxRate
                }
                mainTx += it.tx - it.txBase
                mainRx += it.rx - it.rxBase
            }

            // speed
            val speed = SpeedDisplayData(
                mainTxRate,
                mainRxRate,
                if (showDirectSpeed) itemBypass.txRate else 0L,
                if (showDirectSpeed) itemBypass.rxRate else 0L,
                mainTx,
                mainRx
            )

            // broadcast (MainActivity) - skip redundant zero-delta broadcasts and send changed profiles only
            val currentUiEpoch = uiAttachEpoch.get()
            if (currentUiEpoch != seenUiAttachEpoch) {
                seenUiAttachEpoch = currentUiEpoch
                lastSentRx.clear()
                lastSentTx.clear()
            }
            val hasForegroundUi = data.state == BaseService.State.Connected &&
                data.binder.callbackIdMap.containsValue(SagerConnection.CONNECTION_ID_MAIN_ACTIVITY_FOREGROUND)
            if (hasForegroundUi) {
                val changedTraffic = if (profileTrafficStatistics) {
                    buildList {
                        idMap.forEach { (id, item) ->
                            if (lastSentRx[id] != item.rx || lastSentTx[id] != item.tx) {
                                lastSentRx[id] = item.rx
                                lastSentTx[id] = item.tx
                                add(TrafficData(id = id, rx = item.rx, tx = item.tx))
                            }
                        }
                    }
                } else {
                    emptyList()
                }
                if (decision.postSpeedToUi || changedTraffic.isNotEmpty()) {
                    data.binder.broadcast { b ->
                        if (data.binder.callbackIdMap[b.asBinder()] == SagerConnection.CONNECTION_ID_MAIN_ACTIVITY_FOREGROUND) {
                            if (decision.postSpeedToUi) {
                                b.cbSpeedUpdate(speed)
                            }
                            for (td in changedTraffic) {
                                b.cbTrafficUpdate(td)
                            }
                        }
                    }
                }
            }

            // ServiceNotification - suppress redundant 0 B/s NotificationManager.notify() IPCs
            if (decision.postNotification) {
                data.notification?.apply {
                    if (listenPostSpeed) postNotificationSpeedUpdate(speed)
                }
            }

            // Interruptible sleep so screen-on / screen-off / foreground-attach wakes up immediately
            if (decision.nextDelayMs > 0L) {
                val sleepStart = System.nanoTime() / 1_000_000L
                withTimeoutOrNull(decision.nextDelayMs) {
                    wakeChannel.receive()
                }
                lastSleepMs = (System.nanoTime() / 1_000_000L - sleepStart).coerceAtLeast(0L)
            } else {
                lastSleepMs = 0L
            }
        }
    }
}
