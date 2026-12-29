package io.nekohasekai.sagernet.bg.proto

/**
 * Pure, thread-safe scheduling, screen-off early-sleep, and IPC-suppression policy for [TrafficLooper].
 *
 * Energy invariants:
 * 1. Suspend completely (0 wakeups/min, 0 JNI, 0 Notification/Binder IPC) when:
 *    - Device is in Doze and no foreground UI is attached; OR
 *    - Screen is off, no foreground UI is attached, and the core has entered sleep; OR
 *    - Notification speed display is disabled (`!showNotificationSpeed`) while screen is on.
 * 2. On screen-off without waiting 30-60 min for Android Doze, run a single quiet-window check
 *    after [screenOffSleepGraceMs]: if 0 bytes flowed, enter core sleep (`box.sleep()`) and suspend;
 *    if background traffic is active (streaming/downloads), keep the core awake and re-check with
 *    exponential backoff up to [screenOffActiveCheckMaxMs] until traffic stops.
 * 3. When screen is on and UI is in background (`!hasForegroundUi`), poll active traffic at the
 *    coalesced notification cadence ([minNotificationIntervalMs]) instead of 1 Hz, and back off
 *    idle polling up to [maxBackgroundIdleIntervalMs].
 * 4. On screen-on, Doze exit, or foreground UI attach, wake immediately and snap back to [baseIntervalMs].
 */
