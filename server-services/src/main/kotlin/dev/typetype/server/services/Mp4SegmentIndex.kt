package dev.typetype.server.services

import java.nio.ByteBuffer

data class Mp4Segment(val range: LongRange, val seconds: Double)

object Mp4SegmentIndex {
    fun firstSegmentEnd(header: ByteArray, indexStart: Long): Long? = segments(header, indexStart)?.first()?.last

    fun segments(header: ByteArray, indexStart: Long): List<LongRange>? =
        timeline(header, indexStart)?.map { it.range }

    fun timeline(header: ByteArray, indexStart: Long): List<Mp4Segment>? {
        if (indexStart < 0 || indexStart + BOX_HEADER > header.size) return null
        val box = ByteBuffer.wrap(header, indexStart.toInt(), header.size - indexStart.toInt())
        val boxSize = box.int.toLong() and 0xffffffffL
        if (box.int != SIDX) return null
        if (boxSize < BOX_HEADER || indexStart + boxSize > header.size) return null
        if (box.remaining() < 12) return null
        val version = box.get().toInt()
        box.position(box.position() + 3 + 4)
        val timescale = box.int.toLong() and 0xffffffffL
        val firstOffset = if (version == 0) {
            if (box.remaining() < 8) return null
            box.int
            box.int.toLong() and 0xffffffffL
        } else {
            if (box.remaining() < 16) return null
            box.long
            box.long
        }
        if (box.remaining() < 4) return null
        box.short
        val referenceCount = box.short.toInt() and 0xffff
        if (referenceCount == 0 || firstOffset < 0 || box.remaining() < referenceCount * REFERENCE_BYTES) return null
        var start = indexStart + boxSize + firstOffset
        val segments = ArrayList<Mp4Segment>(referenceCount)
        repeat(referenceCount) {
            val reference = box.int
            if (reference <= 0) return null
            val duration = box.int.toLong() and 0xffffffffL
            box.int
            val size = reference.toLong()
            val seconds = if (timescale > 0L) duration.toDouble() / timescale.toDouble() else 0.0
            segments += Mp4Segment(start until start + size, seconds)
            start += size
        }
        return segments
    }

    private const val BOX_HEADER = 8
    private const val REFERENCE_BYTES = 12
    private const val SIDX = 0x73696478
}
