package io.nekohasekai.sagernet

import io.nekohasekai.sagernet.fmt.http.HttpBean
import io.nekohasekai.sagernet.fmt.trojan.TrojanBean
import io.nekohasekai.sagernet.fmt.v2ray.VMessBean
import io.nekohasekai.sagernet.ui.BackupFragment
import io.nekohasekai.sagernet.ui.profile.StandardV2RaySettingsActivity
import moe.matsuri.nb4a.proxy.PreferenceBinding
import moe.matsuri.nb4a.proxy.Type
import moe.matsuri.nb4a.ui.ExtendedKeyboard
import moe.matsuri.nb4a.ui.SimpleMenuPreference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

class UiContrastRotationBackUnitTest {

    private fun contrastRatio(colorA: Int, colorB: Int): Double {
        val l1 = ExtendedKeyboard.relativeLuminance(colorA)
        val l2 = ExtendedKeyboard.relativeLuminance(colorB)
        val lighter = maxOf(l1, l2)
        val darker = minOf(l1, l2)
        return (lighter + 0.05) / (darker + 0.05)
    }

    @Test
    fun backupFileNameUsesIso8601AndIsLocaleIndependent() {
        val utc = TimeZone.getTimeZone("UTC")
        val cal = Calendar.getInstance(utc).apply {
            set(2026, Calendar.DECEMBER, 29, 18, 9, 5)
            set(Calendar.MILLISECOND, 0)
        }

        val previousLocale = Locale.getDefault()
        try {
            val locales = listOf(
                Locale.US,
                Locale.FRANCE,
                Locale.forLanguageTag("ru-RU"),
                Locale.forLanguageTag("ar-EG"),
            )
            for (locale in locales) {
                Locale.setDefault(locale)
                val name = BackupFragment.buildBackupFileName(cal.time, utc)
                assertEquals("nekobox_backup_2026-12-29_18-09-05.json", name)
                assertFalse("Filename must not contain '/'", name.contains('/'))
                assertFalse("Filename must not contain ':'", name.contains(':'))
                assertFalse("Filename must not contain spaces", name.contains(' '))
            }
        } finally {
            Locale.setDefault(previousLocale)
        }
    }

    @Test
    fun extendedKeyboardIncludesBracketsAndMaintainsContrastAcrossThemes() {
        assertTrue(ExtendedKeyboard.DEFAULT_JSON_KEYS.contains("["))
        assertTrue(ExtendedKeyboard.DEFAULT_JSON_KEYS.contains("]"))
        assertEquals(listOf("{", "}", "[", "]", ",", ":", "_", "\""), ExtendedKeyboard.DEFAULT_JSON_KEYS)

        val white = 0xFFFFFFFF.toInt()
        val black = 0xFF000000.toInt()
        val ngBlackPrimary = 0xFF2B2B2B.toInt()
        val indigoPrimary = 0xFF3F51B5.toInt()
        val purplePrimary = 0xFF9C27B0.toInt()
        val pinkPrimary = 0xFFE91E63.toInt()
        val bluePrimary = 0xFF2196F3.toInt()
        val yellowPrimary = 0xFFFFEB3B.toInt()
        val limePrimary = 0xFFCDDC39.toInt()
        val amberPrimary = 0xFFFFC107.toInt()

        // Theme.SagerNet.Black primary -> white text; white bg -> black text (never white-on-white)
        assertEquals(white, ExtendedKeyboard.contrastingForegroundColor(ngBlackPrimary))
        assertEquals(black, ExtendedKeyboard.contrastingForegroundColor(white))
        assertEquals(white, ExtendedKeyboard.contrastingForegroundColor(black))
        assertEquals(white, ExtendedKeyboard.contrastingForegroundColor(indigoPrimary))
        assertEquals(white, ExtendedKeyboard.contrastingForegroundColor(purplePrimary))
        assertEquals(black, ExtendedKeyboard.contrastingForegroundColor(yellowPrimary))
        assertEquals(black, ExtendedKeyboard.contrastingForegroundColor(limePrimary))
        assertEquals(black, ExtendedKeyboard.contrastingForegroundColor(amberPrimary))

        val sampleBackgrounds = listOf(
            white,
            black,
            ngBlackPrimary,
            indigoPrimary,
            purplePrimary,
            pinkPrimary,
            bluePrimary,
            yellowPrimary,
            limePrimary,
            amberPrimary,
        )
        for (bg in sampleBackgrounds) {
            val fg = ExtendedKeyboard.contrastingForegroundColor(bg)
            val ratio = contrastRatio(bg, fg)
            assertTrue("Contrast ratio $ratio too low for bg=${Integer.toHexString(bg)}", ratio >= 4.5)
        }
    }

