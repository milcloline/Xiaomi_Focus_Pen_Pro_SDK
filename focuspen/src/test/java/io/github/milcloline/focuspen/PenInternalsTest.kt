package io.github.milcloline.focuspen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 押し込みの配信元ポリシーと init リトライのロジック（Android 非依存）。
 */
class PenInternalsTest {

    // ------------------------------------------------------------
    // SqueezeRouting
    // ------------------------------------------------------------

    @Test
    fun `key event is the default squeeze source and BLE is ignored`() {
        assertFalse(SqueezeRouting.fromBle(SqueezeSource.KEY_EVENT))
        assertTrue(SqueezeRouting.fromKeyEvent(SqueezeSource.KEY_EVENT))
    }

    @Test
    fun `ble source ignores the key event path`() {
        assertTrue(SqueezeRouting.fromBle(SqueezeSource.BLE))
        assertFalse(SqueezeRouting.fromKeyEvent(SqueezeSource.BLE))
    }

    @Test
    fun `both keeps the pre-1_1_0 behaviour`() {
        assertTrue(SqueezeRouting.fromBle(SqueezeSource.BOTH))
        assertTrue(SqueezeRouting.fromKeyEvent(SqueezeSource.BOTH))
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
