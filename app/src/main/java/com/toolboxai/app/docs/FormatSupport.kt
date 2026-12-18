package com.toolboxai.app.docs

import com.toolboxai.app.engine.SupportLevel

/**
 * Honest per-format support matrix shown in the viewer. A format is only marked SUPPORTED for view/edit
 * when the implementation exists AND is covered by tests (see docs/STATUS.md for the test status).
 */
data class FormatInfo(val ext: String, val view: SupportLevel, val edit: SupportLevel, val note: String)

object FormatSupport {
    private val S = SupportLevel.SUPPORTED; private val P = SupportLevel.PARTIAL; private val U = SupportLevel.UNSUPPORTED
    val all: Map<String, FormatInfo> = listOf(
        FormatInfo("pdf", S, P, "Rendered with Android PdfRenderer. Editing: pages, notes, signatures, forms (PdfBox)."),
        FormatInfo("docx", P, P, "Text, headings, lists, tables, bold/italic/underline. Images, tracked changes and exact layout are not shown."),
        FormatInfo("doc", U, U, "Legacy Word 97-2003 binary format is not supported."),
        FormatInfo("txt", S, S, ""), FormatInfo("rtf", P, U, "Text only; formatting is dropped."),
        FormatInfo("odt", P, P, "Text, headings, lists and tables."),
        FormatInfo("xlsx", P, P, "Values and formulas of all sheets; styles, charts and merged cells are not kept."),
        FormatInfo("xls", U, U, "Legacy Excel 97-2003 binary format is not supported."),
        FormatInfo("csv", S, S, ""), FormatInfo("ods", P, P, "Values and simple formulas."),
        FormatInfo("pptx", P, P, "Slide titles and text. Original design, images and animations are not shown."),
        FormatInfo("ppt", U, U, "Legacy PowerPoint binary format is not supported."),
        FormatInfo("odp", P, P, "Slide text only."),
        FormatInfo("jpg", S, S, ""), FormatInfo("jpeg", S, S, ""), FormatInfo("png", S, S, ""), FormatInfo("webp", S, S, ""),
        FormatInfo("gif", S, P, "Animated playback; editing uses the first frame."), FormatInfo("svg", S, U, "Rendered; not editable."),
        FormatInfo("mp3", S, P, "Tag & artwork editing supported; MP3 encoding is not."), FormatInfo("wav", S, S, ""),
        FormatInfo("flac", S, P, "Plays and converts from FLAC; encoding to FLAC is not yet available."), FormatInfo("aac", S, S, ""),
        FormatInfo("m4a", S, S, ""), FormatInfo("ogg", S, P, "Opus encoding needs Android 10+."),
        FormatInfo("mp4", S, S, ""), FormatInfo("mkv", S, P, "Playback/conversion depend on device codecs; output is MP4."),
        FormatInfo("mov", S, P, "Depends on device codecs; output is MP4."), FormatInfo("webm", S, P, "Playback supported; output is MP4."),
        FormatInfo("zip", S, U, "List and safe extraction; creating ZIPs is supported as a tool."),
        FormatInfo("7z", U, U, "Not supported yet."), FormatInfo("tar", S, U, ""), FormatInfo("gz", S, U, ""), FormatInfo("tgz", S, U, ""),
        FormatInfo("json", S, S, ""), FormatInfo("xml", S, S, ""), FormatInfo("html", S, S, "Preview runs with JavaScript disabled."),
        FormatInfo("css", S, S, ""), FormatInfo("js", S, S, ""), FormatInfo("ts", S, S, ""), FormatInfo("py", S, S, ""),
        FormatInfo("md", S, S, ""), FormatInfo("kt", S, S, ""),
    ).associateBy { it.ext }

    fun of(name: String): FormatInfo? = all[name.substringAfterLast('.', "").lowercase()]
}
