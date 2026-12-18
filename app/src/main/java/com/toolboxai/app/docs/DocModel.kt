package com.toolboxai.app.docs

import kotlinx.serialization.Serializable

/** Internal rich-document model shared by the viewer, the word processor and the converters. */
@Serializable
data class Run(
    val text: String,
    val bold: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
    val link: String? = null,
)

@Serializable
enum class BlockType { PARAGRAPH, H1, H2, H3, BULLET, NUMBERED, QUOTE, CODE, TABLE, IMAGE, PAGE_BREAK }

@Serializable
enum class Align { START, CENTER, END, JUSTIFY }

@Serializable
data class Block(
    val id: String = java.util.UUID.randomUUID().toString(),
    val type: BlockType = BlockType.PARAGRAPH,
    val runs: List<Run> = listOf(Run("")),
    val align: Align = Align.START,
    val rows: List<List<String>> = emptyList(), // TABLE
    val imageUri: String? = null,               // IMAGE (content/file uri)
    val imageWidthPct: Int = 80,
) {
    val text: String get() = runs.joinToString("") { it.text }
}

@Serializable
data class PageSetup(val size: String = "A4", val marginMm: Int = 20, val landscape: Boolean = false) {
    /** Points (1/72 inch). */
    val widthPt: Int get() = (if (landscape) dims.second else dims.first)
    val heightPt: Int get() = (if (landscape) dims.first else dims.second)
    val marginPt: Int get() = (marginMm * 72 / 25.4).toInt()
    private val dims: Pair<Int, Int> get() = when (size) { "Letter" -> 612 to 792; "Legal" -> 612 to 1008; "A5" -> 420 to 595; else -> 595 to 842 }
}

@Serializable
data class RichDocument(
    val title: String = "Untitled document",
    val blocks: List<Block> = listOf(Block()),
    val page: PageSetup = PageSetup(),
)

/** Spreadsheet model: sparse cells keyed by A1 references. Values starting with '=' are formulas. */
@Serializable
data class Sheet(val name: String = "Sheet1", val cells: Map<String, String> = emptyMap(), val bold: Set<String> = emptySet(), val formats: Map<String, String> = emptyMap())

@Serializable
data class Workbook(val title: String = "Untitled spreadsheet", val sheets: List<Sheet> = listOf(Sheet()))

@Serializable
enum class SlideLayout { TITLE, TITLE_BODY, IMAGE_CAPTION, BLANK }

@Serializable
data class SlideShape(val kind: String = "rect", val xPct: Float = 10f, val yPct: Float = 60f, val wPct: Float = 20f, val hPct: Float = 20f, val color: Long = 0xFF5B4BC4)

@Serializable
data class Slide(
    val id: String = java.util.UUID.randomUUID().toString(),
    val layout: SlideLayout = SlideLayout.TITLE_BODY,
    val title: String = "",
    val body: String = "",
    val imageUri: String? = null,
    val shapes: List<SlideShape> = emptyList(),
    val background: Long = 0xFFFFFFFF,
)

@Serializable
data class Presentation(val title: String = "Untitled presentation", val slides: List<Slide> = listOf(Slide(layout = SlideLayout.TITLE, title = "Title")))

object CellRef {
    fun colName(i: Int): String { var n = i + 1; val sb = StringBuilder(); while (n > 0) { val r = (n - 1) % 26; sb.append('A' + r); n = (n - 1) / 26 }; return sb.reverse().toString() }
    fun colIndex(name: String): Int = name.uppercase().fold(0) { acc, c -> acc * 26 + (c - 'A' + 1) } - 1
    fun parse(ref: String): Pair<Int, Int>? {
        val m = Regex("^([A-Za-z]{1,3})(\\d{1,7})$").find(ref.replace("$", "")) ?: return null
        return colIndex(m.groupValues[1]) to (m.groupValues[2].toInt() - 1)
    }
    fun of(col: Int, row: Int) = "${colName(col)}${row + 1}"
}
