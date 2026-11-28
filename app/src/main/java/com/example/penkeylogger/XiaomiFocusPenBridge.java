package com.example.penkeylogger;

import android.bluetooth.*;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Xiaomi Focus Pen Pro BLE Bridge
 *
 * 取得できるもの（root不要・Miui SDK不要・Mi Canvas不要）:
 *   - ホバー近接検知（E2イベント）
 *   - ボタン押下/離し（53イベント）
 *   - バッテリ残量（標準2A19）
 *   - 振動フィードバック出力（5Eコマンド）
 *
 * 使い方:
 *   XiaomiFocusPenBridge pen = new XiaomiFocusPenBridge(ctx, listener);
 *   pen.connect("28:CE:15:2B:CF:20");
 *   pen.vibrate(XiaomiFocusPenBridge.HAPTIC_CLICK);
 */
public class XiaomiFocusPenBridge {
    private static final String TAG = "PenBridge";

    // ---- GATT UUIDs ----
    private static final UUID SVC_FE10 = uuid("0000fe10-aa6c-462a-964a-7f2ed5b3e512");
    private static final UUID CHR_FE11 = uuid("0000fe11-aa6c-462a-964a-7f2ed5b3e512"); // CMD
    private static final UUID CHR_FE12 = uuid("0000fe12-aa6c-462a-964a-7f2ed5b3e512"); // EVT
    private static final UUID SVC_BAT  = uuid("0000180f-0000-1000-8000-00805f9b34fb");
    private static final UUID CHR_BAT  = uuid("00002a19-0000-1000-8000-00805f9b34fb");
    private static final UUID CCCD     = uuid("00002902-0000-1000-8000-00805f9b34fb");

    // ---- fe12 イベントコード ----
    private static final byte EVT_BTN   = 0x53;            // 押し込み（squeeze）
    private static final byte EVT_HOVER = (byte) 0xE2;     // ホバー近接
    private static final byte EVT_GEST_START = (byte) 0xDE; // ジェスチャ検知開始
    private static final byte EVT_GEST_EXEC  = (byte) 0xD0; // ジェスチャ実行（スワイプ確定）
    private static final byte EVT_IMU   = 0x32;            // 0x0032 IMUストリーム（20B/50Hz）

    // ---- ハプティクスパターン ----
    public static final byte HAPTIC_CLICK  = 0x03;
    public static final byte HAPTIC_MEDIUM = 0x04;

    // ---- コールバック ----
    public interface Listener {
        void onPenConnected();
        void onPenDisconnected();
        void onHoverProximity();           // ペンが画面に接近
        void onButtonPressed();            // 押し込み検知（squeeze）
        void onButtonReleased();           // 押し込み解除
        void onBatteryLevel(int percent);  // バッテリ残量

        /** 0x0032 IMU フレーム（50Hz）。axes はヘッダ2B後の int16 LE 列 */
        default void onImuFrame(short[] axes, byte[] raw) {}
        /** ジェスチャ検知 (0xDE=開始 / 0xD0=実行) */
        default void onGestureEvent(int code, byte[] payload) {}
    }

