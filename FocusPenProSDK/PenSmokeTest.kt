package com.example.penkeylogger

import io.github.milcloline.focuspen.FocusPenSdk

import android.app.Activity
import android.content.Intent
import android.util.Log
import android.view.KeyEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * FocusPenSdk.kt 単体の実機スモークテスト。
 * Java プロトタイプ（MainActivity）とは独立に、Kotlin SDK だけで
 * 「BLE 接続 → エンジンバインド → 登録 → TouchFilm/Posture 有効化 → ジェスチャ受信」
 * を通し、仕様書どおりに外部アプリへ持ち出して動くことを検証する。
 */
object PenSmokeTest {
    private const val TAG = "PenSmoke"

    private var pen: FocusPenSdk? = null

    /** 振動パターンプローブ中の id（-1 = プローブ外）。onRawFe12Frame の ACK 記録用 */
    @Volatile private var probePending: Int = -1

    @JvmStatic
    fun start(activity: Activity): FocusPenSdk {
        pen?.let { return it }   // Activity 再生成時にインスタンスを重複させない
        val sdk = FocusPenSdk(activity, object : FocusPenSdk.Listener {
            override fun onPenConnected() { Log.d(TAG, "① BLE ready") }
            override fun onPenDisconnected() { Log.d(TAG, "① BLE disconnected") }
            override fun onSqueeze(down: Boolean) { Log.d(TAG, "① fe12 squeeze down=$down") }
            override fun onHoverProximity() { Log.d(TAG, "① fe12 hover") }
            override fun onBattery(levelPercent: Int) { Log.d(TAG, "① battery=$levelPercent%") }
            override fun onInitComplete(okCount: Int, total: Int) {
                Log.d(TAG, "① init $okCount/$total")
            }
            override fun onPenError(status: Int, message: String) {
                Log.w(TAG, "① error status=$status $message")
            }
            override fun onRawFe12Frame(raw: ByteArray) {
                // ACK 等を観察（間引きなし）
                val b0 = raw[0].toInt() and 0xFF
                if (b0 == 0x81) Log.d(TAG, "① version ACK: ${raw.joinToString(" ") { "%02X".format(it) }}")
                // ⑦ プローブ: 5E の期待 ACK（DE）を待ち受けて記録
                if (b0 == 0xDE && probePending >= 0) {
                    Log.d(TAG, "⑦ probe#$probePending → ACK %s".format(
                        raw.joinToString(" ") { "%02X".format(it) }))
                    probePending = -1
                }
                if (b0 == 0xD0) {
                    Log.d(TAG, "① raw fe12 D0: ${raw.joinToString(" ") { "%02X".format(it) }}")
                }
            }
            override fun onGestureEvent(code: Int, payload: ByteArray) {
                Log.d(TAG, "① onGestureEvent(code=0x%02X len=%d)".format(code, payload.size))
            }
            override fun onEngineBound() { Log.d(TAG, "② engine bound (登録+TouchFilm+Posture 完了)") }
            override fun onEngineEvent(type: Int, a: Int, b: Int) {
                Log.d(TAG, "② onChange(type=$type, a=$a, b=$b)")
            }
        })
        // ①: ペンを自動発見して接続（アドレスのハードコードなし）
        //    解決順: キャッシュ → Secure設定(miui_bluetooth_store_pen_address) → ボンディング → 接続中 → スキャン
        sdk.connectAuto { dev, how ->
            Log.d(TAG, "① pen resolved: ${dev?.address ?: "(not found)"} via $how")
        }
        // 設定キー確認（stylus_double_click_status / stylus_pinch_status）
        Log.d(TAG, "① stylus settings: double_click=" + sdk.stylusSetting(FocusPenSdk.StylusKey.DOUBLE_CLICK) +
                " pinch=" + sdk.stylusSetting(FocusPenSdk.StylusKey.PINCH) +
                " canWrite=" + sdk.canWriteStylusSettings())
        val (dc, pin) = sdk.gestureAssignments()
        Log.d(TAG, "① gesture assignment: double_tap=ID$dc pinch=ID$pin")
        sdk.observeStylusSettings { key, value ->
            Log.d(TAG, "① stylus setting changed: $key = $value")
        }
        sdk.bindEngine()           // ②: PencilEngine

        // ⑦ 挨動パターン確認テスト（実機体感済みの 3 パターンを順に送信）。
        //    HAPTIC_CLICK(0x03)=強い短い / HAPTIC_MEDIUM(0x04)=弱い長め /
        //    HAPTIC_SOFT_LONG(0x05)=弱い長め。他は ACK が返っても無反応。
        val h = android.os.Handler(android.os.Looper.getMainLooper())
        val haptics = listOf(
            "HAPTIC_CLICK(0x03)" to byteArrayOf(0x5E, 0x02, 0x03, 0x80.toByte()),
            "HAPTIC_MEDIUM(0x04)" to byteArrayOf(0x5E, 0x02, 0x04, 0x80.toByte()),
            "HAPTIC_SOFT_LONG(0x05)" to byteArrayOf(0x5E, 0x02, 0x05, 0x80.toByte()),
        )
        haptics.forEachIndexed { idx, (label, frame) ->
            val at = 25_000L + idx * 4_000L
            h.postDelayed({
                probePending = idx
                val ok = sdk.sendRawCommand(frame)
                Log.d(TAG, "⑦ HAPTIC[$idx] $label write=$ok")
            }, at)
            h.postDelayed({
                if (probePending == idx) {
                    Log.d(TAG, "⑦ HAPTIC[$idx] $label → ACK なし")
                    probePending = -1
                }
            }, at + 1_500L)
        }

        // ④: フォアグラウンドサービス（背面受信テンプレート）を起動
        try {
            activity.startForegroundService(Intent(activity, FocusPenService::class.java))
        } catch (e: Exception) {
            Log.w(TAG, "④ service start failed: ${e.message}")
        }
        // ⑤: Coroutine API 検証
        verifyCoroutineApi(sdk)

        pen = sdk
        return sdk
    }

