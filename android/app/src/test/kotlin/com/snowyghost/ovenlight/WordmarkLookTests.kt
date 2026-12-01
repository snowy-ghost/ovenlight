package com.snowyghost.ovenlight

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Test

class WordmarkLookTests {
    /** The lock screen's name takes its rest look at the resting level and its lit look at 1, holds past both, and runs straight between, as on iPhone. */
    @Test
    fun testTheNamesLookFollowsTheLampsLevel() {
        fun values(look: WordmarkLook) =
            listOf(look.top, look.bottom, look.shadow).flatMap { listOf(it.red, it.green, it.blue) } + listOf(look.shadowOpacity, look.blur, look.drop)
        for ((dark, looks) in listOf(true to WordmarkLook.DARK, false to WordmarkLook.LIGHT)) {
            val (rest, lit) = looks
            assertEquals(rest, WordmarkLook.at(0.35f, dark))
            assertEquals(lit, WordmarkLook.at(1f, dark))
            assertEquals("held below rest", rest, WordmarkLook.at(0f, dark))
            assertEquals("held above lit", lit, WordmarkLook.at(1.5f, dark))
            // Colors keep 8 bits a channel, so halfway is within one step.
            values(WordmarkLook.at(0.675f, dark)).zip(values(rest).zip(values(lit))).forEach { (value, ends) ->
                assertEquals("halfway, dark $dark", (ends.first + ends.second) / 2, value, 1 / 255f)
            }
        }
    }

    /** Under the contrast settings the name is flat in white or onSurface, Dark's black shadow runs from 35% at rest to full when lit, and Light has none. */
    @Test
    fun testTheNamesContrastLookIsFlat() {
        for ((level, opacity) in listOf(0.35f to 0.35f, 0.675f to 0.675f, 1f to 1f)) {
            val dark = WordmarkLook.at(level, dark = true, contrast = true)
            assertEquals(WordmarkLook(Color.White, Color.White, Color.Black, dark.shadowOpacity, blur = 5f, drop = 2f, flat = true), dark)
            assertEquals("at level $level", opacity, dark.shadowOpacity, 1e-6f)
            val onSurface = Color(0xFF1F1A16)
            assertEquals(WordmarkLook(onSurface, onSurface, Color.Black, shadowOpacity = 0f, blur = 5f, drop = 2f, flat = true), WordmarkLook.at(level, dark = false, contrast = true))
        }
    }
}
