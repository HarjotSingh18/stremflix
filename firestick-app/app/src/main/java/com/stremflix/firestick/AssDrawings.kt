package com.stremflix.firestick

import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.Consumer
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser

/**
 * Anime subtitles (ASS) draw signs and boxes with vector shapes: {\p1}m 0 0 l 1920 0 1920 1080 0 1080{\p0}.
 * Media3 can't draw them and prints the shape as text, filling the screen with numbers. This drops the shapes.
 */
object AssDrawings {
    private val DRAW_TAG = Regex("""\\p(\d+)""")

    fun strip(text: String): String {
        if (!text.contains("\\p") || !DRAW_TAG.containsMatchIn(text)) return text
        return text.lineSequence().joinToString("\n") { line ->
            val out = StringBuilder(line.length)
            var drawing = false // drawing mode lasts until {\p0} or the end of the line
            var i = 0
            while (i < line.length) {
                val end = if (line[i] == '{') line.indexOf('}', i) else -1
                if (end > 0) {
                    val tag = line.substring(i, end + 1)
                    DRAW_TAG.findAll(tag).lastOrNull()?.let { drawing = it.groupValues[1] != "0" }
                    out.append(tag)
                    i = end + 1
                } else {
                    if (!drawing) out.append(line[i])
                    i++
                }
            }
            out.toString()
        }
    }

    fun parserFactory(base: SubtitleParser.Factory = DefaultSubtitleParserFactory()) = object : SubtitleParser.Factory by base {
        override fun create(format: Format): SubtitleParser {
            val parser = base.create(format)
            return SafeParser(parser, stripAssDrawings = format.sampleMimeType == MimeTypes.TEXT_SSA)
        }
    }

    private class SafeParser(private val parser: SubtitleParser, private val stripAssDrawings: Boolean) : SubtitleParser {
        override fun parse(data: ByteArray, offset: Int, length: Int, outputOptions: SubtitleParser.OutputOptions, output: Consumer<CuesWithTiming>) {
            try {
                if (stripAssDrawings) {
                    val raw = String(data, offset, length, Charsets.UTF_8)
                    val clean = strip(raw)
                    if (clean !== raw) {
                        val bytes = clean.toByteArray(Charsets.UTF_8)
                        parser.parse(bytes, 0, bytes.size, outputOptions, output)
                        return
                    }
                }
                parser.parse(data, offset, length, outputOptions, output)
            } catch (_: RuntimeException) {
                // Media3 1.5.1 SsaParser throws IllegalStateException on zero-duration ASS cues (start==end),
                // crashing MatroskaExtractor even when subtitles are OFF. Skip the malformed cue instead.
            }
        }

        override fun reset() = parser.reset()
        override fun getCueReplacementBehavior() = parser.cueReplacementBehavior
    }
}
