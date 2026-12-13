package com.stremflix.firestick

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream

class MkvChaptersTest {
    private fun elem(id: Long, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        // Write ID bytes
        val idBytes = mutableListOf<Byte>()
        var v = id
        while (v > 0) { idBytes.add(0, (v and 0xFF).toByte()); v = v shr 8 }
        out.write(idBytes.toByteArray())
        // Write 2-byte VINT size (supports up to 16382 bytes)
        val sz = payload.size
        out.write(0x40 or ((sz shr 8) and 0x3F))
        out.write(sz and 0xFF)
        out.write(payload)
        return out.toByteArray()
    }

    private fun uintBytes(value: Long): ByteArray {
        val list = mutableListOf<Byte>()
        var v = value
        do { list.add(0, (v and 0xFF).toByte()); v = v shr 8 } while (v > 0)
        return list.toByteArray()
    }

    private fun chapterAtom(timeMs: Long, title: String): ByteArray {
        val body = ByteArrayOutputStream()
        body.write(elem(0x91L, uintBytes(timeMs * 1_000_000L)))
        body.write(elem(0x80L, elem(0x85L, title.toByteArray(Charsets.UTF_8))))
        return elem(0xB6L, body.toByteArray())
    }

    @Test fun parsesInlineChaptersAndFindsEnding() {
        val edBody = ByteArrayOutputStream().apply {
            write(chapterAtom(0L, "Prologue"))
            write(chapterAtom(92_000L, "Opening"))
            write(chapterAtom(182_000L, "Episode"))
            write(chapterAtom(1_325_500L, "Ending"))
            write(chapterAtom(1_415_500L, "Preview"))
        }.toByteArray()
        val chaptersElem = elem(0x1043A770L, elem(0x45B9L, edBody))
        val mkv = ByteArrayOutputStream().apply {
            write(elem(0x1A45DFA3L, byteArrayOf(0x42, 0x86.toByte(), 0x81.toByte(), 0x01)))
            write(elem(0x18538067L, chaptersElem))
        }.toByteArray()

        val scan = MkvChapters.scanSegmentHeader(mkv)
        assertEquals(5, scan.chapters.size)
        assertEquals("Ending", scan.chapters[3].title)
        assertEquals(92_000L to 182_000L, MkvChapters.findIntroRangeMs(scan.chapters, 1_440_000L))
        assertEquals(1_325_500L, MkvChapters.findOutroStartMs(scan.chapters, 1_440_000L))
    }

    @Test fun resolvesChaptersOffsetFromSeekHead() {
        val seekBody = ByteArrayOutputStream().apply {
            write(elem(0x53ABL, byteArrayOf(0x10, 0x43, 0xA7.toByte(), 0x70)))
            write(elem(0x53ACL, uintBytes(5_000_000L)))
        }.toByteArray()
        val seekHead = elem(0x114D9B74L, elem(0x4DBBL, seekBody))
        val mkv = ByteArrayOutputStream().apply {
            write(elem(0x1A45DFA3L, byteArrayOf(0x01)))
            write(elem(0x18538067L, seekHead))
        }.toByteArray()

        val scan = MkvChapters.scanSegmentHeader(mkv)
        assertEquals(0, scan.chapters.size)
        // Segment data starts after EBML header (7 bytes) + Segment ID (4) + 2-byte size (2) = 13
        assertEquals(5_000_013L, scan.chaptersAbsOffset)
    }

    @Test fun ignoresEarlyChaptersAndMatchesEndCredits() {
        val list = listOf(
            MkvChapters.Chapter(0L, "Opening Credits"),
            MkvChapters.Chapter(100_000L, "Part A"),
            MkvChapters.Chapter(2_580_000L, "End Credits")
        )
        assertEquals(2_580_000L, MkvChapters.findOutroStartMs(list, 2_700_000L))
    }

    @Test fun thousandsOfNestedChaptersDoNotOverflowTheStack() {
        val nested = ByteArray(60_000) { if (it % 2 == 0) 0xB6.toByte() else 0xFF.toByte() } // chapter atoms of unknown size, each inside the last
        val bytes = byteArrayOf(0x10, 0x43, 0xA7.toByte(), 0x70, 0xFF.toByte(), 0x45, 0xB9.toByte(), 0xFF.toByte()) + nested
        assertEquals(emptyList<MkvChapters.Chapter>(), MkvChapters.parseChaptersElement(bytes, 0, bytes.size))
    }
}
