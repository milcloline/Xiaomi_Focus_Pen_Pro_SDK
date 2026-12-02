package io.github.milcloline.focuspen

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * [PenGattLink]（接続状態遷移・購読順・書き込み直列化・ACK 照合）の JVM テスト。
 *
 * [FakeGattTransport] で実機の GATT コールバックと fe12 フレームを再生する。
 * 実測値（ACK 形式 `D2`/`B0`/`DB`、バージョン ACK `81 02 71 03`）は
 * FocusPenSdkProtocolTest と同じ前提。
 */
class PenGattLinkTest {

    private val fake = FakeGattTransport()
    private val recorder = Recorder()
    private val link = PenGattLink(fake, recorder)

    // ------------------------------------------------------------
    // 接続状態遷移
    // ------------------------------------------------------------

    @Test
    fun `connect discovery and subscription reach ready in the measured order`() {
        assertTrue(link.connect(ADDR))
        assertEquals(PenGattLink.State.CONNECTING, link.state)
        assertEquals(listOf("connect:$ADDR"), fake.calls.toList())

        fake.connected()
        assertEquals(PenGattLink.State.DISCOVERING, link.state)
        assertEquals("mtu:517", fake.calls.last())

        fake.mtuChanged()
        assertEquals("discover", fake.calls.last())

        fake.discovered()
        assertEquals(PenGattLink.State.SUBSCRIBING, link.state)
        // fe12（イベント）→ 電池 の順に CCCD を書く
        assertTrue(fake.calls.contains("notify:${PenUuids.CHR_FE12}:true"))
        assertEquals("descriptor:${PenUuids.CHR_FE12}", fake.calls.last())

        fake.descriptorWritten(PenUuids.CHR_FE12)
        assertTrue(fake.calls.contains("notify:${PenUuids.CHR_BAT}:true"))
        assertEquals("descriptor:${PenUuids.CHR_BAT}", fake.calls.last())
        assertEquals(PenGattLink.State.SUBSCRIBING, link.state)

        fake.descriptorWritten(PenUuids.CHR_BAT)
        assertEquals(PenGattLink.State.READY, link.state)
        assertTrue(link.isReady)
        assertEquals("ready", recorder.awaitEvent())
    }

    @Test
    fun `state changes are reported to the delegate in order`() {
        ready()
        assertEquals(
            listOf(
                PenGattLink.State.CONNECTING,
                PenGattLink.State.DISCOVERING,
                PenGattLink.State.SUBSCRIBING,
                PenGattLink.State.READY,
            ),
            recorder.states.toList(),
        )
        fake.disconnected()
        assertEquals(PenGattLink.State.IDLE, recorder.states.last())
    }

    @Test
    fun `mark disconnected from discovering returns to idle so connect can restart`() {
        assertTrue(link.connect(ADDR))
        fake.connected()
        assertEquals(PenGattLink.State.DISCOVERING, link.state)
        assertFalse(link.isReady)

        // BT OFF 相当: READY でなくても IDLE に戻す（READY のときだけ戻すと復旧できない）
        link.markDisconnected()
        assertEquals(PenGattLink.State.IDLE, link.state)

        // connect() の再入ガード（state != IDLE で早期 return）に引っかからず張り直せる
        assertTrue(link.connect(ADDR))
        assertEquals(PenGattLink.State.CONNECTING, link.state)
    }

    @Test
    fun `battery subscription is skipped when the battery service is absent`() {
        fake.services = PenGattServices(hasCommand = true, hasEvents = true, hasBattery = false)
        assertTrue(link.connect(ADDR))
        fake.connected()
        fake.mtuChanged()
        fake.discovered()

        fake.descriptorWritten(PenUuids.CHR_FE12)
        assertEquals(PenGattLink.State.READY, link.state)
        assertFalse(fake.calls.any { it.contains(PenUuids.CHR_BAT.toString()) })
    }

    @Test
    fun `failed mtu request falls through to service discovery immediately`() {
        fake.mtuResult = false
        assertTrue(link.connect(ADDR))
        fake.connected()

        // onMtuChanged を待たずに discoverServices へ進む（MTU はベストエフォート）
        assertEquals("discover", fake.calls.last())
    }

    @Test
    fun `missing mtu response falls through to service discovery after the timeout`() {
        val shortLink = PenGattLink(fake, Recorder(), mtuTimeoutMs = 100)
        assertTrue(shortLink.connect(ADDR))
        fake.connected()
        assertEquals("mtu:517", fake.calls.last())

        // onMtuChanged が来ないままタイムアウト → discover（固定 sleep ではなく条件をポーリング）
        assertTrue("discover after the mtu timeout", awaitUntil { fake.calls.last() == "discover" })
    }

