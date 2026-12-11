package io.nekohasekai.sagernet.bg.proto

/**
 * Pure, thread-safe scheduling & IPC-suppression policy for [TrafficLooper].
 *
 * Energy invariants:
 * 1. Pause completely (0 wakeups/min, 0 JNI, 0 Notification/Binder IPC) when the screen
 *    is off or the device is in Doze AND no foreground UI activity is listening.
 * 2. When screen is on and traffic is idle (0 B/s), emit a single 0 B/s update to clear
 *    stale rates, suppress redundant NotificationManager.notify() / Binder speed broadcasts,
 *    and back off polling exponentially up to [maxIdleIntervalMs].
 * 3. On any traffic or foreground UI attachment, snap back to [baseIntervalMs] immediately.
 */
class TrafficPowerPolicy(
    private val baseIntervalMs: Long,
    initialScreenInteractive: Boolean = true,
    initialDozeMode: Boolean = false,
    initialForegroundUi: Boolean = false,
    private val maxIdleIntervalMs: Long = maxOf(baseIntervalMs, 5000L),
    private val minNotificationIntervalMs: Long = maxOf(baseIntervalMs, 2000L),
) {
    data class TickDecision(
        val postNotification: Boolean,
        val postSpeedToUi: Boolean,
        val nextDelayMs: Long,
    )

    private val lock = Any()
    private var screenInteractive: Boolean = initialScreenInteractive
    private var dozeMode: Boolean = initialDozeMode
    private var hasForegroundUi: Boolean = initialForegroundUi

    private var idleStreak: Int = 0
    private var zeroNotified: Boolean = false
    private var zeroUiBroadcast: Boolean = false
    private var msSinceLastNotification: Long = minNotificationIntervalMs

    fun shouldPause(): Boolean = synchronized(lock) {
        (!screenInteractive || dozeMode) && !hasForegroundUi
    }

    /**
     * Updates interactive screen state. Returns true if the looper should be signalled to wake/re-evaluate.
     */
    fun setScreenInteractive(interactive: Boolean): Boolean = synchronized(lock) {
        if (screenInteractive == interactive) return false
        screenInteractive = interactive
        if (interactive) {
            idleStreak = 0
            zeroNotified = false
            msSinceLastNotification = minNotificationIntervalMs
            return true
        }
        return false
    }

    /**
     * Updates Doze (device idle) state. Returns true if the looper should wake up.
     */
    fun setDozeMode(doze: Boolean): Boolean = synchronized(lock) {
        if (dozeMode == doze) return false
        dozeMode = doze
        if (!doze) {
            idleStreak = 0
            zeroNotified = false
            msSinceLastNotification = minNotificationIntervalMs
            return true
        }
        return false
    }

    /**
     * Updates foreground UI attachment state. Returns true if the looper should wake up immediately.
     */
    fun setForegroundUi(foreground: Boolean): Boolean = synchronized(lock) {
        if (hasForegroundUi == foreground) return false
        hasForegroundUi = foreground
        if (foreground) {
            idleStreak = 0
            zeroUiBroadcast = false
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
        idleStreak = 0
        zeroUiBroadcast = false
        true
    }

    fun evaluateTick(hasTraffic: Boolean, elapsedMs: Long = baseIntervalMs): TickDecision = synchronized(lock) {
        msSinceLastNotification += maxOf(0L, elapsedMs)
        if (hasTraffic) {
            val wasIdle = zeroNotified
            idleStreak = 0
            zeroNotified = false
            zeroUiBroadcast = false
            val postNotif = wasIdle || msSinceLastNotification >= minNotificationIntervalMs
            if (postNotif) {
                msSinceLastNotification = 0L
            }
            return TickDecision(
                postNotification = postNotif,
                postSpeedToUi = true,
                nextDelayMs = baseIntervalMs,
            )
        }

        val postNotif = !zeroNotified
        if (postNotif) {
            zeroNotified = true
            msSinceLastNotification = 0L
        }
        val postUi = !zeroUiBroadcast
        zeroUiBroadcast = true

        idleStreak++
        val shift = minOf(idleStreak - 1, 3)
        val backedOff = minOf(maxIdleIntervalMs, baseIntervalMs shl shift)
        return TickDecision(
            postNotification = postNotif,
            postSpeedToUi = postUi,
            nextDelayMs = maxOf(baseIntervalMs, backedOff),
        )
    }
}
