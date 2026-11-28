package com.example.penkeylogger

import android.app.Activity
import android.util.Log
import android.view.KeyEvent

/**
 * FocusPenSdk.kt 単体の実機スモークテスト。
 * Java プロトタイプ（MainActivity）とは独立に、Kotlin SDK だけで
 * 「BLE 接続 → エンジンバインド → 登録 → TouchFilm/Posture 有効化 → ジェスチャ受信」
 * を通し、仕様書どおりに外部アプリへ持ち出して動くことを検証する。
 */
object PenSmokeTest {
    private const val TAG = "PenSmoke"

    private var pen: FocusPenSdk? = null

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
        pen = sdk
        return sdk
    }

    /** Activity.dispatchKeyEvent から呼ぶ（③: ジェスチャ） */
    @JvmStatic
    fun onKey(event: KeyEvent) {
        pen?.onKeyEvent(event)?.let {
            Log.d(TAG, "③ Gesture via KeyEvent: ${it.label}")
        }
    }
}