    @Test
    fun `late mtu response after the timeout does not discover twice nor regress from ready`() {
        val shortLink = PenGattLink(fake, Recorder(), mtuTimeoutMs = 100)
        assertTrue(shortLink.connect(ADDR))
        fake.connected()
        assertEquals("mtu:517", fake.calls.last())

        // onMtuChanged が来ないままタイムアウト → discover
        assertTrue(
            "discover after the mtu timeout",
            awaitUntil { fake.calls.count { it == "discover" } == 1 },
        )

        // タイムアウト後に遅れて届いた onMtuChanged は discover をやり直さない
        fake.mtuChanged()
        assertEquals(1, fake.calls.count { it == "discover" })
        assertEquals(PenGattLink.State.DISCOVERING, shortLink.state)

        // discover が 1 回だけなので購読は通常どおり進み READY になる
        fake.discovered()
        fake.descriptorWritten(PenUuids.CHR_FE12)
        fake.descriptorWritten(PenUuids.CHR_BAT)
        assertEquals(PenGattLink.State.READY, shortLink.state)

        // READY 後の onMtuChanged も状態を後退させない
        fake.mtuChanged()
        assertEquals(PenGattLink.State.READY, shortLink.state)
        assertTrue(shortLink.isReady)
        assertEquals(1, fake.calls.count { it == "discover" })
    }

    @Test
    fun `missing pen service reports an error and never becomes ready`() {
        fake.services = PenGattServices(hasCommand = false, hasEvents = false, hasBattery = false)
        assertTrue(link.connect(ADDR))
        fake.connected()
        fake.mtuChanged()
        fake.discovered()

        val error = recorder.awaitError()
        assertNotNull(error)
        assertEquals(-1, error!!.first)
        assertEquals("pen GATT service not found (fe10/fe11/fe12)", error.second)
        assertFalse(link.isReady)
        assertEquals(PenGattLink.State.DISCOVERING, link.state)
    }

    @Test
    fun `descriptor write failure is reported instead of pretending to be ready`() {
        assertTrue(link.connect(ADDR))
        fake.connected()
        fake.mtuChanged()
        fake.discovered()
        fake.descriptorWritten(PenUuids.CHR_FE12, status = 4)

        val error = recorder.awaitError()
        assertNotNull(error)
        assertEquals(4, error!!.first)
        assertTrue(error.second.startsWith("notify subscribe failed ("))
        assertFalse(link.isReady)
    }

    @Test
    fun `fe12 descriptor rejection reports an error and never becomes ready`() {
        fake.descriptorRejected += PenUuids.CHR_FE12
        assertTrue(link.connect(ADDR))
        fake.connected()
        fake.mtuChanged()
        fake.discovered()
        // writeDescriptor(FE12) が false を返す（onDescriptorWrite は呼ばれない）

        val error = recorder.awaitError()
        assertNotNull(error)
        assertEquals(-1, error!!.first)
        assertEquals("notify subscribe rejected (${PenUuids.CHR_FE12})", error.second)
        assertFalse(link.isReady)
        assertEquals(PenGattLink.State.SUBSCRIBING, link.state)
    }

    @Test
    fun `battery descriptor rejection is skipped and the link still becomes ready`() {
        fake.descriptorRejected += PenUuids.CHR_BAT
        assertTrue(link.connect(ADDR))
        fake.connected()
        fake.mtuChanged()
        fake.discovered()
        fake.descriptorWritten(PenUuids.CHR_FE12)
        // writeDescriptor(BAT) が false でも電池は任意購読なので読み飛ばして READY になる

        assertEquals(PenGattLink.State.READY, link.state)
        assertTrue(link.isReady)
        assertEquals("ready", recorder.awaitEvent())
    }

    @Test
    fun `connection failure reports the GATT status`() {
        assertTrue(link.connect(ADDR))
        fake.connectFailed(133)

        val error = recorder.awaitError()
        assertNotNull(error)
        assertEquals(133, error!!.first)
        assertEquals("connect status=133", error.second)
        assertEquals(PenGattLink.State.IDLE, link.state)
    }

    @Test
    fun `disconnect reports status errors and fires onDisconnected`() {
        ready()
        fake.disconnected(status = 19)

        val error = recorder.awaitError()
        assertNotNull(error)
        assertEquals(19, error!!.first)
        assertEquals("disconnect status=19", error.second)
        assertEquals("disconnected", recorder.awaitEvent())
        assertFalse(link.isReady)
    }