class TrafficPowerPolicy(
    private val baseIntervalMs: Long,
    initialScreenInteractive: Boolean = true,
    initialDozeMode: Boolean = false,
    initialForegroundUi: Boolean = false,
    private val showNotificationSpeed: Boolean = true,
    private val maxIdleIntervalMs: Long = maxOf(baseIntervalMs, 10_000L),
    private val maxBackgroundIdleIntervalMs: Long = maxOf(baseIntervalMs, 15_000L),
    private val minNotificationIntervalMs: Long = maxOf(baseIntervalMs, 3_000L),
    private val screenOffSleepGraceMs: Long = 15_000L,
    private val screenOffActiveCheckMaxMs: Long = 60_000L,
) {
    data class TickDecision(
        val postNotification: Boolean,
        val postSpeedToUi: Boolean,
        val nextDelayMs: Long,
        val enterBoxSleep: Boolean = false,
    )

    private val lock = Any()
    private var screenInteractive: Boolean = initialScreenInteractive
    private var dozeMode: Boolean = initialDozeMode
    private var hasForegroundUi: Boolean = initialForegroundUi

    private var boxSleeping: Boolean = initialDozeMode && !initialForegroundUi
    private var screenOffGracePending: Boolean =
        !initialScreenInteractive && !initialDozeMode && !initialForegroundUi
    private var screenOffActiveBackoffShift: Int = 0

    private var idleStreak: Int = 0
    private var zeroNotified: Boolean = false
    private var zeroUiBroadcast: Boolean = false
    private var msSinceLastNotification: Long = minNotificationIntervalMs

    fun shouldPause(): Boolean = synchronized(lock) {
        if (dozeMode && !hasForegroundUi) return true
        if (!screenInteractive && !hasForegroundUi) return boxSleeping
        if (!showNotificationSpeed) return true
        false
    }

    fun isBoxSleeping(): Boolean = synchronized(lock) { boxSleeping }

    fun isScreenOffAwaitingSleep(): Boolean = synchronized(lock) {
        !screenInteractive && !dozeMode && !hasForegroundUi && !boxSleeping
    }

    fun markBoxSleeping(sleeping: Boolean) = synchronized(lock) {
        boxSleeping = sleeping
        if (sleeping) {
            screenOffGracePending = false
        }
    }

    /**
     * Returns the quiet-window wait duration when transitioning into screen-off idle,
     * consuming the pending flag so only the initial transition performs the pre-sample wait.
     */
    fun consumeScreenOffGraceDelayMs(): Long = synchronized(lock) {
        if (!screenInteractive && !dozeMode && !hasForegroundUi && !boxSleeping && screenOffGracePending) {
            screenOffGracePending = false
            screenOffSleepGraceMs
        } else {
            0L
        }
    }

    /**
     * Updates interactive screen state. Returns true if the looper should be signalled to wake/re-evaluate.
     */
    fun setScreenInteractive(interactive: Boolean): Boolean = synchronized(lock) {
        if (screenInteractive == interactive) return false
        screenInteractive = interactive
        if (interactive) {
            boxSleeping = false
            screenOffGracePending = false
            screenOffActiveBackoffShift = 0
            idleStreak = 0
            zeroNotified = false
            msSinceLastNotification = minNotificationIntervalMs
            return true
        }
        // Screen turned off: if not in Doze and no foreground UI, wake looper so it exits
        // any foreground delay and enters the screen-off quiet-window sleep check cleanly.
        if (!dozeMode && !hasForegroundUi && !boxSleeping) {
            screenOffGracePending = true
            screenOffActiveBackoffShift = 0
            return true
        }
        return false
    }

    /**
     * Updates Doze (device idle) state. Returns true if the looper should wake/re-evaluate.
     */
    fun setDozeMode(doze: Boolean): Boolean = synchronized(lock) {
        if (dozeMode == doze) return false
        dozeMode = doze
        if (doze) {
            if (!hasForegroundUi) {
                boxSleeping = true
                screenOffGracePending = false
                return true
            }
            return false
        }
        boxSleeping = false
        screenOffActiveBackoffShift = 0
        if (!screenInteractive && !hasForegroundUi) {
            screenOffGracePending = true
        }
        idleStreak = 0
        zeroNotified = false
        msSinceLastNotification = minNotificationIntervalMs
        return true
    }

    /**
     * Updates foreground UI attachment state. Returns true if the looper should wake/re-evaluate.
     */
    fun setForegroundUi(foreground: Boolean): Boolean = synchronized(lock) {
        if (hasForegroundUi == foreground) return false
        hasForegroundUi = foreground
        if (foreground) {
            boxSleeping = false
            screenOffGracePending = false
            screenOffActiveBackoffShift = 0
            idleStreak = 0
            zeroUiBroadcast = false
            return true
        }
        if (!screenInteractive && !dozeMode && !boxSleeping) {
            screenOffGracePending = true
            screenOffActiveBackoffShift = 0
            return true
        }
        return false
    }

    /**
     * Called whenever a foreground Activity registers (including Activity recreation while
     * the previous instance is still bound) so fresh speed + traffic snapshots are pushed.
     */
    fun onForegroundUiAttached(): Boolean = synchronized(lock) {
        hasForegroundUi = true
        boxSleeping = false
        screenOffGracePending = false
        screenOffActiveBackoffShift = 0
        idleStreak = 0
        zeroUiBroadcast = false
        true
    }

    fun evaluateTick(hasTraffic: Boolean, elapsedMs: Long = baseIntervalMs): TickDecision = synchronized(lock) {
        // Screen-off quiet-window check (non-Doze, no foreground UI):
        // Sleep core only when 0 bytes flowed during the window; never interrupt active background transfers.
        if (!screenInteractive && !hasForegroundUi) {
            if (screenOffGracePending) {
                // Screen turned off mid-tick before the grace window ran; defer to next iteration's grace wait.
                return TickDecision(
                    postNotification = false,
                    postSpeedToUi = false,
                    nextDelayMs = 0L,
                    enterBoxSleep = false,
                )
            }
            if (!hasTraffic) {
                boxSleeping = true
                screenOffGracePending = false
                screenOffActiveBackoffShift = 0
                return TickDecision(
                    postNotification = false,
                    postSpeedToUi = false,
                    nextDelayMs = 0L,
                    enterBoxSleep = true,
                )
            }
            val nextCheck = minOf(
                screenOffActiveCheckMaxMs,
                (screenOffSleepGraceMs * 2L) shl minOf(screenOffActiveBackoffShift, 1),
            )
            screenOffActiveBackoffShift++
            return TickDecision(
                postNotification = false,
                postSpeedToUi = false,
                nextDelayMs = nextCheck,
                enterBoxSleep = false,
            )
        }

        msSinceLastNotification += maxOf(0L, elapsedMs)
        if (hasTraffic) {
            val wasIdle = zeroNotified
            idleStreak = 0
            zeroNotified = false
            zeroUiBroadcast = false
            val postNotif = showNotificationSpeed && (wasIdle || msSinceLastNotification >= minNotificationIntervalMs)
            if (postNotif) {
                msSinceLastNotification = 0L
            }
            // When UI is in background, poll at the coalesced notification cadence rather than 1 Hz.
            val nextDelay = if (hasForegroundUi) baseIntervalMs else minNotificationIntervalMs
            return TickDecision(
                postNotification = postNotif,
                postSpeedToUi = hasForegroundUi,
                nextDelayMs = nextDelay,
                enterBoxSleep = false,
            )
        }

        val postNotif = showNotificationSpeed && !zeroNotified
        if (postNotif) {
            zeroNotified = true
            msSinceLastNotification = 0L
        }
        val postUi = hasForegroundUi && !zeroUiBroadcast
        if (hasForegroundUi) {
            zeroUiBroadcast = true
        }

        idleStreak++
        val shift = minOf(idleStreak - 1, 4)
        val idleCap = if (hasForegroundUi) maxIdleIntervalMs else maxBackgroundIdleIntervalMs
        val backedOff = minOf(idleCap, baseIntervalMs shl shift)
        return TickDecision(
            postNotification = postNotif,
            postSpeedToUi = postUi,
            nextDelayMs = maxOf(baseIntervalMs, backedOff),
            enterBoxSleep = false,
        )
    }
}
