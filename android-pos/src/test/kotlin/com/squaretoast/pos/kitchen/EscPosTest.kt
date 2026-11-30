package com.squaretoast.pos.kitchen

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/** K7a (docs/plans/kds-ops.md §10.8): the kitchen printer ticket, as raw ESC/POS bytes. */
class EscPosTest {

    /** Strings as ASCII, Ints as single bytes: written out by hand so the test does not reuse the renderer's constants. */
    private fun bytes(vararg parts: Any): ByteArray {
        val out = ByteArrayOutputStream()
        for (p in parts) {
            when (p) {
                is String -> out.write(p.toByteArray(Charsets.US_ASCII))
                is Int -> out.write(p)
                else -> error("bad part $p")
            }
        }
        return out.toByteArray()
    }

    private val lf = 0x0A
    private val boldOn = arrayOf(0x1B, 0x45, 0x01)
    private val boldOff = arrayOf(0x1B, 0x45, 0x00)
    private fun sep(width: Int) = "-".repeat(width)

    /** Lines of text only, for layout checks: ESC/GS commands are 3 bytes, except initialise (ESC @) 2 and cut (GS V) 4. */
    private fun text(b: ByteArray): List<String> {
        val out = StringBuilder()
        var i = 0
        while (i < b.size) {
            val c = b[i].toInt() and 0xFF
            if (c == 0x1B || c == 0x1D) {
                val next = if (i + 1 < b.size) b[i + 1].toInt() else -1
                i += when {
                    c == 0x1B && next == 0x40 -> 2
                    c == 0x1D && next == 0x56 -> 4
                    else -> 3
                }
            } else {
                out.append(c.toChar())
                i++
            }
        }
        return out.toString().split("\n")
    }

    private val golden = PrintTicket(
        table = "T4", courseNo = 2, priority = PrintPriority.RUSH, firedAt = "18:42", station = "Grill",
        allergens = listOf("Tree nuts"),
        lines = listOf(
            PrintLine(2, "Burger", listOf(PrintModifier("No onion", PrintHighlight.NONE), PrintModifier("Extra cheese", PrintHighlight.RED)),
                note = "well done"),
            PrintLine(1, "Fries", allergens = listOf("Milk")),
        ),
    )

    @Test
    fun aFullTicketRendersToTheExactBytes() {
        val expected = bytes(
            0x1B, 0x40, 0x1B, 0x74, 0x00,                       // init, code page CP437
            0x1D, 0x21, 0x11, "T4  Course 2", lf, 0x1D, 0x21, 0x00, // double size header
            0x1D, 0x42, 0x01, " RUSH ", 0x1D, 0x42, 0x00, lf,   // reversed priority
            "Fired 18:42  Grill", lf,
            sep(42), lf,
            *boldOn, "*** ALLERGY: Tree nuts ***", lf, *boldOff,
            sep(42), lf,
            *boldOn, "2 x Burger", lf, *boldOff,
            "    - No onion", lf,
            *boldOn, "    !! Extra cheese", lf, *boldOff,
            "    \"well done\"", lf,
            *boldOn, "1 x Fries", lf, *boldOff,
            *boldOn, "    ALLERGY: Milk", lf, *boldOff,
            0x1B, 0x64, 0x04,                                   // feed 4
            0x1D, 0x56, 0x42, 0x00,                             // cut
        )
        assertArrayEquals(expected, EscPos.render(golden))
    }

    @Test
    fun theTicketAllergenBlockComesBeforeTheFood() {
        val lines = text(EscPos.render(golden))
        val allergy = lines.indexOfFirst { it.contains("ALLERGY: Tree nuts") }
        val food = lines.indexOfFirst { it.contains("Burger") }
        assertTrue("allergy at $allergy, food at $food", allergy in 0 until food)
    }

    @Test
    fun longNamesWrapAtWordsUnderTheQuantity() {
        val t = PrintTicket(table = "T1", lines = listOf(PrintLine(1, "Grilled chicken caesar salad no croutons")))
        val lines = text(EscPos.render(t, width = 32))
        val start = lines.indexOfFirst { it.startsWith("1 x ") }
        assertEquals(listOf("1 x Grilled chicken caesar salad", "    no croutons"), lines.subList(start, start + 2))
        assertTrue(lines.all { it.length <= 32 })
    }

    @Test
    fun aWordLongerThanTheLineIsCutRatherThanLooping() {
        val t = PrintTicket(table = "T1", lines = listOf(PrintLine(1, "x".repeat(50))))
        val lines = text(EscPos.render(t, width = 32))
        assertTrue(lines.all { it.length <= 32 })
        assertEquals(50, lines.joinToString("") { it.removePrefix("1 x ").trim() }.count { it == 'x' })
    }

    @Test
    fun accentsAndCurlyQuotesBecomePlainLettersNotQuestionMarks() {
        val t = PrintTicket(table = "Terrasse", lines = listOf(
            PrintLine(1, "Crème brûlée", note = "“no sugar” – please"),
            PrintLine(1, "Jalapeño poppers"),
        ))
        val b = EscPos.render(t)
        val all = text(b).joinToString("\n")
        assertTrue(all, all.contains("1 x Creme brulee"))
        assertTrue(all, all.contains("\"\"no sugar\" - please\""))
        assertTrue(all, all.contains("1 x Jalapeno poppers"))
        assertTrue("no high bytes", b.none { it < 0 })
        assertTrue("no question marks", !all.contains('?'))
    }

    @Test
    fun aLineWithoutModifiersNoteOrAllergensPrintsOneRow() {
        val t = PrintTicket(table = "T2", lines = listOf(PrintLine(3, "Wings")))
        val lines = text(EscPos.render(t)).filter { it.isNotEmpty() }
        assertEquals(listOf("T2", sep(42), "3 x Wings"), lines)
    }

    @Test
    fun aWidePrinterUses48Columns() {
        val t = PrintTicket(table = "T2", lines = listOf(PrintLine(1, "Soup")))
        assertTrue(text(EscPos.render(t, width = 48)).contains(sep(48)))
    }
}
