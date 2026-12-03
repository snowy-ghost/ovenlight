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

    /**
     * Android only: Android 10's compat animation brings the keyboard up on an interpolator that
     * passes its end, so a frame can read the keyboard a pixel past where its move ends, two from
     * 1,057 px, after one that read it there (as on the API 29 emulator, the second series a taller
     * keyboard's). The page keeps its room through it.
     */
    @Test
    fun testAKeyboardThatRisesPastWhereItsMoveEndsKeepsItsRoom() {
        assertEquals(listOf(0, 817, 817, 817), room("0/817/731 0/817/817 0/817/818 0/817/817"))
        assertEquals(listOf(0, 1200, 1200, 1200, 1200), room("0/1200/1100 0/1200/1200 0/1200/1202 0/1200/1201 0/1200/1200"))
    }

    /** Android only: going down from rest, the page keeps room for the keyboard where it is, to the pixel. */
    @Test
    fun testAKeyboardGoingDownFromRestKeepsRoomWhereItIs() {
        assertEquals(listOf(816, 409, 1, 0), room("817/0/816 817/0/409 817/0/1 817/0/0"))
    }

    /**
     * Android only: a keyboard that changes height while up, as one swapped for another does, keeps the
     * room it had until a taller one arrives, and a shorter one gets room where it is as it goes down.
     */
    @Test
    fun testAKeyboardSwappedForAnotherKeepsItsRoomUntilTheNewOneArrives() {
        assertEquals(listOf(500, 500, 500, 817), room("500/817/500 500/817/700 500/817/816 500/817/817"))
        assertEquals(listOf(817, 650, 500), room("817/500/817 817/500/650 817/500/500"))
    }
}
