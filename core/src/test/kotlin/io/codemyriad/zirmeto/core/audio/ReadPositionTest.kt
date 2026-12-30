package io.codemyriad.zirmeto.core.audio

import org.junit.Assert.*
import org.junit.Test

class ReadPositionTest {
    @Test fun packetsFollowEachOtherAndOverlapsAreDropped() {
        val position = ReadPosition(0)
        assertTrue(position.begin(500, 48000, earlier = true))
        assertEquals("A gap at the start is kept as silence", 0L, position.count)
        position.read(500, 1024)
        position.passed(1524)
        assertEquals(1524L, position.next)
        assertEquals(24, position.skip(1500, 1024))
        assertEquals("No more than the packet", 1024, position.skip(0, 1024))
        assertEquals(0, position.skip(2000, 1024))
    }

    @Test fun aResumeThatLandedTooLateSeeksEarlierWhileItCan() {
        val needed = firstNeededFrame(48000, 32_000)
        val position = ReadPosition(32_000)
        assertFalse(position.begin(needed + 1, 48000, earlier = true))
        position.restart()
        assertTrue(position.begin(needed, 48000, earlier = true))
        assertEquals("A resume counts what it seeks over", needed, position.count)

        val origin = ReadPosition(32_000)
        assertTrue(origin.begin(needed + 1, 48000, earlier = false))
        assertEquals("The file starts with a gap", 0L, origin.count)
    }

    @Test fun aRestartKeepsWhatWasPassedOn() {
        val position = ReadPosition(32_000)
        position.begin(48_000, 48000, earlier = true)
        position.read(48_000, 1024)
        position.restart()
        assertNull(position.next)
        assertEquals("Nothing was passed on yet", 0L, position.count)

        position.begin(48_000, 48000, earlier = true)
        position.read(48_000, 1024)
        position.passed(49_024)
        position.restart()
        assertNull(position.next)
        assertTrue(position.begin(48_000, 48000, earlier = true))
        assertEquals("The new decoder starts before the end of the audio", 49_024L, position.count)
        assertEquals(1024, position.skip(48_000, 1024))
        assertEquals(0, position.skip(49_024, 1024))
    }
}
