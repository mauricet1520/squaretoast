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

    // ---- Audit (K7a): edge cases a kitchen would misread ----

    @Test
    fun linesWithNoQuantityAreNotPrinted() {
        val t = PrintTicket(table = "T3", lines = listOf(PrintLine(0, "Burger"), PrintLine(-1, "Fries"), PrintLine(1, "Soup")))
        val all = text(EscPos.render(t)).joinToString("\n")
        assertTrue(all, !all.contains("Burger") && !all.contains("Fries") && all.contains("1 x Soup"))
    }

    @Test
    fun blankAllergensAreDroppedAndAnAllBlankListPrintsNoBlock() {
        val t = PrintTicket(table = "T3", allergens = listOf("", " "), lines = listOf(PrintLine(1, "Soup", allergens = listOf("", "Milk"))))
        val lines = text(EscPos.render(t)).filter { it.isNotEmpty() }
        assertEquals(listOf("T3", sep(42), "1 x Soup", "    ALLERGY: Milk"), lines)
    }

    @Test
    fun aLongAllergenBlockIndentsItsSecondRowAndKeepsEveryAllergen() {
        val names = listOf("Tree nuts", "Peanuts", "Milk", "Eggs", "Sesame", "Shellfish")
        val t = PrintTicket(table = "T3", allergens = names, lines = listOf(PrintLine(1, "Soup")))
        val lines = text(EscPos.render(t, width = 32))
        val start = lines.indexOfFirst { it.startsWith("*** ALLERGY: ") }
        val block = lines.subList(start, lines.indexOfFirst { it.startsWith("1 x ") } - 1)
        assertTrue(block.toString(), block.size > 1 && block.drop(1).all { it.startsWith("    ") })
        val joined = block.joinToString(" ")
        names.forEach { assertTrue(it, joined.contains(it)) }
        assertTrue(block.all { it.length <= 32 })
    }

    @Test
    fun aLongTableNameKeepsCourseAndNumberTogetherOnTheirOwnRow() {
        val t = PrintTicket(table = "Patio table 12", courseNo = 2, lines = listOf(PrintLine(1, "Soup")))
        val lines = text(EscPos.render(t, width = 32))
        assertEquals(listOf("Patio table 12", "Course 2"), lines.subList(0, 2))
    }

    @Test
    fun aBlankNotePrintsNothing() {
        val t = PrintTicket(table = "T3", lines = listOf(PrintLine(1, "Soup", note = "  ")))
        assertEquals(listOf("T3", sep(42), "1 x Soup"), text(EscPos.render(t)).filter { it.isNotEmpty() })
    }

    @Test
    fun eachHighlightHasItsOwnMarkerInOrderAndVipIsReversed() {
        val t = PrintTicket(table = "T3", priority = PrintPriority.VIP, lines = listOf(PrintLine(1, "Steak", listOf(
            PrintModifier("Rare", PrintHighlight.BOLD), PrintModifier("Peppercorn", PrintHighlight.BLUE),
            PrintModifier("No salt", PrintHighlight.RED), PrintModifier("Side salad"),
        ))))
        val b = EscPos.render(t)
        val lines = text(b)
        val i = lines.indexOf("1 x Steak")
        assertEquals(listOf("    > Rare", "    * Peppercorn", "    !! No salt", "    - Side salad"), lines.subList(i + 1, i + 5))
        val vip = bytes(0x1D, 0x42, 0x01, " VIP ", 0x1D, 0x42, 0x00)
        assertTrue(b.toList().windowed(vip.size).any { it == vip.toList() })
    }

    @Test
    fun controlCharactersAndEmojiNeverReachThePrinterAsText() {
        assertEquals("a b c?d", EscPos.plain("a\tb\nc\u001Bd"))
        assertEquals("Taco ?", EscPos.plain("Taco 🌮"))
        assertEquals("No table", text(EscPos.render(PrintTicket(table = null)))[0])
    }

    @Test(expected = IllegalArgumentException::class)
    fun anUnknownPrinterWidthIsRejected() {
        EscPos.render(PrintTicket(table = "T1"), width = 10)
    }

    @Test
    fun aWidePrinterUses48Columns() {
        val t = PrintTicket(table = "T2", lines = listOf(PrintLine(1, "Soup")))
        assertTrue(text(EscPos.render(t, width = 48)).contains(sep(48)))
    }

    /** K7b: a recalled task's reprint says so, reversed, right under the table and before the priority. */
    @Test
    fun aRecallReprintSaysRecallFirst() {
        val t = PrintTicket(table = "T2", priority = PrintPriority.RUSH, recall = true, lines = listOf(PrintLine(1, "Soup")))
        val b = EscPos.render(t).toList()
        val recall = bytes(0x1D, 0x42, 0x01, " RECALL ", 0x1D, 0x42, 0x00, lf).toList()
        val rush = bytes(0x1D, 0x42, 0x01, " RUSH ").toList()
        val at = b.windowed(recall.size).indexOf(recall)
        assertTrue(at > 0)
        assertTrue(at < b.windowed(rush.size).indexOf(rush))
        val plain = EscPos.render(PrintTicket(table = "T2", lines = listOf(PrintLine(1, "Soup")))).toList()
        assertEquals(-1, plain.windowed(recall.size).indexOf(recall))
    }
}
