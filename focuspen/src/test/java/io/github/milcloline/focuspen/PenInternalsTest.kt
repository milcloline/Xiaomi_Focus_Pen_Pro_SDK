package io.github.milcloline.focuspen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * squeeze の二重配信抑止と init リトライのロジック（Android 非依存）。
 */
class PenInternalsTest {

    // ------------------------------------------------------------
    // SqueezeDeduplicator
    // ------------------------------------------------------------

    @Test
    fun `second squeeze inside the window is suppressed`() {
        var now = 0L
        val dedupe = SqueezeDeduplicator(
            windowNanos = TimeUnit.MILLISECONDS.toNanos(150),
            clock = { now },
        )

        assertTrue(dedupe.allow())
        now += TimeUnit.MILLISECONDS.toNanos(100)
        assertFalse(dedupe.allow())
        now += TimeUnit.MILLISECONDS.toNanos(50)
        assertTrue(dedupe.allow())
    }

    @Test
    fun `zero window never suppresses`() {
        val dedupe = SqueezeDeduplicator(windowNanos = 0, clock = { 0L })
        assertTrue(dedupe.allow())
        assertTrue(dedupe.allow())
    }

    // ------------------------------------------------------------
    // PenInitRunner
    // ------------------------------------------------------------

    @Test
    fun `all acknowledged commands are counted`() {
        val writes = ArrayList<ByteArray>()
        val runner = PenInitRunner(
            write = { writes += it; true },
            awaitAck = { _, _ -> true },
            sleepMs = {},
        )
        val seq = listOf(byteArrayOf(0x01), byteArrayOf(0x02), byteArrayOf(0x03))

        val result = runner.run(seq)

        assertEquals(PenInitRunner.Result(3, 3, null), result)
        assertEquals(3, writes.size)
    }

    @Test
    fun `missing ack is retried once before counting a failure`() {
        var attempts = 0
        val writes = ArrayList<ByteArray>()
        val runner = PenInitRunner(
            write = { writes += it; true },
            awaitAck = { _, _ -> ++attempts > 1 },   // 1 回目は ACK なし、2 回目で成功
            sleepMs = {},
        )

        val result = runner.run(listOf(byteArrayOf(0x52)))

        assertEquals(1, result.acked)
        assertNull(result.abortedAt)
        assertEquals(2, writes.size)   // 再送された
    }

    @Test
    fun `command that never acks is not counted`() {
        val runner = PenInitRunner(
            write = { true },
            awaitAck = { _, _ -> false },
            sleepMs = {},
            retriesPerCommand = 0,
        )

        val result = runner.run(listOf(byteArrayOf(0x30), byteArrayOf(0x31)))

        assertEquals(0, result.acked)
        assertEquals(2, result.total)
        assertNull(result.abortedAt)
    }

    @Test
    fun `write failure aborts at the current command`() {
        var writes = 0
        val runner = PenInitRunner(
            write = { ++writes <= 1 },
            awaitAck = { _, _ -> true },
            sleepMs = {},
        )

        val result = runner.run(listOf(byteArrayOf(0x01), byteArrayOf(0x02), byteArrayOf(0x03)))

        assertEquals(1, result.acked)
        assertEquals(1, result.abortedAt)
    }

    @Test
    fun `progress callback reports each attempt`() {
        val steps = ArrayList<Int>()
        val acked = ArrayList<Boolean>()
        val runner = PenInitRunner(
            write = { true },
            awaitAck = { _, _ -> true },
            sleepMs = {},
        )

        runner.run(listOf(byteArrayOf(0x01), byteArrayOf(0x02))) { step, _, ok ->
            steps += step
            acked += ok
        }

        assertEquals(listOf(1, 2), steps)
        assertEquals(listOf(true, true), acked)
    }
}