    private final Context ctx;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());

    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic cmdChar;
    private volatile boolean connected;
    private final List<BluetoothGattCharacteristic> notifyQueue = new ArrayList<>();
    private int notifyIndex = 0;

    /** fe12 に届いた ACK フレームの受け渡し（init シーケンスの応答待ちに使用） */
    private final java.util.concurrent.ArrayBlockingQueue<byte[]> ackQueue =
        new java.util.concurrent.ArrayBlockingQueue<>(32);
    private long lastUnknownLog = 0;

    public XiaomiFocusPenBridge(Context ctx, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.listener = listener;
    }

    // ==================== 公開API ====================

    /** ペンに接続（autoConnect=true で切断後も自動再接続） */
    public void connect(String address) {
        BluetoothManager mgr = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = mgr != null ? mgr.getAdapter() : null;
        if (adapter == null) {
            Log.e(TAG, "Bluetooth adapter が利用できません（Bluetooth OFF?）");
            return;
        }
        try {
            BluetoothDevice dev = adapter.getRemoteDevice(address);
            gatt = dev.connectGatt(ctx, true, gattCb, BluetoothDevice.TRANSPORT_LE);
            Log.i(TAG, "Connecting to " + address);
        } catch (IllegalArgumentException e) {
            // 形式の違う MAC アドレスを渡すと getRemoteDevice が例外を投げる
            Log.e(TAG, "不正なアドレス " + address + ": " + e.getMessage());
            gatt = null;
        } catch (SecurityException e) {
            // BLUETOOTH_CONNECT 未許可（Android 12+）
            Log.e(TAG, "BLUETOOTH_CONNECT 権限なし: " + e.getMessage());
            gatt = null;
        }
    }

    public void disconnect() {
        BluetoothGatt g = gatt;
        gatt = null;
        cmdChar = null;
        notifyQueue.clear();
        notifyIndex = 0;
        connected = false;
        if (g != null) {
            try {
                g.disconnect();
                g.close();
            } catch (SecurityException e) {
                Log.e(TAG, "disconnect 失敗: " + e.getMessage());
            }
        }
    }

    public boolean isConnected() { return connected; }

    /** ペンを振動させる */
    public void vibrate(byte pattern) {
        writeCmd(new byte[]{0x5E, 0x02, pattern, (byte) 0x80});
    }

    /** 0x0032 IMU/ジェスチャストリームの有効化（`5B0101` / `5B0100`） */
    public void enableImuStream(boolean on) {
        writeCmd(new byte[]{0x5B, 0x01, (byte) (on ? 0x01 : 0x00)});
    }

    // ==================== init シーケンス（info.md §3-2 の 20 コマンド） ====================

    /** ACK ルール: 先頭バイトが「コマンド先頭バイト | 0x80」（52→D2, 30→B0, 5B→DB …） */
    private static byte[][] buildInitSeq(byte[] session) {
        return new byte[][]{
            {0x52, 0x00},
            {0x00, 0x00},
            {0x01, 0x00},
            {0x02, 0x00},
            {0x03, 0x00},
            {0x04, 0x00},
            hex("301EA4C3BE0DF9F00300A01E3E171A041A0300000D680000052800000D68F401"),
            new byte[]{0x31, 0x08, 0x00, 0x03,
                       session[0], session[1], session[2], session[3], 0x28, 0x00},
            hex("3203002800"),
            {0x04, 0x00},
            hex("301EA4C3BE0DF9F00301A01E3E171A041A0100000D680000052800000D68F401"),
            new byte[]{0x31, 0x08, 0x01, 0x03,
                       session[0], session[1], session[2], session[3], 0x28, 0x00},
            hex("3203012800"),
            hex("33046B07FCDA"),
            {0x51, 0x01, 0x01},
            {0x5F, 0x01, 0x01},
            {0x5A, 0x01, 0x03},
            {0x5C, 0x04, 0x01, (byte) 0xC2, 0x01, 0x2C},
            {0x61, 0x01, 0x01},
            {0x5B, 0x01, 0x01},   // 最後: IMU/ジェスチャストリーム有効化
        };
    }

    private static byte[] hex(String s) {
        int n = s.length() / 2;
        byte[] out = new byte[n];
        for (int i = 0; i < n; i++) {
            out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    /**
     * 20 コマンドの init シーケンスをバックグラウンドで再生する。
     * 各コマンドの ACK（fe12）を待ってから次へ進む。
     *
     * @param onDone 全コマンド完了後に UI スレッドで呼ばれる（null 可）
     */
    public void runInitSequence(Runnable onDone) {
        // 独自セッションID（システムの 9B6FEF43 と衝突しない）で登録する。
        // ストリームは「セッションID単位のユニキャスト」の可能性があるため。
        final byte[] session = {(byte) 0xAB, (byte) 0xCD, 0x12, 0x34};
        final byte[][] seq = buildInitSeq(session);
        new Thread(() -> {
            ackQueue.clear();
            int ok = 0;
            for (int i = 0; i < seq.length; i++) {
                byte[] cmd = seq[i];
                ackQueue.clear();   // 前のコマンドで余ったフレームを捨てる
                writeCmd(cmd);
                boolean ack = waitAck(cmd[0], 1200);
                if (ack) ok++;
                Log.i(TAG, "init[" + (i + 1) + "/" + seq.length + "] "
                        + toHex(cmd) + " → ACK=" + ack);
                try { Thread.sleep(60); } catch (InterruptedException ignored) {}
            }
            final int okCount = ok;
            Log.i(TAG, "init done: " + okCount + "/" + seq.length + " ACKed"
                    + " session=" + toHex(session));
            if (onDone != null) post(onDone);
        }, "pen-init").start();
    }

    /** cmdFirst | 0x80 を先頭バイトに持つ fe12 フレームを最大 timeoutMs 待つ */
    private boolean waitAck(byte cmdFirst, long timeoutMs) {
        int want = (cmdFirst & 0xFF) | 0x80;
        long deadline = android.os.SystemClock.uptimeMillis() + timeoutMs;
        while (android.os.SystemClock.uptimeMillis() < deadline) {
            byte[] f = ackQueue.poll();
            if (f != null && f.length > 0 && (f[0] & 0xFF) == want) return true;
        }
        return false;
    }

    private static String toHex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02X", x));
        return sb.toString();
    }

    // ==================== 内部 ====================

    private void writeCmd(byte[] data) {
        if (cmdChar == null || gatt == null || !connected) return;
        try {
            cmdChar.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
            cmdChar.setValue(data);
            gatt.writeCharacteristic(cmdChar);
        } catch (SecurityException e) {
            // BLUETOOTH_CONNECT 未許可時にここで落ちる（以後の操作は無効化）
            Log.e(TAG, "writeCharacteristic 失敗: " + e.getMessage());
            connected = false;
        }
    }

    private void processNextNotify() {
        BluetoothGatt g = gatt;
        if (g == null) return; // 切断・close 後に走るのを防ぐ
        if (notifyIndex >= notifyQueue.size()) {
            connected = true;
            Log.i(TAG, "Pen bridge ready");
            post(() -> listener.onPenConnected());
            return;
        }
        BluetoothGattCharacteristic ch = notifyQueue.get(notifyIndex);
        try {
            g.setCharacteristicNotification(ch, true);
            BluetoothGattDescriptor d = ch.getDescriptor(CCCD);
            if (d != null) {
                d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                g.writeDescriptor(d); // onDescriptorWrite で次へ
            } else {
                notifyIndex++;
                processNextNotify();
            }
        } catch (SecurityException e) {
            Log.e(TAG, "notify 設定失敗: " + e.getMessage());
            connected = false;
        }
    }

    private void post(Runnable r) { main.post(r); }
    private static UUID uuid(String s) { return UUID.fromString(s); }

    // ==================== GATT Callback ====================

    private final BluetoothGattCallback gattCb = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                Log.i(TAG, "GATT connected");
                try {
                    g.requestMtu(517);
                } catch (SecurityException e) {
                    Log.e(TAG, "requestMtu 失敗: " + e.getMessage());
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                connected = false;
                Log.i(TAG, "GATT disconnected");
                post(() -> listener.onPenDisconnected());
            }
        }

        @Override
        public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
            Log.i(TAG, "MTU=" + mtu);
            notifyQueue.clear();
            notifyIndex = 0;
            try {
                g.discoverServices();
            } catch (SecurityException e) {
                Log.e(TAG, "discoverServices 失敗: " + e.getMessage());
            }
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.w(TAG, "discoverServices 失敗 status=" + status);
                return;
            }
            // 再接続時に積み残すと同じキャラが二重登録される
            notifyQueue.clear();
            notifyIndex = 0;
            // コマンドキャラ + イベントキャラ（fe10サービス）
            BluetoothGattService fe10 = g.getService(SVC_FE10);
            if (fe10 != null) {
                cmdChar = fe10.getCharacteristic(CHR_FE11);
                BluetoothGattCharacteristic evt = fe10.getCharacteristic(CHR_FE12);
                if (evt != null) notifyQueue.add(evt);
            }
            // バッテリ（標準サービス）
            BluetoothGattService bat = g.getService(SVC_BAT);
            if (bat != null) {
                BluetoothGattCharacteristic bc = bat.getCharacteristic(CHR_BAT);
                if (bc != null) notifyQueue.add(bc);
            }
            processNextNotify();
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            notifyIndex++;
            processNextNotify();
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch) {
            byte[] v = ch.getValue();
            if (v == null || v.length == 0) return;

            if (CHR_BAT.equals(ch.getUuid())) {
                int pct = v[0] & 0xFF;
                post(() -> listener.onBatteryLevel(pct));
                return;
            }

            if (CHR_FE12.equals(ch.getUuid())) {
                byte b0 = v[0];
                // ACK 形式（先頭バイトの 0x80 立ち）は init スレッドの待ちに渡す
                if ((b0 & 0x80) != 0) {
                    ackQueue.offer(v);
                }
                if (b0 == EVT_BTN && v.length >= 2) {
                    if (v[1] == 0x01) post(() -> listener.onButtonPressed());
                    else              post(() -> listener.onButtonReleased());
                } else if (b0 == EVT_HOVER) {
                    post(() -> listener.onHoverProximity());
                } else if (b0 == EVT_IMU && v.length >= 6) {
                    // ヘッダ2B + int16 LE 列（静止時 az≈0x1000=4096）
                    int n = Math.min(8, (v.length - 2) / 2);
                    short[] axes = new short[n];
                    for (int i = 0; i < n; i++) {
                        int o = 2 + i * 2;
                        axes[i] = (short) ((v[o] & 0xFF) | (v[o + 1] << 8));
                    }
                    post(() -> listener.onImuFrame(axes, v));
                } else if (b0 == EVT_GEST_START || b0 == EVT_GEST_EXEC) {
                    post(() -> listener.onGestureEvent(b0 & 0xFF, v));
                } else if ((b0 & 0x80) == 0) {
                    // 既知イベントでも ACK でもないフレーム（ストリーム等）を可視化する
                    long now = android.os.SystemClock.uptimeMillis();
                    if (now - lastUnknownLog > 1000) {
                        lastUnknownLog = now;
                        Log.i(TAG, "fe12 unknown[" + v.length + "B] " + toHex(v));
                    }
                }
                // ACK系（DB など）は無視
            }
        }
    };
}
