package io.github.milcloline.focuspen.sample

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import io.github.milcloline.focuspen.FocusPenSdk

/**
 * 最小サンプル: 権限要求 → 自動発見して接続 → PencilEngine バインド → イベント表示。
 * Shizuku やベンダー設定は使わない。
 */
class SampleActivity : Activity() {

    private lateinit var status: TextView
    private var pen: FocusPenSdk? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        status = TextView(this).apply {
            textSize = 16f
            setPadding(48, 48, 48, 48)
        }
        setContentView(
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
                addView(status)
            },
        )
        requestPermissionOrStart()
    }

    private fun requestPermissionOrStart() {
        if (Build.VERSION.SDK_INT >= 31 &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), REQUEST_CONNECT)
            return
        }
        start()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_CONNECT) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            start()
        } else {
            log("BLUETOOTH_CONNECT が拒否されました")
        }
    }

    private fun start() {
        if (pen != null) return
        val sdk = FocusPenSdk(this, object : FocusPenSdk.ListenerAdapter() {
            override fun onPenConnected() = log("接続しました（notify 購読完了）")
            override fun onPenDisconnected() = log("切断しました")
            override fun onBattery(levelPercent: Int) = log("バッテリ $levelPercent%")
            override fun onPenError(status: Int, message: String) = log("エラー $status: $message")
        })
        sdk.logLevel = FocusPenSdk.LogLevel.INFO
        pen = sdk
        sdk.connectAuto()
        sdk.bindEngine()
        log("ペンを自動発見しています…")
    }

    // 押し込みは KeyEvent（TouchFilm + フォアグラウンド）を本体にする（既定の squeezeSource）
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        pen?.onKeyEvent(event)?.let { gesture ->
            if (gesture == FocusPenSdk.Gesture.SQUEEZE) log("押し込み（KeyEvent）")
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        pen?.close()
        pen = null
        super.onDestroy()
    }

    private fun log(message: String) {
        status.append(if (status.text.isEmpty()) message else "\n$message")
    }

    private companion object {
        const val REQUEST_CONNECT = 1
    }
}
