package com.snowyghost.ovenlight

import com.snowyghost.ovenlight.LightSource.Cutout
import org.junit.Assert.assertEquals
import org.junit.Test

// Android only: iOS knows its island is always at the top center.
class LightSourceTest {
    private val width = 1080f
    private val height = 2424f

    /** The Pixel 9's 2.625 pixels a dp: 150 dp up, under 480 dp tall. */
    private fun of(width: Float, height: Float, top: Cutout?, statusBarHeight: Float) =
        LightSource.of(width, height, top, statusBarHeight, raise = 393.75f, compactHeight = 1260f)

    @Test
    fun testTheLightLeavesACutoutCenteredOnTheTopEdge() {
        val hole = Cutout(500f, 40f, 580f, 120f)
        assertEquals(LightSource(540f, 80f), of(width, height, top = hole, statusBarHeight = 144f))
    }

    /** Its cutout is on a side, which Android reports apart from the top's, so no top cutout. */
    @Test
    fun testOnItsSideThePhoneLightsFromTheTopCenterRaisedAboveTheScreen() {
        assertEquals(LightSource(1212f, 63f / 2 - 393.75f), of(2424f, 1080f, top = null, statusBarHeight = 63f))
    }

    /** Short but upright, as the lower half of split screen is: the light stays where it is upright. */
    @Test
    fun testAShortUprightWindowKeepsTheLightUnraised() {
        assertEquals(LightSource(540f, 72f), of(1080f, 1100f, top = null, statusBarHeight = 144f))
    }

    @Test
    fun testACenteredTopCutoutInAShortWideWindowKeepsTheLightAtTheCutout() {
        val hole = Cutout(1172f, 40f, 1252f, 120f)
        assertEquals(LightSource(1212f, 80f), of(2424f, 1080f, top = hole, statusBarHeight = 63f))
    }

    @Test
    fun testACornerHoleOrNoCutoutFallsBackToTheTopCenter() {
        val corner = Cutout(60f, 40f, 140f, 120f)
        assertEquals(LightSource(540f, 72f), of(width, height, top = corner, statusBarHeight = 144f))
        assertEquals(LightSource(540f, 72f), of(width, height, top = null, statusBarHeight = 144f))
    }
}
