package com.snowyghost.ovenlight

import androidx.compose.ui.graphics.Color
import kotlin.math.pow
import org.junit.Assert.assertTrue
import org.junit.Test

/** A form's footers and warnings, its section headers and its empty states' descriptions read at 4.5:1 on the warm paper in light mode. */
class FooterContrastTests {
    private fun luminance(color: Color): Double {
        fun linear(c: Float) = c.toDouble().let { if (it <= 0.03928) it / 12.92 else ((it + 0.055) / 1.055).pow(2.4) }
        return 0.2126 * linear(color.red) + 0.7152 * linear(color.green) + 0.0722 * linear(color.blue)
    }

    private fun contrast(a: Color, b: Color): Double {
        val (hi, lo) = luminance(a).let { x -> luminance(b).let { y -> maxOf(x, y) to minOf(x, y) } }
        return (hi + 0.05) / (lo + 0.05)
    }

    @Test
    fun testFootersAndWarningsReadAtFourPointFiveToOneInLightMode() {
        val scheme = ovenColorScheme(dark = false, highContrast = false)
        val oven = ovenColors(dark = false, highContrast = false)
        // Where they sit: the grouped screen's paper, a row, and the plain surface.
        val behind = mapOf("paper" to oven.groupedBackground, "row" to oven.groupedRow, "surface" to scheme.surface)
        // A section's footer, and the supporting text of a field that isn't in error, are onSurfaceVariant. A field warning is the error color, and the invite's private-server warning is tertiary.
        val text = mapOf("footer" to scheme.onSurfaceVariant, "field warning" to scheme.error, "private-server warning" to scheme.tertiary)
        for ((words, color) in text) for ((where, background) in behind) {
            val ratio = contrast(color, background)
            assertTrue("$words on the $where reads at $ratio:1", ratio >= 4.5)
        }
    }

    @Test
    fun testSectionHeadersAndEmptyStateDescriptionsReadAtFourPointFiveToOneInLightMode() {
        val scheme = ovenColorScheme(dark = false, highContrast = false)
        val oven = ovenColors(dark = false, highContrast = false)
        val behind = mapOf("paper" to oven.groupedBackground, "row" to oven.groupedRow, "surface" to scheme.surface)
        // A section's header (SettingsGroup, the invite entry's and the composer's) is primary, an empty state's detail (Unavailable) onSurfaceVariant.
        val text = mapOf("section header" to scheme.primary, "empty state's description" to scheme.onSurfaceVariant)
        for ((words, color) in text) for ((where, background) in behind) {
            val ratio = contrast(color, background)
            assertTrue("$words on the $where reads at $ratio:1", ratio >= 4.5)
        }
    }

    /** The Pilot Light store's purchase button, a filled Button, sets its label in onPrimary on primary: 4.5:1 in dark mode and high contrast too, as in light. */
    @Test
    fun testTheStoresWhiteLabelReadsOnItsTintInDarkMode() {
        for (dark in listOf(false, true)) for (highContrast in listOf(false, true)) {
            val scheme = ovenColorScheme(dark, highContrast)
            val ratio = contrast(scheme.onPrimary, scheme.primary)
            assertTrue("dark $dark, high contrast $highContrast: $ratio:1", ratio >= 4.5)
        }
    }
}