    /** サービス等、Activity 以外からも同一インスタンスを取得（未初期化なら null） */
    @JvmStatic
    fun sdk(): FocusPenSdk? = pen

    /**
     * Coroutine API（suspend 関数）の実機検証。
     * 依存: kotlinx-coroutines-android（呼び出し側ランタイム。SDK 本体は suspendCancellableCoroutine を使用）
     */
    private fun verifyCoroutineApi(sdk: FocusPenSdk) {
        CoroutineScope(Dispatchers.Main).launch {
            try {
                val dev = sdk.resolvePen(8_000)
                Log.d(TAG, "⑤[suspend] resolvePen = ${dev?.address ?: "null"}")
                Log.d(TAG, "⑤[suspend] awaitConnected = ${sdk.awaitConnected(3_000)}")
                val init = sdk.runInit(25_000)
                Log.d(TAG, "⑤[suspend] runInit = ${init?.first ?: "?"}/${init?.second ?: "?"}")
                Log.d(TAG, "⑤[suspend] awaitGesture(SQUEEZE) 待ち（ペンを1回押し込んでください / 60s）")
                val g = sdk.awaitGesture(FocusPenSdk.Gesture.SQUEEZE, 60_000)
                Log.d(TAG, "⑤[suspend] awaitGesture(SQUEEZE) = ${g?.label ?: "timeout"}")
                Log.d(TAG, "⑤[suspend] coroutine API done")
            } catch (e: Throwable) {
                Log.e(TAG, "⑤[suspend] error: $e")
            }
        }
    }

    /** Activity.dispatchKeyEvent から呼ぶ（③: ジェスチャ） */
    @JvmStatic
    fun onKey(event: KeyEvent) {
        pen?.onKeyEvent(event)?.let {
            Log.d(TAG, "③ Gesture via KeyEvent: ${it.label}")
        }
    }
}
