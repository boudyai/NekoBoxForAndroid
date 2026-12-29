package io.nekohasekai.sagernet.ui

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

object PingBadgeStyle {

    const val GOOD_THRESHOLD_MS = 150
    const val MEDIUM_THRESHOLD_MS = 400

    enum class PingTier {
        GOOD,
        MEDIUM,
        SLOW,
    }

    data class PingColors(
        val textColor: Int,
        val backgroundColor: Int,
    )

    // Light theme palette: every (text, background) pair and (text, #FFFFFF) exceeds WCAG AA (4.5:1)
    private val LIGHT_GOOD = PingColors(
        textColor = 0xFF1B5E20.toInt(),
        backgroundColor = 0xFFE8F5E9.toInt(),
    )
    private val LIGHT_MEDIUM = PingColors(
        textColor = 0xFF7C4700.toInt(),
        backgroundColor = 0xFFFFF8E1.toInt(),
    )
    private val LIGHT_SLOW = PingColors(
        textColor = 0xFFB71C1C.toInt(),
        backgroundColor = 0xFFFFEBEE.toInt(),
    )

    // Dark theme palette: every (text, background) pair and (text, #2B2B2B/#1E1E1E) exceeds WCAG AA (4.5:1)
    private val DARK_GOOD = PingColors(
        textColor = 0xFFA5D6A7.toInt(),
        backgroundColor = 0xFF12351A.toInt(),
    )
    private val DARK_MEDIUM = PingColors(
        textColor = 0xFFFFE082.toInt(),
        backgroundColor = 0xFF3B2900.toInt(),
    )
    private val DARK_SLOW = PingColors(
        textColor = 0xFFFFAB91.toInt(),
        backgroundColor = 0xFF421818.toInt(),
    )

    fun classify(pingMs: Int): PingTier = when {
        pingMs < GOOD_THRESHOLD_MS -> PingTier.GOOD
        pingMs <= MEDIUM_THRESHOLD_MS -> PingTier.MEDIUM
        else -> PingTier.SLOW
    }

    fun colorsFor(pingMs: Int, isNightMode: Boolean): PingColors =
        colorsForTier(classify(pingMs), isNightMode)

    fun colorsForTier(tier: PingTier, isNightMode: Boolean): PingColors = when (tier) {
        PingTier.GOOD -> if (isNightMode) DARK_GOOD else LIGHT_GOOD
        PingTier.MEDIUM -> if (isNightMode) DARK_MEDIUM else LIGHT_MEDIUM
        PingTier.SLOW -> if (isNightMode) DARK_SLOW else LIGHT_SLOW
    }

    fun relativeLuminance(argb: Int): Double {
        val r = linearizeChannel(((argb shr 16) and 0xFF) / 255.0)
        val g = linearizeChannel(((argb shr 8) and 0xFF) / 255.0)
        val b = linearizeChannel((argb and 0xFF) / 255.0)
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }

    fun contrastRatio(foregroundArgb: Int, backgroundArgb: Int): Double {
        val l1 = relativeLuminance(foregroundArgb)
        val l2 = relativeLuminance(backgroundArgb)
        val lighter = max(l1, l2)
        val darker = min(l1, l2)
        return (lighter + 0.05) / (darker + 0.05)
    }

    private fun linearizeChannel(channel: Double): Double {
        return if (channel <= 0.03928) {
            channel / 12.92
        } else {
            ((channel + 0.055) / 1.055).pow(2.4)
        }
    }
}
