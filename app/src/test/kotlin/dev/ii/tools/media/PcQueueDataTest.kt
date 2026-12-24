package dev.ii.tools.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PcQueueDataTest {
    private fun rows(ids: IntRange) = ids.map { QueueTrack("u$it", "Song $it", "", 0, "") }

    /** Rows 10..14 of a queue of 40, playing row 12. */
    private val queue = PcQueueData(index = 12, total = 40, start = 10, more = false, items = rows(10..14))

    @Test
    fun `current and next count from the start of the window`() {
        assertEquals("u12", queue.current?.id)
        assertEquals("u13", queue.next?.id)
        assertEquals(25, queue.beyond)
    }

    @Test
    fun `choosing a row moves the index within the whole queue`() {
        val chosen = queue.playing("u14")
        assertEquals(14, chosen?.index)
        assertEquals("u14", chosen?.current?.id)
        assertNull(chosen?.next)
        assertNull(queue.playing("gone"))
    }

    @Test
    fun `nothing playing has no current row`() {
        val idle = PcQueueData(index = -1, total = 2, start = 0, more = false, items = rows(0..1))
        assertNull(idle.current)
        assertEquals("u0", idle.next?.id)
    }
}
