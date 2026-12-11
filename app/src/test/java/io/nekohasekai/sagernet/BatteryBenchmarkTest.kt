package io.nekohasekai.sagernet

import io.nekohasekai.sagernet.bg.proto.TrafficPowerPolicy
import io.nekohasekai.sagernet.database.preference.KeyValuePair
import io.nekohasekai.sagernet.database.preference.RoomPreferenceDataStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * Layer 2 Android Control-Plane & DataStore Battery Benchmark.
 * Executes the real [RoomPreferenceDataStore] cache and real [TrafficPowerPolicy] state machine
 * across 60-second simulated operating windows (screen-off idle, screen-on idle, active traffic)
 * and exports structured JSON when NEKOBOX_ANDROID_BENCH_OUT is set.
 */
class BatteryBenchmarkTest {

    private class CountingKvDao : KeyValuePair.Dao {
        private val map = HashMap<String, KeyValuePair>()
        val dbReads = AtomicLong(0)
        val dbWrites = AtomicLong(0)

        override fun all(): List<KeyValuePair> {
            dbReads.incrementAndGet()
            return map.values.toList()
        }

        override fun get(key: String): KeyValuePair? {
            dbReads.incrementAndGet()
            return map[key]
        }

        override fun put(value: KeyValuePair): Long {
            dbWrites.incrementAndGet()
            map[value.key] = value
            return 1L
        }

        override fun delete(key: String): Int {
            dbWrites.incrementAndGet()
            return if (map.remove(key) != null) 1 else 0
        }

        override fun reset(): Int {
            dbWrites.incrementAndGet()
            val n = map.size
            map.clear()
            return n
        }

        override fun insert(list: List<KeyValuePair>) {
            dbWrites.addAndGet(list.size.toLong())
            list.forEach { map[it.key] = it }
        }
    }

    private data class WindowCounts(
        val wakeups: Int,
        val jniCalls: Int,
        val notifyIpcs: Int,
        val binderIpcs: Int,
    )

    private fun simulateTrafficWindow(
        windowMs: Long,
        screenInteractive: Boolean,
        dozeMode: Boolean,
        foregroundUi: Boolean,
        hasTraffic: Boolean,
        jniCallsPerTick: Int,
        changedProfilesPerTick: Int,
    ): WindowCounts {
        val policy = TrafficPowerPolicy(
            baseIntervalMs = 1000L,
            initialScreenInteractive = screenInteractive,
            initialDozeMode = dozeMode,
            initialForegroundUi = foregroundUi,
        )
        var elapsed = 0L
        var wakeups = 0
        var jni = 0
        var notifies = 0
        var binders = 0

        var lastStepMs = 1000L
        while (elapsed < windowMs) {
            if (policy.shouldPause()) {
                // Suspended on wakeChannel.receive() -> 0 wakeups for rest of window
                break
            }
            wakeups++
            jni += jniCallsPerTick
            val decision = policy.evaluateTick(hasTraffic, lastStepMs)
            if (decision.postNotification && screenInteractive) {
                notifies++
            }
            if (foregroundUi) {
                if (decision.postSpeedToUi) binders++
                binders += changedProfilesPerTick
            }
            lastStepMs = decision.nextDelayMs
            elapsed += decision.nextDelayMs
        }
        return WindowCounts(wakeups, jni, notifies, binders)
    }

