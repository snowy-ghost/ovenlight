package com.snowyghost.ovenlight

import org.junit.Assert.assertEquals
import org.junit.Test

/** The room a page keeps for the keyboard ([keyboardRoom]), from Compose's source, target and ime, in px. */
class KeyboardRoomTests {
    /** The room in each frame of [frames], each "source/target/ime". */
    private fun room(frames: String) = frames.split(' ').map { it.split('/').map(String::toInt) }.map { (s, t, i) -> keyboardRoom(s, t, i) }

    /**
     * Two taps on a page with no viewport tag on the API 36 emulator, logged frame by frame. A dispatch
     * reports the keyboard hidden partway through the show: the start and end read 0 while the keyboard
     * keeps rising, in the first it drops to 0, and a show runs on to the end. The page makes room once.
     */
    @Test
    fun testAShowReportedHiddenPartwayMakesRoomOnceAtItsEnd() {
        val dropped = "0/883/0 0/0/38 0/0/380 0/0/663 0/0/716 0/0/833 0/0/877 0/0/0 0/883/0 0/883/509 0/883/716 0/883/788 0/883/833 0/883/850 0/883/871 0/883/881 883/883/883"
        assertEquals(List(16) { 0 } + 883, room(dropped))
        val held = "0/883/0 0/0/38 0/0/380 0/0/509 0/0/595 0/0/716 0/0/788 0/0/814 0/0/833 0/0/881 0/883/882 883/883/883"
        assertEquals(List(11) { 0 } + 883, room(held))
    }

    /** At rest, the keyboard's height, even where its move's start was left at 0, as an end that writes nothing leaves it. */
    @Test
    fun testAKeyboardAtRestGetsItsHeightWhateverItsMoveStartedFrom() {
        assertEquals(883, keyboardRoom(0, 883, 883))
    }
}
