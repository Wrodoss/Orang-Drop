package app.orangedrop.core

import kotlin.test.Test
import kotlin.test.assertEquals

class RangeParserTest {
    private val size = 100L

    @Test fun noHeaderMeansFull() {
        assertEquals(RangeResult.None, RangeParser.parse(null, size))
        assertEquals(RangeResult.None, RangeParser.parse("  ", size))
    }

    @Test fun simpleRange() {
        assertEquals(RangeResult.Partial(10, 19), RangeParser.parse("bytes=10-19", size))
    }

    @Test fun openEnded() {
        assertEquals(RangeResult.Partial(90, 99), RangeParser.parse("bytes=90-", size))
    }

    @Test fun suffix() {
        assertEquals(RangeResult.Partial(95, 99), RangeParser.parse("bytes=-5", size))
        assertEquals(RangeResult.Partial(0, 99), RangeParser.parse("bytes=-500", size))
        assertEquals(RangeResult.Unsatisfiable, RangeParser.parse("bytes=-0", size))
    }

    @Test fun endIsClamped() {
        assertEquals(RangeResult.Partial(50, 99), RangeParser.parse("bytes=50-5000", size))
    }

    @Test fun startBeyondEndIsUnsatisfiable() {
        assertEquals(RangeResult.Unsatisfiable, RangeParser.parse("bytes=100-120", size))
    }

    @Test fun openEndedStartBeyondEndIsUnsatisfiable() {
        assertEquals(RangeResult.Unsatisfiable, RangeParser.parse("bytes=100-", size))
        assertEquals(RangeResult.Unsatisfiable, RangeParser.parse("bytes=9000-", size))
        assertEquals(RangeResult.Partial(99, 99), RangeParser.parse("bytes=99-", size))
    }

    @Test fun malformedOrUnsupportedFallsBackToFull() {
        assertEquals(RangeResult.None, RangeParser.parse("bytes=abc-def", size))
        assertEquals(RangeResult.None, RangeParser.parse("bytes=20-10", size))
        assertEquals(RangeResult.None, RangeParser.parse("bytes=0-10,20-30", size))
        assertEquals(RangeResult.None, RangeParser.parse("items=0-10", size))
        assertEquals(RangeResult.None, RangeParser.parse("bytes=5", size))
    }

    @Test fun emptyFileIgnoresRange() {
        assertEquals(RangeResult.None, RangeParser.parse("bytes=0-10", 0))
    }
}
