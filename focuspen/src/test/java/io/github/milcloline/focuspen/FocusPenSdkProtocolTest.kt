package io.github.milcloline.focuspen

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * FocusPenSdk の Android 非依存部分（プロトコル定数・判定ロジック）のユニットテスト。
 *
 * 実機で実測した値（SDK_SPEC.md §4-2 / §4-3 / §6-2 / §5-6）を固定し、
 * リファクタや定数変更で無言に壊れないようにする。
 */
class FocusPenSdkProtocolTest {

    // ------------------------------------------------------------
    // §4-2 ACK ルール: 先頭バイト = コマンド先頭バイト | 0x80
    // ------------------------------------------------------------

    @Test
    fun `ack byte is command first byte with 0x80 set`() {
        assertEquals(0xD2, PenProtocol.ackByteFor(0x52))
        assertEquals(0x80, PenProtocol.ackByteFor(0x00))
        assertEquals(0xB0, PenProtocol.ackByteFor(0x30))
        assertEquals(0xB1, PenProtocol.ackByteFor(0x31))
        assertEquals(0xB3, PenProtocol.ackByteFor(0x33))
        assertEquals(0xDB, PenProtocol.ackByteFor(0x5B))
        assertEquals(0xE1, PenProtocol.ackByteFor(0x61))
    }

    @Test
    fun `ack matching uses only the first byte`() {
        assertTrue(PenProtocol.isAckFor(0x52, byteArrayOf(0xD2.toByte(), 0x01, 0x01)))
        assertTrue(PenProtocol.isAckFor(0x5B, byteArrayOf(0xDB.toByte(), 0x01, 0x01)))
        assertTrue(PenProtocol.isAckFor(0x30, byteArrayOf(0xB0.toByte(), 0x00)))
    }

    @Test
    fun `event frames are not acks`() {
        // 0x53 = squeeze（通常イベント）、0xE2 = hover。ACK として扱ってはいけない
        assertFalse(PenProtocol.isAckFor(0x52, byteArrayOf(0x53, 0x01, 0x01)))
        assertFalse(PenProtocol.isAckFor(0x52, byteArrayOf(0xE2.toByte(), 0x00)))
        assertFalse(PenProtocol.isAckFor(0x00, ByteArray(0)))
    }

    // ------------------------------------------------------------
    // §6-2 ジェスチャ ↔ スキャンコード / キーコード
    // ------------------------------------------------------------

    @Test
    fun `scan codes map to the measured gestures`() {
        assertEquals(FocusPenSdk.Gesture.SQUEEZE, FocusPenSdk.Gesture.fromScanCode(189))
        assertEquals(FocusPenSdk.Gesture.DOUBLE_TAP, FocusPenSdk.Gesture.fromScanCode(96))
        assertEquals(FocusPenSdk.Gesture.SWIPE_UP, FocusPenSdk.Gesture.fromScanCode(73))
        assertEquals(FocusPenSdk.Gesture.SWIPE_DOWN, FocusPenSdk.Gesture.fromScanCode(81))
    }

    @Test
    fun `unknown scan codes are not treated as pen gestures`() {
        assertNull(FocusPenSdk.Gesture.fromScanCode(0))
        assertNull(FocusPenSdk.Gesture.fromScanCode(30))   // KEY_A
        assertNull(FocusPenSdk.Gesture.fromScanCode(-1))
    }

    @Test
    fun `keyCode fallback table matches the scan table`() {
        assertEquals(
            FocusPenSdk.Gesture.SQUEEZE,
            FocusPenSdk.Gesture.fromKeyCode(android.view.KeyEvent.KEYCODE_BUTTON_7),
        )
        assertEquals(
            FocusPenSdk.Gesture.DOUBLE_TAP,
            FocusPenSdk.Gesture.fromKeyCode(android.view.KeyEvent.KEYCODE_BUTTON_8),
        )
        assertEquals(
            FocusPenSdk.Gesture.SWIPE_UP,
            FocusPenSdk.Gesture.fromKeyCode(android.view.KeyEvent.KEYCODE_BUTTON_9),
        )
        assertEquals(
            FocusPenSdk.Gesture.SWIPE_DOWN,
            FocusPenSdk.Gesture.fromKeyCode(android.view.KeyEvent.KEYCODE_BUTTON_10),
        )
        assertNull(FocusPenSdk.Gesture.fromKeyCode(android.view.KeyEvent.KEYCODE_A))
    }

    // ------------------------------------------------------------
    // §4-3 init シーケンス（20 コマンド）
    // ------------------------------------------------------------

    private val session = byteArrayOf(0xAB.toByte(), 0xCD.toByte(), 0x12, 0x34)