    @Test
    fun simpleMenuSelectedBackgroundIsReadableInDarkAndBlackThemes() {
        val nightBase = 0xFF303030.toInt()
        val dayBase = 0xFFFAFAFA.toInt()
        val whiteText = 0xFFFFFFFF.toInt()
        val darkText = 0xFF212121.toInt()

        val themeSamples = listOf(
            // (accent, material100)
            0xFF9E9E9E.toInt() to 0xFF2B2B2B.toInt(), // Theme.SagerNet.Black
            0xFFFF4081.toInt() to 0xFFF8BBD0.toInt(), // Pink
            0xFF448AFF.toInt() to 0xFFBBDEFB.toInt(), // Blue
            0xFFFFFF00.toInt() to 0xFFFFF9C4.toInt(), // Yellow
            0xFF18FFFF.toInt() to 0xFFB2EBF2.toInt(), // Cyan
            0xFF69F0AE.toInt() to 0xFFC8E6C9.toInt(), // Green
        )

        for ((accent, material100) in themeSamples) {
            val nightSelected = SimpleMenuPreference.selectedItemBackgroundColor(
                baseBackground = nightBase,
                accentColor = accent,
                material100Color = material100,
                isNightMode = true,
            )
            assertNotEquals("Night selected bg must differ from base", nightBase, nightSelected)
            val nightRatio = contrastRatio(nightSelected, whiteText)
            assertTrue(
                "Night contrast $nightRatio too low for accent=${Integer.toHexString(accent)}",
                nightRatio >= 4.5
            )

            val daySelected = SimpleMenuPreference.selectedItemBackgroundColor(
                baseBackground = dayBase,
                accentColor = accent,
                material100Color = material100,
                isNightMode = false,
            )
            assertNotEquals("Day selected bg must differ from base", dayBase, daySelected)
            val dayRatio = contrastRatio(daySelected, darkText)
            assertTrue(
                "Day contrast $dayRatio too low for accent=${Integer.toHexString(accent)}",
                dayRatio >= 4.5
            )
        }

        // Day mode on colored theme preserves material100 pastel
        val pink100 = 0xFFF8BBD0.toInt()
        assertEquals(
            pink100,
            SimpleMenuPreference.selectedItemBackgroundColor(
                baseBackground = dayBase,
                accentColor = 0xFFFF4081.toInt(),
                material100Color = pink100,
                isNightMode = false,
            )
        )
    }

    @Test
    fun standardV2RayBeanBindingsRestoreTrojanPasswordMappingAcrossRotation() {
        // Fresh bindings (as created after Activity recreation on rotation)
        val uuidBinding = PreferenceBinding(Type.Text, "uuid")
        val passwordBinding = PreferenceBinding(Type.Text, "password")

        val trojan = TrojanBean()
        StandardV2RaySettingsActivity.applyBeanBindings(trojan, uuidBinding, passwordBinding)

        assertEquals("uuid", uuidBinding.cacheName)
        assertEquals("password", uuidBinding.fieldName)
        assertTrue(passwordBinding.disable)
        // Verify reflection target exists on TrojanBean
        assertEquals("password", trojan.javaClass.getField(uuidBinding.fieldName).name)

        // Switching/re-applying for non-Trojan beans restores standard uuid/password bindings
        val vmess = VMessBean()
        StandardV2RaySettingsActivity.applyBeanBindings(vmess, uuidBinding, passwordBinding)
        assertEquals("uuid", uuidBinding.fieldName)
        assertFalse(passwordBinding.disable)

        val http = HttpBean()
        StandardV2RaySettingsActivity.applyBeanBindings(http, uuidBinding, passwordBinding)
        assertEquals("uuid", uuidBinding.fieldName)
        assertFalse(passwordBinding.disable)
    }
}
