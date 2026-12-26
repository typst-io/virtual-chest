package dev.entree.vchest

import net.md_5.bungee.api.ChatColor
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.awt.Color

class ColorUtilsTest {
    private val red = ChatColor.of(Color(0xFF0000)).toString()
    private val blue = ChatColor.of(Color(0x0000FF)).toString()

    @Test
    fun `a gradient keeps the formatting of zero and one visible characters`() {
        assertAll(
            { assertEquals("", ColorUtils.colorize("<#FF0000></#0000FF>")) },
            { assertEquals("§lnext", ColorUtils.colorize("<#FF0000>&l</#0000FF>next")) },
            { assertEquals("${blue}A", ColorUtils.colorize("<#FF0000>A</#0000FF>")) },
            { assertEquals("$blue§lA", ColorUtils.colorize("<#FF0000>&lA</#0000FF>")) },
        )
    }

    @Test
    fun `a gradient runs from the first to the last colour`() {
        assertEquals("${red}A${blue}B", ColorUtils.colorize("<#FF0000>AB</#0000FF>"))
    }

    @Test
    fun `uppercase colour codes equal lowercase ones`() {
        val expected = ColorUtils.colorize("<#FF5555>AB</#5555FF>")
        assertAll(
            { assertEquals(expected, ColorUtils.colorize("<&c>AB</&9>")) },
            { assertEquals(expected, ColorUtils.colorize("<&C>AB</&9>")) },
            { assertEquals(ColorUtils.colorize("<&a>AB</&b>"), ColorUtils.colorize("<&A>AB</&B>")) },
        )
    }

    @Test
    fun `null stays null`() {
        assertNull(ColorUtils.colorize(null))
    }

    @Test
    fun `repeated matches are all replaced`() {
        assertAll(
            {
                assertEquals(
                    "${red}A${blue}B-${red}A${blue}B",
                    ColorUtils.colorize("<#FF0000>AB</#0000FF>-<#FF0000>AB</#0000FF>")
                )
            },
            { assertEquals("${red}A${red}B", ColorUtils.colorize("&{#FF0000}A&{#FF0000}B")) },
        )
    }

    @Test
    fun `characters with a meaning in regular expressions are ordinary text`() {
        assertAll(
            { assertEquals("${red}\$${blue}1", ColorUtils.colorize("<#FF0000>\$1</#0000FF>")) },
            { assertEquals("${red}\\${blue}1", ColorUtils.colorize("<#FF0000>\\1</#0000FF>")) },
            { assertEquals("§cA", ColorUtils.colorize("\$cA", '$')) },
            { assertEquals(ColorUtils.colorize("<&c>AB</&9>"), ColorUtils.colorize("<\$c>AB</\$9>", '$')) },
            { assertEquals("${red}A", ColorUtils.colorize("*{#FF0000}A", '*')) },
        )
    }
}
