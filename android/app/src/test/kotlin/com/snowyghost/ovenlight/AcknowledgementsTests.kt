package com.snowyghost.ovenlight

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.FileNotFoundException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AcknowledgementsTests {
    /** The build writes the libraries' and the Go core's licenses into the assets the app ships. */
    @Test
    fun testTheAppShipsTheLicenses() {
        val notices = Acknowledgements.notices(ApplicationProvider.getApplicationContext<Context>().assets::open)
        assertNotNull(notices)
        assertTrue(notices!!.contains("Go standard library"))
        assertTrue(notices.contains("tailscale.com"))
        assertTrue(notices.contains("androidx.compose.ui:ui"))
        assertTrue("the titles' font's license has its own heading", "Source Serif 4\n==============" in Acknowledgements.paragraphs(notices))
        assertTrue("the wordmark font's license has its own heading", "Literata\n========" in Acknowledgements.paragraphs(notices))
        assertTrue(notices.contains("Material Symbols"))
        assertTrue("CameraX's camera-core links it in", notices.contains("The LibYuv Project Authors"))
        assertTrue(notices.contains("PublicSuffixDatabase.list"))
        assertTrue("Firebase Cloud Messaging's datastore links it in", notices.contains("Copyright 2008 Google Inc."))
        assertTrue("Play services bundle it, and say so inside their AARs", notices.contains("Checker Framework Annotations"))
        assertFalse("a BOM ships no code", notices.contains("compose-bom"))
    }

    @Test
    fun testAMissingFileSaysSo() {
        assertNull(Acknowledgements.notices { throw FileNotFoundException(it) })
        assertEquals(listOf("The licenses are missing from this build."), Acknowledgements.paragraphs(null))
        assertEquals(listOf("A", "B"), Acknowledgements.paragraphs("\nA\n\n\n\nB\n"))
        assertEquals("a CRLF file's returns go too", listOf("A", "B"), Acknowledgements.paragraphs("A\r\n\n\r\n\nB\r\n"))
        assertNull("text that isn't UTF-8 counts as missing", Acknowledgements.notices { java.io.ByteArrayInputStream(byteArrayOf(0xC3.toByte(), 0x28)) })
    }

    /** A module's title underlined with `=` shows as a heading. */
    @Test
    fun testASectionTitleIsAHeading() {
        assertEquals("Go standard library", Acknowledgements.heading("Go standard library\n==================="))
        assertNull(Acknowledgements.heading("Copyright 2009 The Go Authors."))
        assertNull("only = underlines a heading", Acknowledgements.heading("Source Serif\n------------"))
    }

    /** Android only: each line wraps under its own indent. */
    @Test
    fun testEachLineHangsUnderItsOwnIndent() {
        assertEquals(listOf("Apache:\n  androidx.core:core:1.19.1"), Acknowledgements.paragraphs("Apache:\n  androidx.core:core:1.19.1"))
        assertEquals(
            listOf(0 to "Apache:", 2 to "androidx.core:core:1.19.1", 6 to "\"License\" shall mean"),
            Acknowledgements.lines("Apache:\n  androidx.core:core:1.19.1\n      \"License\" shall mean"),
        )
    }

    /** Android only: TalkBack reads a list of libraries line by line, and any other paragraph whole. */
    @Test
    fun testAListIsReadLineByLine() {
        assertEquals(
            listOf(listOf(0 to "Apache License 2.0:"), listOf(2 to "androidx.core:core:1.19.1"), listOf(2 to "androidx.activity:activity:1.13.0")),
            Acknowledgements.stops("Apache License 2.0:\n  androidx.core:core:1.19.1\n  androidx.activity:activity:1.13.0"),
        )
        val prose = "THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS\n\"AS IS\" AND ANY EXPRESS OR IMPLIED WARRANTIES"
        assertEquals(listOf(listOf(0 to "THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS \"AS IS\" AND ANY EXPRESS OR IMPLIED WARRANTIES")), Acknowledgements.stops(prose))
        assertEquals(listOf(listOf(0 to "One line.")), Acknowledgements.stops("One line."))
        val section = "   1. Definitions.\n      \"License\" shall mean the terms"
        assertEquals("an indented section is prose", listOf(listOf(3 to "1. Definitions. \"License\" shall mean the terms")), Acknowledgements.stops(section))
        val clause = "1. Redistributions of source code must retain the above copyright notice, this\n   list of conditions and the following disclaimer."
        assertEquals("a hanging indent is prose", listOf(listOf(0 to "1. Redistributions of source code must retain the above copyright notice, this list of conditions and the following disclaimer.")), Acknowledgements.stops(clause))
    }

    /** Android only: lines wrapped for 80 columns run on, so they wrap to the screen, as reflow does on the iPhone. */
    @Test
    fun testProseRunsOnButListItemsAndRulesBreak() {
        val bullets = "   * Redistributions of source code must retain the above copyright\nnotice, this list of conditions.\n   * Neither the name"
        assertEquals(listOf(3 to "* Redistributions of source code must retain the above copyright notice, this list of conditions.", 3 to "* Neither the name"), Acknowledgements.reflow(Acknowledgements.lines(bullets)))
        val items = "(a) You must give\n    any other recipients;\n(b) You must cause\n1. Grant. Subject to\n2) Two\n- Dash item\nrunning on"
        assertEquals(
            listOf(0 to "(a) You must give any other recipients;", 0 to "(b) You must cause", 0 to "1. Grant. Subject to", 0 to "2) Two", 0 to "- Dash item running on"),
            Acknowledgements.reflow(Acknowledgements.lines(items)),
        )
        assertEquals(
            "a rule stands alone",
            listOf(0 to "-----", 0 to "SIL OPEN FONT LICENSE", 0 to "-----", 0 to "PREAMBLE"),
            Acknowledgements.reflow(Acknowledgements.lines("-----\nSIL OPEN FONT LICENSE\n-----\nPREAMBLE")),
        )
        assertEquals("trailing spaces go", listOf(0 to "one two"), Acknowledgements.reflow(Acknowledgements.lines("one  \ntwo ")))
        val title = "                                 Apache License\n                           Version 2.0, January 2004\n   TERMS AND CONDITIONS\n   FOR USE"
        assertEquals(
            "a centered line stands alone at the margin",
            listOf(0 to "Apache License", 0 to "Version 2.0, January 2004", 3 to "TERMS AND CONDITIONS FOR USE"),
            Acknowledgements.reflow(Acknowledgements.lines(title)),
        )
    }

    /** A library's coordinates break only where they don't fit, and then only between their parts. */
    @Test
    fun testCoordinatesStayWhole() {
        assertEquals("androidx.core:\u200Bcore-\u2060ktx:\u200B1.9", Acknowledgements.unbroken("androidx.core:core-ktx:1.9"))
        assertEquals("prose breaks as prose", "Version 2.0 (the", Acknowledgements.unbroken("Version 2.0 (the"))
    }
}
