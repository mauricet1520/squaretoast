package com.squaretoast.pos.kitchen

import java.io.ByteArrayOutputStream
import java.text.Normalizer

/*
 * K7a (docs/plans/kds-ops.md §10.8): a kitchen ticket as raw ESC/POS bytes for a thermal printer on the LAN
 * (TCP 9100). Pure: no sockets, no clock. The hub's print jobs (K7b) build a PrintTicket and send these bytes.
 */

enum class PrintPriority { NORMAL, RUSH, VIP }

/** The same highlights as the screen; on paper they become a text marker, and RED/BOLD print bold. */
enum class PrintHighlight { NONE, BOLD, RED, BLUE }

data class PrintModifier(val name: String, val highlight: PrintHighlight = PrintHighlight.NONE)

data class PrintLine(
    val qty: Int,
    val name: String,
    val modifiers: List<PrintModifier> = emptyList(),
    val note: String? = null,
    val allergens: List<String> = emptyList(),
)

data class PrintTicket(
    val table: String?,
    val courseNo: Int = 0,
    val priority: PrintPriority = PrintPriority.NORMAL,
    /** Local wall-clock time of the fire, already formatted (e.g. "18:42"). */
    val firedAt: String? = null,
    val station: String? = null,
    /** Every allergen on the course; printed as a block above the food. */
    val allergens: List<String> = emptyList(),
    val lines: List<PrintLine> = emptyList(),
)

object EscPos {
    private const val ESC = 0x1B
    private const val GS = 0x1D
    private const val LF = 0x0A
    private const val INDENT = "    "

    /** [width] is the printer's columns in the normal font: 42 for 80 mm paper, 48 for some 80 mm models, 32 for 58 mm. */
    fun render(t: PrintTicket, width: Int = 42): ByteArray {
        require(width in 24..64) { "unsupported printer width $width" }
        val out = ByteArrayOutputStream()
        fun cmd(vararg b: Int) = b.forEach(out::write)
        fun rows(prefix: String, text: String, columns: Int = width) =
            wrap(prefix, plain(text), columns).forEach { out.write(it.toByteArray(Charsets.US_ASCII)); out.write(LF) }
        fun bold(block: () -> Unit) { cmd(ESC, 0x45, 1); block(); cmd(ESC, 0x45, 0) }
        val sep = { rows("", "-".repeat(width)) }

        cmd(ESC, 0x40)            // initialise
        cmd(ESC, 0x74, 0)         // code page CP437; text is kept to ASCII anyway (see plain)

        cmd(GS, 0x21, 0x11)       // double width and height: half the columns
        rows("", (t.table ?: "No table") + if (t.courseNo > 0) "  Course ${t.courseNo}" else "", width / 2)
        cmd(GS, 0x21, 0x00)

        if (t.priority != PrintPriority.NORMAL) {
            cmd(GS, 0x42, 1)      // reverse: white on black
            out.write(" ${t.priority.name} ".toByteArray(Charsets.US_ASCII))
            cmd(GS, 0x42, 0)
            out.write(LF)
        }
        val info = listOfNotNull(t.firedAt?.let { "Fired $it" }, t.station).joinToString("  ")
        if (info.isNotEmpty()) rows("", info)
        sep()

        if (t.allergens.isNotEmpty()) {
            bold { rows("", "*** ALLERGY: ${t.allergens.joinToString(", ")} ***") }
            sep()
        }

        for (l in t.lines) {
            bold { rows("${l.qty} x ", l.name) }
            if (l.allergens.isNotEmpty()) bold { rows("${INDENT}ALLERGY: ", l.allergens.joinToString(", ")) }
            for (m in l.modifiers) {
                when (m.highlight) {
                    PrintHighlight.NONE -> rows("$INDENT- ", m.name)
                    PrintHighlight.BOLD -> bold { rows("$INDENT> ", m.name) }
                    PrintHighlight.RED -> bold { rows("$INDENT!! ", m.name) }
                    PrintHighlight.BLUE -> rows("$INDENT* ", m.name)
                }
            }
            l.note?.let { rows(INDENT, "\"$it\"") }
        }

        cmd(ESC, 0x64, 4)         // feed past the cutter
        cmd(GS, 0x56, 0x42, 0)    // partial cut
        return out.toByteArray()
    }

    /**
     * Word wrap: the first row starts with [prefix], later rows are indented to line up under the text. A word longer
     * than a row is cut across rows rather than overflowing (or looping).
     */
    internal fun wrap(prefix: String, text: String, width: Int): List<String> {
        if (prefix.length + text.length <= width) return listOf(prefix + text) // fits: keep its spacing as written
        val indent = " ".repeat(prefix.length)
        val rows = mutableListOf<String>()
        var cur = StringBuilder(prefix)
        var empty = true
        for (raw in text.split(' ').filter { it.isNotEmpty() }) {
            var word = raw
            while (word.isNotEmpty()) {
                val room = width - cur.length - (if (empty) 0 else 1)
                when {
                    word.length <= room -> {
                        if (!empty) cur.append(' ')
                        cur.append(word)
                        empty = false
                        word = ""
                    }
                    !empty -> {
                        rows += cur.toString()
                        cur = StringBuilder(indent)
                        empty = true
                    }
                    else -> {
                        val take = maxOf(1, room)
                        cur.append(word, 0, take)
                        word = word.substring(take)
                        rows += cur.toString()
                        cur = StringBuilder(indent)
                    }
                }
            }
        }
        if (!empty || rows.isEmpty()) rows += cur.toString()
        return rows
    }

    private val SPECIAL = mapOf(
        '“' to "\"", '”' to "\"", '„' to "\"", '″' to "\"", '‘' to "'", '’' to "'", '‚' to "'", '′' to "'",
        '–' to "-", '—' to "-", '−' to "-", '…' to "...", 'ß' to "ss", 'æ' to "ae", 'Æ' to "AE", 'ø' to "o",
        'Ø' to "O", 'œ' to "oe", 'Œ' to "OE", 'ł' to "l", 'Ł' to "L", ' ' to " ", '\t' to " ", '\n' to " ", '\r' to " ",
    )
    private val MARKS = Regex("\\p{M}+")

    /**
     * Printable ASCII only, so every printer prints it the same: accents dropped (é → e), typographic quotes and
     * dashes made plain. Anything still outside ASCII (emoji, other scripts) prints as '?'.
     */
    internal fun plain(s: String): String {
        val mapped = buildString { for (ch in s) append(SPECIAL[ch] ?: ch.toString()) }
        val stripped = MARKS.replace(Normalizer.normalize(mapped, Normalizer.Form.NFD), "")
        return stripped.map { if (it.code in 0x20..0x7E) it else '?' }.joinToString("")
    }
}
