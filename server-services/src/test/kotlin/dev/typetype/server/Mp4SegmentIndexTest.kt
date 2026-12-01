package dev.typetype.server

import dev.typetype.server.services.Mp4Segment
import dev.typetype.server.services.Mp4SegmentIndex
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer

class Mp4SegmentIndexTest {
    @Test
    fun `finds the end of the first segment after a version 0 sidx`() {
        val init = ByteArray(1000)
        val sidx = sidx(version = 0, firstOffset = 0, sizes = listOf(500_000, 600_000))
        val header = init + sidx

        assertEquals(1000L + sidx.size + 500_000 - 1, Mp4SegmentIndex.firstSegmentEnd(header, 1000))
    }

    @Test
    fun `adds the first offset of a version 1 sidx`() {
        val sidx = sidx(version = 1, firstOffset = 16, sizes = listOf(300_000))

        assertEquals(sidx.size + 16L + 300_000 - 1, Mp4SegmentIndex.firstSegmentEnd(sidx, 0))
    }

    @Test
    fun `lists every segment one after the other`() {
        val sidx = sidx(version = 0, firstOffset = 0, sizes = listOf(100, 200, 300))
        val start = sidx.size.toLong()

        assertEquals(
            listOf(start until start + 100, start + 100 until start + 300, start + 300 until start + 600),
            Mp4SegmentIndex.segments(sidx, 0),
        )
    }

    @Test
    fun `reads subsegment byte ranges and durations in timeline`() {
        val sidx = sidx(
            version = 0,
            firstOffset = 0,
            timescale = 16_000,
            entries = listOf(100 to 32_000, 200 to 8_000),
        )
        val header = ByteArray(50) + sidx
        val end = 50L + sidx.size

        assertEquals(
            listOf(
                Mp4Segment(end until end + 100, 2.0),
                Mp4Segment(end + 100 until end + 300, 0.5),
            ),
            Mp4SegmentIndex.timeline(header, 50),
        )
    }

    @Test
    fun `ignores anything that is not a complete sidx`() {
        val sidx = sidx(version = 0, firstOffset = 0, sizes = listOf(500_000))

        assertNull(Mp4SegmentIndex.firstSegmentEnd(ByteArray(64), 0))
        assertNull(Mp4SegmentIndex.firstSegmentEnd(sidx.copyOf(sidx.size - 4), 0))
        assertNull(Mp4SegmentIndex.firstSegmentEnd(sidx, 10_000))
    }

    private fun sidx(version: Int, firstOffset: Long, sizes: List<Int>): ByteArray =
        sidx(version = version, firstOffset = firstOffset, timescale = 1000, entries = sizes.map { it to 5000 })

    private fun sidx(
        version: Int,
        firstOffset: Long,
        timescale: Int,
        entries: List<Pair<Int, Int>>,
    ): ByteArray {
        val timing = if (version == 0) 8 else 16
        val size = 8 + 4 + 8 + timing + 4 + entries.size * 12
        val buffer = ByteBuffer.allocate(size)
        buffer.putInt(size).put("sidx".toByteArray())
        buffer.put(version.toByte()).put(ByteArray(3))
        buffer.putInt(1).putInt(timescale)
        if (version == 0) buffer.putInt(0).putInt(firstOffset.toInt()) else buffer.putLong(0).putLong(firstOffset)
        buffer.putShort(0).putShort(entries.size.toShort())
        entries.forEach { (bytes, duration) -> buffer.putInt(bytes).putInt(duration).putInt(0x90000000.toInt()) }
        return buffer.array()
    }
}
