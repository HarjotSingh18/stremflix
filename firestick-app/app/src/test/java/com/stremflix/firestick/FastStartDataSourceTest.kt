package com.stremflix.firestick

import androidx.media3.common.C
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream

class FastStartDataSourceTest {
    @Test fun matchesHeadCuesAndSpilloverBoundariesAccurately() {
        val full = ByteArray(1000) { (it % 251).toByte() }
        val prepared = StreamLinks.PreparedStream(
            resolvedUrl = "https://cdn.example/video.mkv",
            totalLength = full.size.toLong(),
            headBytes = full.copyOfRange(0, 200),
            tailOffset = 850L,
            tailBytes = full.copyOfRange(850, 1000)
        )

        // 1) Head slice at pos=0
        val head = FastStartDataSource.matchSlice(prepared, 0L, C.LENGTH_UNSET.toLong())
        assertNotNull(head)
        assertEquals(1000L, head!!.totalRemaining)
        assertEquals(200, head.memRemaining)
        assertEquals(200L, head.spilloverPos)
        val hBuf = ByteArray(64)
        assertEquals(64, head.readInto(hBuf, 0, 64))
        assertArrayEquals(full.copyOfRange(0, 64), hBuf)

        // 2) Cues slice at pos=850
        val cues = FastStartDataSource.matchSlice(prepared, 850L, C.LENGTH_UNSET.toLong())
        assertNotNull(cues)
        assertEquals(150L, cues!!.totalRemaining)
        assertEquals(150, cues.memRemaining)
        val cBuf = ByteArray(150)
        assertEquals(150, cues.readInto(cBuf, 0, 150))
        assertArrayEquals(full.copyOfRange(850, 1000), cBuf)
        assertEquals(0L, cues.totalRemaining)

        // 3) Cluster 0 inside head (pos=120) -> serves 120..199 from RAM, spills over at 200
        val cl0 = FastStartDataSource.matchSlice(prepared, 120L, C.LENGTH_UNSET.toLong())
        assertNotNull(cl0)
        assertEquals(80, cl0!!.memRemaining)
        assertEquals(200L, cl0.spilloverPos)
        val clBuf = ByteArray(80)
        assertEquals(80, cl0.readInto(clBuf, 0, 80))
        assertArrayEquals(full.copyOfRange(120, 200), clBuf)
        assertEquals(800L, cl0.totalRemaining)

        // 4) Mid-file resume seek (pos=500) -> bypasses RAM cache straight to upstream
        assertNull(FastStartDataSource.matchSlice(prepared, 500L, C.LENGTH_UNSET.toLong()))
    }

    @Test fun findsCuesOffsetFromMkvSeekHead() {
        fun elem(id: Long, payload: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            val idBytes = mutableListOf<Byte>()
            var v = id
            while (v > 0) { idBytes.add(0, (v and 0xFF).toByte()); v = v shr 8 }
            out.write(idBytes.toByteArray())
            val sz = payload.size
            out.write(0x40 or ((sz shr 8) and 0x3F))
            out.write(sz and 0xFF)
            out.write(payload)
            return out.toByteArray()
        }
        fun uintBytes(value: Long): ByteArray {
            val list = mutableListOf<Byte>()
            var v = value
            do { list.add(0, (v and 0xFF).toByte()); v = v shr 8 } while (v > 0)
            return list.toByteArray()
        }
        val seekBody = ByteArrayOutputStream().apply {
            write(elem(0x53ABL, byteArrayOf(0x1C, 0x53, 0xBB.toByte(), 0x6B))) // ID_CUES
            write(elem(0x53ACL, uintBytes(12_345_678L)))
        }.toByteArray()
        val seekHead = elem(0x114D9B74L, elem(0x4DBBL, seekBody))
        val mkv = ByteArrayOutputStream().apply {
            write(elem(0x1A45DFA3L, byteArrayOf(0x01)))
            write(elem(0x18538067L, seekHead))
        }.toByteArray()

        assertEquals(12_345_691L, MkvChapters.findCuesOffset(mkv))
    }

    @Test fun headerContinuesIntoTheFirstSecondsOfVideo() {
        val full = ByteArray(1000) { (it % 251).toByte() }
        val prepared = StreamLinks.PreparedStream(
            resolvedUrl = "https://cdn.example/video.mkv",
            totalLength = full.size.toLong(),
            headBytes = full.copyOfRange(0, 200),
            tailOffset = 850L,
            tailBytes = null,
            startOffset = 200L,
            startBytes = full.copyOfRange(200, 500)
        )
        val head = FastStartDataSource.matchSlice(prepared, 0L, C.LENGTH_UNSET.toLong())!!
        head.readInto(ByteArray(200), 0, 200)
        val start = FastStartDataSource.matchSlice(prepared, head.spilloverPos, head.totalRemaining)!!
        val buf = ByteArray(300)
        assertEquals(300, start.readInto(buf, 0, 300))
        assertArrayEquals(full.copyOfRange(200, 500), buf)
        assertEquals(500L, start.spilloverPos)
        assertEquals(500L, start.totalRemaining)
        assertNull("cues that never arrived", FastStartDataSource.matchSlice(prepared, 850L, C.LENGTH_UNSET.toLong()))
    }
}