    // ------------------------------------------------------------
    // 書き込み
    // ------------------------------------------------------------

    @Test
    fun `write is rejected before the link is ready`() {
        assertFalse(link.write(byteArrayOf(0x5E, 0x02, 0x03, 0x80.toByte())))
        assertTrue(fake.writes.isEmpty())
    }

    @Test
    fun `write reaches the command characteristic once ready`() {
        ready()
        val cmd = byteArrayOf(0x5E, 0x02, 0x03, 0x80.toByte())
        assertTrue(link.write(cmd))

        val written = recorder.awaitWrites(fake, 1).firstOrNull()
        assertNotNull(written)
        assertArrayEquals(cmd, written)
        assertTrue(fake.calls.contains("write:${PenUuids.CHR_FE11}"))
    }

    @Test
    fun `rejected write is reported`() {
        ready()
        fake.writeResult = false
        assertTrue(link.write(byteArrayOf(0x5E, 0x02, 0x03, 0x80.toByte())))

        val error = recorder.awaitError()
        assertNotNull(error)
        assertEquals(-1, error!!.first)
        assertEquals("writeCharacteristic rejected", error.second)
    }

    @Test
    fun `security exception during write marks the link not ready`() {
        ready()
        fake.writeThrows = true
        assertTrue(link.write(byteArrayOf(0x5E, 0x02, 0x03, 0x80.toByte())))

        val error = recorder.awaitError()
        assertNotNull(error)
        assertEquals("writeCharacteristic: denied", error!!.second)
        assertFalse(link.isReady)
    }

    // ------------------------------------------------------------
    // ACK 照合（実測フレームの再生）
    // ------------------------------------------------------------

    @Test
    fun `frame matching the awaited ack of a written command is detected`() {
        ready()
        assertTrue(link.write(byteArrayOf(0x5E, 0x02, 0x03, 0x80.toByte())))
        recorder.awaitWrites(fake, 1)   // 書き込みタスクが期待 ACK を設定するのを待つ

        // 実測: vibrate（0x5E）の期待 ACK は 0xDE（EVT_GEST_START と同バイト）
        assertTrue(link.consumeAwaitedAck(byteArrayOf(0xDE.toByte(), 0x00)))
        // 一致しないフレーム（ホバー E2 など）はイベントとして流してよい
        assertFalse(link.consumeAwaitedAck(byteArrayOf(0xE2.toByte(), 0x00)))
    }

    @Test
    fun `only the first frame matching the awaited ack is suppressed`() {
        ready()
        assertTrue(link.write(byteArrayOf(0x5E, 0x02, 0x03, 0x80.toByte())))
        recorder.awaitWrites(fake, 1)

        // vibrate 直後の ACK（実測 DE）は typed イベントから抑止される
        fake.notification(PenUuids.CHR_FE12, 0xDE, 0x00)
        // 一致した時点で窓は閉じるので、その後 1.2 秒以内の 2 個目の DE は配送される
        fake.notification(PenUuids.CHR_FE12, 0xDE, 0x00)

        assertEquals(2, recorder.frames.size)   // 生フレームは両方届く
        assertEquals(1, recorder.typedFrames.size)
        assertArrayEquals(byteArrayOf(0xDE.toByte(), 0x00), recorder.typedFrames[0])
    }

    @Test
    fun `awaited ack window expires so a later frame is not treated as the ack`() {
        val shortRecorder = Recorder()
        val shortLink = PenGattLink(fake, shortRecorder, ackEventWindowMs = 60)
        assertTrue(shortLink.connect(ADDR))
        fake.connected()
        fake.mtuChanged()
        fake.discovered()
        fake.descriptorWritten(PenUuids.CHR_FE12)
        fake.descriptorWritten(PenUuids.CHR_BAT)
        assertTrue(shortLink.isReady)

        assertTrue(shortLink.write(byteArrayOf(0x5E, 0x02, 0x03, 0x80.toByte())))
        shortRecorder.awaitWrites(fake, 1)
        // 窓の内側で一致すること自体は「frame matching the awaited ack …」が確認する。
        // ここでは窓を消費せずに、期限切れ後は ACK として扱わないことだけを見る。
        Thread.sleep(120)   // 窓（60ms）の期限切れ
        assertFalse(shortLink.consumeAwaitedAck(byteArrayOf(0xDE.toByte(), 0x00)))
    }

    @Test
    fun `queued ack is matched by the command first byte`() {
        ready()
        fake.notification(PenUuids.CHR_FE12, 0xD2, 0x02, 0x71, 0x03)

        assertTrue(link.awaitAck(0x52, 500))
        assertEquals(1, recorder.frames.size)
        assertArrayEquals(byteArrayOf(0xD2.toByte(), 0x02, 0x71, 0x03), recorder.frames[0])
    }