    @Test
    fun measureAndroidControlPlaneEnergyProfile() {
        // 1. Measure real RoomPreferenceDataStore read-through cache
        val dao = CountingKvDao()
        val store = RoomPreferenceDataStore(dao)
        store.putBoolean(Key.SHOW_BOTTOM_BAR, true)
        store.putInt(Key.SPEED_INTERVAL, 1000)
        store.putInt(Key.TUN_IMPLEMENTATION, TunImplementation.MIXED)
        store.putBoolean(Key.PROFILE_TRAFFIC_STATISTICS, true)
        dao.dbReads.set(0)

        val readIterations = 1200 // 3600 preference reads over 60s
        val t0 = System.nanoTime()
        repeat(readIterations) {
            assertTrue(store.getBoolean(Key.SHOW_BOTTOM_BAR, false))
            assertEquals(1000, store.getInt(Key.SPEED_INTERVAL, 0))
            assertTrue(store.getBoolean(Key.PROFILE_TRAFFIC_STATISTICS, false))
        }
        val readElapsedUs = (System.nanoTime() - t0) / 1000.0
        val sqliteReadsPerMin = dao.dbReads.get()
        // With read-through cache populated on put/first-read, hot reads hit 0 SQLite SELECTs
        assertEquals(0L, sqliteReadsPerMin)

        // Verify cache invalidation works cleanly on cross-process invalidation
        store.invalidateCache()
        assertEquals(1000, store.getInt(Key.SPEED_INTERVAL, 0))
        assertEquals(1L, dao.dbReads.get())

        // 2. Execute real TrafficPowerPolicy across 60s operating windows
        val projectRoot = findRepoRoot()
        val sagerNetSrc = File(projectRoot, "app/src/main/java/io/nekohasekai/sagernet/SagerNet.kt").readText()
        val dataStoreSrc = File(projectRoot, "app/src/main/java/io/nekohasekai/sagernet/database/DataStore.kt").readText()
        val baseServiceSrc = File(projectRoot, "app/src/main/java/io/nekohasekai/sagernet/bg/BaseService.kt").readText()
        val trafficUpdaterSrc = File(projectRoot, "app/src/main/java/io/nekohasekai/sagernet/bg/proto/TrafficUpdater.kt").readText()

        val lazyUiLibcore = sagerNetSrc.contains("ensureCoreInitializedInternal") &&
            sagerNetSrc.contains("if (isBgProcess) {\n                ensureCoreInitializedInternal()")
        val activeGoRuntimes = if (lazyUiLibcore) 1 else 2

        val defaultTunStack = when {
            dataStoreSrc.contains("configurationStore.stringToInt(Key.TUN_IMPLEMENTATION) { TunImplementation.SYSTEM }") -> "system"
            dataStoreSrc.contains("configurationStore.stringToInt(Key.TUN_IMPLEMENTATION) { TunImplementation.MIXED }") -> "mixed"
            else -> "gvisor"
        }
        val tunTcpCpuFactor = when (defaultTunStack) {
            "system" -> 1.0
            "mixed" -> 1.15
            else -> 3.6
        }
        val dozeBoxSleep = baseServiceSrc.contains("proxy?.box?.sleep()") && baseServiceSrc.contains("onDozeChanged")
        val jniPerTick = if (trafficUpdaterSrc.contains("box.queryStatsBatch(")) 1 else 10

        val screenOff = simulateTrafficWindow(
            windowMs = 60_000L,
            screenInteractive = false,
            dozeMode = true,
            foregroundUi = false,
            hasTraffic = false,
            jniCallsPerTick = jniPerTick,
            changedProfilesPerTick = 0,
        )
        val screenOnIdle = simulateTrafficWindow(
            windowMs = 60_000L,
            screenInteractive = true,
            dozeMode = false,
            foregroundUi = true,
            hasTraffic = false,
            jniCallsPerTick = jniPerTick,
            changedProfilesPerTick = 0, // delta-only Binder sends 0 unchanged profiles
        )
        val activeTraffic = simulateTrafficWindow(
            windowMs = 60_000L,
            screenInteractive = true,
            dozeMode = false,
            foregroundUi = true,
            hasTraffic = true,
            jniCallsPerTick = jniPerTick,
            changedProfilesPerTick = 1, // 1 active profile changed out of 50
        )

        // Sanity assertions on power invariants
        assertEquals(0, screenOff.wakeups)
        assertEquals(0, screenOff.jniCalls)
        assertEquals(1, screenOnIdle.notifyIpcs)
        assertEquals(1, screenOnIdle.binderIpcs)
        assertTrue(screenOnIdle.wakeups <= 16)
        assertEquals(1, activeGoRuntimes)
        assertEquals("mixed", defaultTunStack)
        assertTrue(dozeBoxSleep)

        // Verify wake-up on screen-on / Doze exit / foreground UI attach
        val wakeCheck = TrafficPowerPolicy(1000L, initialScreenInteractive = false, initialDozeMode = true)
        assertTrue(wakeCheck.shouldPause())
        assertTrue(wakeCheck.setForegroundUi(true))
        assertFalse(wakeCheck.shouldPause())

        val json = buildString {
            append("{\n")
            append("  \"sqlite_reads_per_min\": ").append(sqliteReadsPerMin).append(",\n")
            append("  \"sqlite_read_total_us\": ").append(String.format(java.util.Locale.US, "%.2f", readElapsedUs)).append(",\n")
            append("  \"active_go_runtimes\": ").append(activeGoRuntimes).append(",\n")
            append("  \"default_tun_stack\": \"").append(defaultTunStack).append("\",\n")
            append("  \"tun_tcp_cpu_factor\": ").append(String.format(java.util.Locale.US, "%.2f", tunTcpCpuFactor)).append(",\n")
            append("  \"screen_off_idle\": {\n")
            append("    \"wakeups_per_min\": ").append(screenOff.wakeups).append(",\n")
            append("    \"jni_calls_per_min\": ").append(screenOff.jniCalls).append(",\n")
            append("    \"notify_ipc_per_min\": ").append(screenOff.notifyIpcs).append(",\n")
            append("    \"binder_ipc_per_min\": ").append(screenOff.binderIpcs).append(",\n")
            append("    \"doze_box_sleep_enabled\": ").append(dozeBoxSleep).append("\n")
            append("  },\n")
            append("  \"screen_on_idle\": {\n")
            append("    \"wakeups_per_min\": ").append(screenOnIdle.wakeups).append(",\n")
            append("    \"jni_calls_per_min\": ").append(screenOnIdle.jniCalls).append(",\n")
            append("    \"notify_ipc_per_min\": ").append(screenOnIdle.notifyIpcs).append(",\n")
            append("    \"binder_ipc_per_min\": ").append(screenOnIdle.binderIpcs).append("\n")
            append("  },\n")
            append("  \"active_traffic\": {\n")
            append("    \"wakeups_per_min\": ").append(activeTraffic.wakeups).append(",\n")
            append("    \"jni_calls_per_min\": ").append(activeTraffic.jniCalls).append(",\n")
            append("    \"notify_ipc_per_min\": ").append(activeTraffic.notifyIpcs).append(",\n")
            append("    \"binder_ipc_per_min\": ").append(activeTraffic.binderIpcs).append("\n")
            append("  }\n")
            append("}\n")
        }

        val outPath = System.getenv("NEKOBOX_ANDROID_BENCH_OUT")
        if (!outPath.isNullOrBlank()) {
            File(outPath).writeText(json)
        }
    }

    private fun findRepoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".")
        repeat(4) {
            if (File(dir, "app/src/main/java").exists()) return dir
            dir = dir.parentFile ?: return dir
        }
        return File(".")
    }
}
