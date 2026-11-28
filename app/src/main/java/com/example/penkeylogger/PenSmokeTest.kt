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
        val sdk = FocusPenSdk(activity, object : FocusPenSdk.Listener {
            override fun onPenConnected() { Log.d(TAG, "① BLE ready") }
            override fun onPenDisconnected() { Log.d(TAG, "① BLE disconnected") }
            override fun onSqueeze(down: Boolean) { Log.d(TAG, "① fe12 squeeze down=$down") }
            override fun onHoverProximity() { Log.d(TAG, "① fe12 hover") }
            override fun onBattery(levelPercent: Int) { Log.d(TAG, "① battery=$levelPercent%") }
            override fun onInitComplete(okCount: Int, total: Int) { Log.d(TAG, "① init $okCount/$total") }
            override fun onEngineBound() { Log.d(TAG, "② engine bound (登録+TouchFilm+Posture 完了)") }
            override fun onEngineEvent(type: Int, a: Int, b: Int) {
                Log.d(TAG, "② onChange(type=$type, a=$a, b=$b)")
            }
        })
        // ①: ペンを自動発見して接続（アドレスのハードコードなし）
        sdk.connectAuto { dev, how ->
            Log.d(TAG, "① pen resolved: ${dev?.address ?: "(not found)"} via $how")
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
