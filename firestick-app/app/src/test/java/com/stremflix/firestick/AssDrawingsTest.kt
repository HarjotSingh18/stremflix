package com.stremflix.firestick

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class AssDrawingsTest {
    @Test fun dropsShapeButKeepsTextAfterIt() = assertEquals(
        """{\an7\pos(0,0)\p1}{\p0}Hello""",
        AssDrawings.strip("""{\an7\pos(0,0)\p1}m 0 0 l 1920 0 1920 1080 0 1080{\p0}Hello"""))

    @Test fun shapeOnlyLineBecomesEmpty() = assertEquals(
        """0,0,Sign,,0,0,0,,{\p1}""",
        AssDrawings.strip("""0,0,Sign,,0,0,0,,{\p1}m 0 0 l 100 0 100 100 0 100"""))

    @Test fun drawingCarriesOverOtherTags() = assertEquals(
        """{\p2}{\c&H0&}{\p0}Hi""",
        AssDrawings.strip("""{\p2}m 0 0{\c&H0&}l 5 5{\p0}Hi"""))

    @Test fun eachLineStartsOutOfDrawing() = assertEquals(
        "{\\p1}\nKeep me",
        AssDrawings.strip("{\\p1}m 0 0 l 1 1\nKeep me"))

    @Test fun normalLinesAreUntouched() {
        val line = """{\pos(960,80)\fs60}Episode 11: {\i1}The Hollow{\i0}\NNext line"""
        assertSame(line, AssDrawings.strip(line))
    }
}