    @Test
    fun `init sequence has 20 commands and measured first and last`() {
        val seq = PenInitSequence.build(session)
        assertEquals(20, seq.size)
        assertArrayEquals(byteArrayOf(0x52, 0x00), seq.first())
        assertArrayEquals(byteArrayOf(0x5B, 0x01, 0x01), seq.last())
    }

    @Test
    fun `session id is injected into both registration commands`() {
        val seq = PenInitSequence.build(session)
        // #8: 3108 00 03 [session] 2800
        assertArrayEquals(
            byteArrayOf(0x31, 0x08, 0x00, 0x03, 0xAB.toByte(), 0xCD.toByte(), 0x12, 0x34, 0x28, 0x00),
            seq[7],
        )
        // #12: 3108 01 03 [session] 2800
        assertArrayEquals(
            byteArrayOf(0x31, 0x08, 0x01, 0x03, 0xAB.toByte(), 0xCD.toByte(), 0x12, 0x34, 0x28, 0x00),
            seq[11],
        )
    }

    @Test
    fun `fixed init payloads are unchanged`() {
        val seq = PenInitSequence.build(session)
        // #7 / #11 の設定ブロブは slot ごとに 1 バイトだけ異なる
        assertEquals(32, seq[6].size)
        assertEquals(32, seq[10].size)
        assertEquals(0x00, seq[6][9].toInt())
        assertEquals(0x01, seq[10][9].toInt())
        // #14 確定コマンド
        assertArrayEquals(
            byteArrayOf(0x33, 0x04, 0x6B, 0x07, 0xFC.toByte(), 0xDA.toByte()),
            seq[13],
        )
    }

    @Test
    fun `init sequence rejects a session id of the wrong length`() {
        try {
            PenInitSequence.build(byteArrayOf(0x01, 0x02, 0x03))
            throw AssertionError("require() should have thrown")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("session"))
        }
    }

    // ------------------------------------------------------------
    // §5-6 スタイラス設定の書き込み可否
    // ------------------------------------------------------------

    @Test
    fun `assignment keys accept only function ids 0 to 5`() {
        val pinch = FocusPenSdk.StylusKey.PINCH
        assertEquals(StylusWriteRules.Result.OK, StylusWriteRules.check(pinch, 3, false))
        assertEquals(StylusWriteRules.Result.OK, StylusWriteRules.check(pinch, 0, true))
        assertEquals(StylusWriteRules.Result.BLOCKED_ZERO, StylusWriteRules.check(pinch, 0, false))
        assertEquals(StylusWriteRules.Result.OUT_OF_RANGE, StylusWriteRules.check(pinch, 6, false))
        assertEquals(StylusWriteRules.Result.OUT_OF_RANGE, StylusWriteRules.check(pinch, -1, false))
    }

    @Test
    fun `read only settings cannot be written`() {
        assertEquals(
            StylusWriteRules.Result.UNKNOWN_KEY,
            StylusWriteRules.check(FocusPenSdk.StylusKey.HALL_STATUS, 1, false),
        )
        assertEquals(
            StylusWriteRules.Result.UNKNOWN_KEY,
            StylusWriteRules.check(FocusPenSdk.StylusKey.ENGINE_VERSION, 1, false),
        )
        assertEquals(
            StylusWriteRules.Result.UNKNOWN_KEY,
            StylusWriteRules.check("some_random_system_key", 1, false),
        )
        assertFalse(StylusWriteRules.WRITABLE_KEYS.contains(FocusPenSdk.StylusKey.ENGINE_VERSION))
        assertFalse(StylusWriteRules.WRITABLE_KEYS.contains(FocusPenSdk.StylusKey.HALL_STATUS))
    }

    @Test
    fun `non assignment keys are writable without a function id range check`() {
        assertEquals(
            StylusWriteRules.Result.OK,
            StylusWriteRules.check(FocusPenSdk.StylusKey.HOVER_ENABLE, 0, false),
        )
        assertEquals(
            StylusWriteRules.Result.OK,
            StylusWriteRules.check(FocusPenSdk.StylusKey.QUICK_NOTE_SCREEN_OFF, 1, false),
        )
    }

    // ------------------------------------------------------------
    // §4-0 ペン名の判定（自動発見）
    // ------------------------------------------------------------

    @Test
    fun `pen names are matched case insensitively`() {
        assertTrue(isFocusPenName("Focus Pen Pro"))
        assertTrue(isFocusPenName("xiaomi FOCUS PEN"))
        assertFalse(isFocusPenName("Keyboard"))
        assertFalse(isFocusPenName(""))
        assertFalse(isFocusPenName(null))
    }
}