    @Test
    fun `ack for another command times out`() {
        ready()
        link.clearAcks()
        fake.notification(PenUuids.CHR_FE12, 0xDB, 0x00)

        assertFalse(link.awaitAck(0x52, 50))
    }

    @Test
    fun `version ack frame is replayed for the init command 0x01`() {
        ready()
        link.clearAcks()
        // 実測: cmd#3 `0100` への ACK は `81 02 71 03`
        fake.notification(PenUuids.CHR_FE12, 0x81, 0x02, 0x71, 0x03)

        assertTrue(link.awaitAck(0x01, 500))
    }

    @Test
    fun `init sequence can be replayed frame by frame`() {
        ready()
        val seq = PenInitSequence.build(byteArrayOf(0xAB.toByte(), 0xCD.toByte(), 0x12, 0x34))
        for (cmd in seq.take(6)) {
            link.clearAcks()
            fake.notification(PenUuids.CHR_FE12, (cmd[0].toInt() and 0xFF) or 0x80, 0x01)
            assertTrue("ACK for ${cmd[0]}", link.awaitAck(cmd[0], 500))
        }
    }

    @Test
    fun `ack queue overflow drops the oldest and keeps the newest ack`() {
        ready()
        // ACK 形式（0x80 立ち）のフレームでキュー（容量 32）を溢れさせる
        repeat(40) { fake.notification(PenUuids.CHR_FE12, 0x80, 0x00) }
        // 最後に来た本命の ACK（0x52 → D2）は取りこぼされない
        fake.notification(PenUuids.CHR_FE12, 0xD2, 0x01)
        assertTrue(link.awaitAck(0x52, 500))
    }

    @Test
    fun `battery notification is forwarded as a percentage`() {
        ready()
        fake.notification(PenUuids.CHR_BAT, 87)
        assertEquals(listOf(87), recorder.batteries.toList())
    }

    // ------------------------------------------------------------

    /** [condition] が真になるまで最大 [timeoutMs]、10ms 刻みで待つ（固定 sleep は遅いホストで落ちる） */
    private fun awaitUntil(timeoutMs: Long = 2_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }

    private fun ready() {
        assertTrue(link.connect(ADDR))
        fake.connected()
        fake.mtuChanged()
        fake.discovered()
        fake.descriptorWritten(PenUuids.CHR_FE12)
        fake.descriptorWritten(PenUuids.CHR_BAT)
        assertTrue(link.isReady)
        recorder.awaitEvent()
    }

    private class Recorder : PenGattLink.Delegate {
        val events = LinkedBlockingQueue<String>()
        val errors = CopyOnWriteArrayList<Pair<Int, String>>()
        val frames = CopyOnWriteArrayList<ByteArray>()
        /** isAck=false（typed イベントとして流れた）フレーム */
        val typedFrames = CopyOnWriteArrayList<ByteArray>()
        val batteries = CopyOnWriteArrayList<Int>()
        val states = CopyOnWriteArrayList<PenGattLink.State>()

        override fun onReady() {
            events += "ready"
        }

        override fun onDisconnected() {
            events += "disconnected"
        }

        override fun onFrame(value: ByteArray, isAck: Boolean) {
            frames += value
            if (!isAck) typedFrames += value
        }

        override fun onBattery(levelPercent: Int) {
            batteries += levelPercent
        }

        override fun onError(status: Int, message: String) {
            errors += status to message
        }

        override fun onStateChanged(state: PenGattLink.State) {
            states += state
        }

        fun awaitEvent(timeoutMs: Long = 2_000): String? =
            events.poll(timeoutMs, TimeUnit.MILLISECONDS)

        fun awaitError(timeoutMs: Long = 2_000): Pair<Int, String>? =
            awaitValue(errors, timeoutMs)

        fun awaitWrites(fake: FakeGattTransport, count: Int, timeoutMs: Long = 2_000): List<ByteArray> {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline && fake.writes.size < count) {
                Thread.sleep(5)
            }
            return fake.writes.toList()
        }

        private fun <T> awaitValue(values: List<T>, timeoutMs: Long): T? {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                values.firstOrNull()?.let { return it }
                Thread.sleep(5)
            }
            return values.firstOrNull()
        }
    }

    private companion object {
        /** テスト用のダミーアドレス（有効な MAC 形式。実機のアドレスは載せない） */
        const val ADDR = "00:11:22:33:44:55"
    }
}
