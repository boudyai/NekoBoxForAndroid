package io.nekohasekai.sagernet

import io.nekohasekai.sagernet.bg.proto.TrafficPowerPolicy
import moe.matsuri.nb4a.SingBoxOptions
import moe.matsuri.nb4a.proxy.anytls.AnyTLSBean
import moe.matsuri.nb4a.proxy.anytls.buildSingBoxOutboundAnyTLSBean
import moe.matsuri.nb4a.utils.JavaUtil.gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerOptimizationUnitTest {

    @Test
    fun screenOffWithoutDozeEntersCoreSleepOnlyWhenQuiet() {
        val policy = TrafficPowerPolicy(
            baseIntervalMs = 1000L,
            initialScreenInteractive = true,
            initialDozeMode = false,
            initialForegroundUi = false,
        )
        assertFalse(policy.shouldPause())
        assertFalse(policy.isBoxSleeping())

        // Turn screen off: must signal looper and arm 15s grace window
        assertTrue(policy.setScreenInteractive(false))
        assertFalse(policy.shouldPause())
        assertTrue(policy.isScreenOffAwaitingSleep())
        assertEquals(15_000L, policy.consumeScreenOffGraceDelayMs())
        // Consumed once
        assertEquals(0L, policy.consumeScreenOffGraceDelayMs())

        // Quiet window with 0 bytes -> enter core sleep and pause completely
        val sleepDecision = policy.evaluateTick(hasTraffic = false, elapsedMs = 15_000L)
        assertTrue(sleepDecision.enterBoxSleep)
        assertFalse(sleepDecision.postNotification)
        assertFalse(sleepDecision.postSpeedToUi)
        assertTrue(policy.isBoxSleeping())
        assertTrue(policy.shouldPause())

        // Turning screen back on wakes immediately
        assertTrue(policy.setScreenInteractive(true))
        assertFalse(policy.isBoxSleeping())
        assertFalse(policy.shouldPause())
    }

    @Test
    fun screenOffDoesNotSleepDuringActiveBackgroundStreaming() {
        val policy = TrafficPowerPolicy(
            baseIntervalMs = 1000L,
            initialScreenInteractive = false,
            initialDozeMode = false,
            initialForegroundUi = false,
        )
        assertEquals(15_000L, policy.consumeScreenOffGraceDelayMs())

        // Background music/download active -> MUST NOT sleep, backs off check to 30s -> 60s
        val d1 = policy.evaluateTick(hasTraffic = true, elapsedMs = 15_000L)
        assertFalse(d1.enterBoxSleep)
        assertFalse(policy.isBoxSleeping())
        assertFalse(policy.shouldPause())
        assertEquals(30_000L, d1.nextDelayMs)

        val d2 = policy.evaluateTick(hasTraffic = true, elapsedMs = 30_000L)
        assertFalse(d2.enterBoxSleep)
        assertEquals(60_000L, d2.nextDelayMs)

        // Once transfer stops and a quiet window passes -> enters sleep cleanly
        val d3 = policy.evaluateTick(hasTraffic = false, elapsedMs = 60_000L)
        assertTrue(d3.enterBoxSleep)
        assertTrue(policy.isBoxSleeping())
        assertTrue(policy.shouldPause())
    }

    @Test
    fun backgroundScreenOnWithSpeedDisabledSuspendsCompletely() {
        val policy = TrafficPowerPolicy(
            baseIntervalMs = 1000L,
            initialScreenInteractive = true,
            initialDozeMode = false,
            initialForegroundUi = false,
            showNotificationSpeed = false,
        )
        assertTrue(policy.shouldPause())

        // Screen off still wakes once to run the 15s quiet check and sleep core
        assertTrue(policy.setScreenInteractive(false))
        assertFalse(policy.shouldPause())
        assertEquals(15_000L, policy.consumeScreenOffGraceDelayMs())
        val d = policy.evaluateTick(hasTraffic = false, elapsedMs = 15_000L)
        assertTrue(d.enterBoxSleep)
        assertTrue(policy.shouldPause())
    }

    @Test
    fun backgroundScreenOnActivePollsAtCoalescedNotificationCadence() {
        val policy = TrafficPowerPolicy(
            baseIntervalMs = 1000L,
            initialScreenInteractive = true,
            initialDozeMode = false,
            initialForegroundUi = false,
            showNotificationSpeed = true,
        )
        val d1 = policy.evaluateTick(hasTraffic = true, elapsedMs = 1000L)
        assertTrue(d1.postNotification)
        assertFalse(d1.postSpeedToUi)
        assertEquals(3000L, d1.nextDelayMs)

        // Attaching foreground UI snaps back to 1000ms for smooth UI speed display
        assertTrue(policy.onForegroundUiAttached())
        val d2 = policy.evaluateTick(hasTraffic = true, elapsedMs = 1000L)
        assertTrue(d2.postSpeedToUi)
        assertEquals(1000L, d2.nextDelayMs)
    }

    @Test
    fun midTickScreenOffDoesNotBypassGraceWindow() {
        val policy = TrafficPowerPolicy(
            baseIntervalMs = 1000L,
            initialScreenInteractive = true,
            initialDozeMode = false,
            initialForegroundUi = false,
        )
        // Screen turns off after consumeScreenOffGraceDelayMs() already returned 0L on an active tick
        assertTrue(policy.setScreenInteractive(false))
        // evaluateTick with hasTraffic=false MUST NOT sleep immediately before grace window elapses
        val deferred = policy.evaluateTick(hasTraffic = false, elapsedMs = 1000L)
        assertFalse(deferred.enterBoxSleep)
        assertEquals(0L, deferred.nextDelayMs)
        assertFalse(policy.isBoxSleeping())
        // Next iteration consumes the full 15s grace window
        assertEquals(15_000L, policy.consumeScreenOffGraceDelayMs())
        val sleepDecision = policy.evaluateTick(hasTraffic = false, elapsedMs = 15_000L)
        assertTrue(sleepDecision.enterBoxSleep)
        assertTrue(policy.isBoxSleeping())
    }

    @Test
    fun dozeEngagingDuringScreenOffGraceCancelsGraceAndPausesImmediately() {
        val policy = TrafficPowerPolicy(
            baseIntervalMs = 1000L,
            initialScreenInteractive = false,
            initialDozeMode = false,
            initialForegroundUi = false,
        )
        assertFalse(policy.shouldPause())
        assertTrue(policy.setDozeMode(true))
        assertTrue(policy.isBoxSleeping())
        assertTrue(policy.shouldPause())
        assertEquals(0L, policy.consumeScreenOffGraceDelayMs())
    }

    @Test
    fun anyTlsIdleSessionTimersReduceWakeupsTo60s() {
        val bean = AnyTLSBean().apply {
            initializeDefaultValues()
            serverAddress = "example.com"
            serverPort = 443
            password = "secret"
            sni = "example.com"
        }
        val opt = buildSingBoxOutboundAnyTLSBean(bean)
        assertEquals("60s", opt.idle_session_check_interval)
        assertEquals("60s", opt.idle_session_timeout)
    }

    @Test
    fun cacheFileStoreDnsSerializesToValidSingBoxJson() {
        val cf = SingBoxOptions.CacheFile().apply {
            enabled = true
            path = "cache-vpn.db"
            store_dns = true
            store_fakeip = true
        }
        val map = cf.asMap()
        assertEquals(true, map["enabled"])
        assertEquals("cache-vpn.db", map["path"])
        assertEquals(true, map["store_dns"])
        assertEquals(true, map["store_fakeip"])
        val json = gson.toJson(map)
        assertTrue(json.contains("\"store_dns\""))
        assertTrue(json.contains("\"cache-vpn.db\""))
    }
}
