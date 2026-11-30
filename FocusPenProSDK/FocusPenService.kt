package com.example.penkeylogger

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log

/**
 * フォアグラウンドサービスのテンプレート（FocusPenSdk 併用）。
 *
 * アプリが背面（HOME 押下後）でも **fe12 系 — squeeze / hover / バッテリ — と
 * PencilEngine callback** を受信し続けるための雛形。
 *
 * ★限界（SDK_SPEC §7 実測）: ジェスチャ（KeyEvent 経路）は自アプリのフォーカスが
 *   必要なため、背面にいると届かない。背面で確実に届くのは fe12 系・engine 系。
 *   → 背面用ロジックは Listener の onSqueeze / onHoverProximity / onEngineEvent に書く。
 *
 * ── ホストアプリへの移植手順 ──
 * 1. AndroidManifest:
 *    ```xml
 *    <uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
 *    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE" />
 *    <service android:name=".FocusPenService"
 *             android:exported="false"
 *             android:foregroundServiceType="connectedDevice" />
 *    ```
 * 2. 起動: `context.startForegroundService(Intent(context, FocusPenService::class.java))`
 *    （API 26+。startForeground() を 5 秒以内に呼ぶ必要がある → [startAsForeground]）
 * 3. **SDK インスタンスはアプリ内に 1 つだけ**。本アプリでは PenSmokeTest の
 *    シングルトンを再利用している。移植時は自分の holder（object …）に読み替えること。
 *    （2 つ作ると GATT 接続が二重になり競合する）
 * 4. 終了: `stopService(Intent(...))`（通知が消える）
 */
class FocusPenService : Service() {

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android 14+ の connectedDevice 型は BLUETOOTH_CONNECT の実行時許可が
        // 付与済みであることを要求する（未許可のまま startForeground すると SecurityException）
        if (!hasBluetoothConnect()) {
            Log.w(TAG, "BLUETOOTH_CONNECT 未許可 — connectedDevice 型の startForeground は拒否され得る")
        }
        startAsForeground()   // startForegroundService 後 5 秒以内に必須

        val sdk = PenSmokeTest.sdk() ?: run {
            Log.w(TAG, "SDK 未初期化（PenSmokeTest.start() を先に呼ぶ）→ 停止")
            stopSelf()
            return START_NOT_STICKY
        }
        Log.i(TAG, "service running: ble=${sdk.isBleConnected()} " +
                "double_tap=ID${sdk.gestureAssignments().first} pinch=ID${sdk.gestureAssignments().second}")

        // ── 背面でやりたいことをここに書く（例） ──
        // sdk.listener 経由で届くイベントを使う、必要なら Notification に変換する等。
        // （本テンプレートは既存 Listener のログ出力をそのまま使うため追加処理なし）
        return START_STICKY   // OS に殺されたら再起動を要求
    }

    /** バインド不要（startForegroundService のみで使う） */
    override fun onBind(intent: Intent?): android.os.IBinder? = null

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Focus Pen", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notif = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Focus Pen 接続中")
            .setContentText("ペン入力をバックグラウンドで受信しています")
            .setOngoing(true)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
            Log.i(TAG, "startForeground OK")
        } catch (e: SecurityException) {
            // BLUETOOTH_CONNECT / FOREGROUND_SERVICE_CONNECTED_DEVICE 不足など（API 34+）。
            // このまま放置すると 5 秒後に ForegroundServiceDidNotStartInTimeException で
            // 落ちるため、ここで自分を止める
            Log.e(TAG, "startForeground 失敗（実行時許可を確認）: ${e.message}")
            stopSelf()
        }
    }

    /** connectedDevice 型の FGS に必要な BLUETOOTH_CONNECT が付与済みか（API 30 以下は常に true） */
    private fun hasBluetoothConnect(): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        return checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    override fun onDestroy() {
        Log.i(TAG, "service stopped")
        super.onDestroy()
    }

    companion object {
        private const val TAG = "PenSvc"
        private const val CHANNEL_ID = "pen_bg"
        private const val NOTIF_ID = 1
    }
}
