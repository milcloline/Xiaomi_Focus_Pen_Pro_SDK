@file:Suppress("DEPRECATION")

package com.example.penkeylogger

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue

/**
 * FocusPenSdk — Xiaomi Focus Pen Pro 統合SDK（受信〜送信の全機能を1ファイルに集約）
 *
 * ▼できること（root不要 / Miui SDK不要 / Mi Canvas不要）
 *  1. BLE 直接制御     : 接続・完全init(20コマンド)・イベント受信・振動送信・バッテリ
 *  2. ジェスチャ受信   : KeyEvent スキャンコード判別（押し込み/スワイプ/ダブルタップ）
 *  3. PencilEngine 制御: バインド・リスナー登録・機能トグル(TouchFilm/Posture/ColorPick)
 *                        ・onChange コールバック受信
 *
 * ▼必須セットアップ（詳細は SDK_SPEC.md）
 *  - Manifest: BLUETOOTH_CONNECT (API31+) / BLUETOOTH (〜API30)
 *  - Manifest: `<queries>` に "com.xiaomi.touchservice" を追加
 *
 * ▼最小の使い方
 * ```kotlin
 * val pen = FocusPenSdk(context, object : FocusPenSdk.Listener {})
 * pen.connect("28:CE:15:2B:CF:20")
 * pen.bindEngine()   // 登録 + TouchFilm/Posture 有効化まで自動
 *
 * // Activity で:
 * override fun dispatchKeyEvent(e: KeyEvent): Boolean {
 *     pen.onKeyEvent(e)?.let { g -> /* g = SQUEEZE / SWIPE_UP / … */ }
 *     return super.dispatchKeyEvent(e)
 * }
 * ```
 *
 * ※IMU(0x0032)ストリームはシステムの HOGP リンク専用のため通常アプリには届かない
 *   （init 20コマンド完全再生・独自セッションID登録でも不変 → SDK_SPEC.md §7）
 */
class FocusPenSdk(
    context: Context,
    private val listener: Listener,
) {

    // ============================================================
    // Listener
    // ============================================================

    interface Listener {
        /** GATT 接続が確立し、notify 購読が完了した */
        fun onPenConnected() {}
        fun onPenDisconnected() {}
        /** ペンが画面に接近（fe12 `E2`） */
        fun onHoverProximity() {}
        /** 押し込み（squeeze）の押下/解放（fe12 `53 01 01/00`） */
        fun onSqueeze(down: Boolean) {}
        /** ベンダージェスチャイベント（fe12 `DE`=検知開始, `D0`=スワイプ確定） */
        fun onGestureEvent(code: Int, payload: ByteArray) {}
        /**
         * 0x0032 IMU フレーム（50Hz, 6×int16）。
         * ★ストリームはシステム HOGP リンク専用のため通常アプリには基本届かない。
         */
        fun onImuFrame(axes: ShortArray, raw: ByteArray) {}
        fun onBattery(levelPercent: Int) {}
        /** 既知でも ACK でもない fe12 フレーム（デバッグ用・1秒に1本へ間引き済み） */
        fun onUnknownFrame(raw: ByteArray) {}
        /** init シーケンス完了（okCount / total が ACK 成功数） */
        fun onInitComplete(okCount: Int, total: Int) {}
        /** PencilEngine callback `onChange(type, a, b)`。type=0 は ColorPick 専用 */
        fun onEngineEvent(type: Int, a: Int, b: Int) {}
        /** PencilEngine バインド完了（登録 + TouchFilm/Posture 有効化まで済み） */
        fun onEngineBound() {}
    }

    // ============================================================
    // ジェスチャ（KeyEvent スキャンコード ↔ HID usage ↔ 意味）※実機検証済み
    // ============================================================

    enum class Gesture(val hidUsage: Int, val linuxScan: Int, val androidKeycode: Int, val label: String) {
        SQUEEZE(0x6E, 189, KeyEvent.KEYCODE_BUTTON_7, "押し込み"),
        DOUBLE_TAP(0x58, 96, KeyEvent.KEYCODE_BUTTON_8, "ダブルタップ"),
        SWIPE_UP(0x61, 73, KeyEvent.KEYCODE_BUTTON_9, "スワイプ上"),
        SWIPE_DOWN(0x5B, 81, KeyEvent.KEYCODE_BUTTON_10, "スワイプ下");

        companion object {
            private val byScan = entries.associateBy { it.linuxScan }
            fun fromScanCode(scan: Int): Gesture? = byScan[scan]
        }
    }

    /**
     * Activity.dispatchKeyEvent から呼ぶ。
     * getScanCode() は非公開 API のためリフレクションで取得する。
     *
     * ★前提: [bindEngine] 済み（TouchFilm 有効化）かつ自アプリがフォーカスを持つこと。
     *   ただしダブルタップ(F19)のみ TouchFilm 無関係に届く。
     *
     * @return 対応する Gesture（ペン以外のキーは null）
     */
    fun onKeyEvent(event: KeyEvent): Gesture? {
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0) return null
        val scan: Int = try {
            KeyEvent::class.java.getMethod("getScanCode").invoke(event) as Int
        } catch (t: Throwable) {
            return null
        }
        val g = Gesture.fromScanCode(scan) ?: return null
        Log.d(TAG, "Gesture: ${g.label} (scan=0x%02X hid=0x%02X)".format(scan, g.hidUsage))
        return g
    }

    // ============================================================
    // 内部状態
    // ============================================================

    private val appCtx: Context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private var gatt: BluetoothGatt? = null
    private var cmdChar: BluetoothGattCharacteristic? = null
    @Volatile private var bleConnected = false

    /** fe12 ACK フレームの受け渡し（init シーケンスの応答待ちに使用） */
    private val ackQueue = ArrayBlockingQueue<ByteArray>(32)
    private var lastUnknownLog = 0L
    private var lastImuLog = 0L

    // PencilEngine
    private var engineBinder: IBinder? = null
    private var engineConn: ServiceConnection? = null
    private var engineCallback: EngineCallback? = null   // GC で切れないよう保持

    // ============================================================
    // BLE: 接続・切断
    // ============================================================

    /** ペンに接続（autoConnect=true で切断後も自動再接続） */
    fun connect(address: String) {
        val mgr = appCtx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = mgr?.adapter
        if (adapter == null) { Log.e(TAG, "Bluetooth adapter なし"); return }
        try {
            val dev = adapter.getRemoteDevice(address)
            gatt = dev.connectGatt(appCtx, true, gattCb, BluetoothDevice.TRANSPORT_LE)
            Log.i(TAG, "Connecting to $address")
        } catch (e: IllegalArgumentException) {
            Log.e(TAG, "不正なアドレス $address: ${e.message}")
        } catch (e: SecurityException) {
            Log.e(TAG, "BLUETOOTH_CONNECT 権限なし: ${e.message}")
        }
    }

    fun disconnect() {
        engineUnbind()
        gatt?.let { g ->
            try { g.disconnect(); g.close() } catch (e: SecurityException) { Log.e(TAG, "${e.message}") }
        }
        gatt = null
        cmdChar = null
        bleConnected = false
    }

    fun isBleConnected(): Boolean = bleConnected

    // ============================================================
    // BLE: ペンの自動発見（アドレス解決）
    // ============================================================

    /**
     * ペンを自動発見して接続する（アドレスのハードコード不要）。
     *
     * 発見順（最初に見つかったものを使用）:
     *  ① キャッシュ（以前 resolve したアドレス。SharedPreferences）
     *  ② ボンディング済みデバイス（名前に "focus pen" を含む）
     *  ③ 接続中デバイス（GATT / HID_DEVICE。ペンはシステムに常時接続されている）
     *  ④ BLE スキャン（8秒。ペンがアドバタイズしている場合のみ見つかる）
     *
     * ※④には実行時権限が必要:
     *   API 31+: BLUETOOTH_SCAN（Manifest で neverForLocation 推奨）
     *   〜API 30: ACCESS_FINE_LOCATION
     *   ペンはシステム接続中はアドバタイズしないことが多いため、通常は②③で解決される。
     *
     * @param onResult (解決したデバイス or null, 解決方法) — main スレッドで呼ばれる
     */
    fun connectAuto(onResult: ((BluetoothDevice?, String) -> Unit)? = null) {
        resolvePenAddress { dev, how ->
            if (dev != null) connect(dev.address)
            onResult?.let { cb -> main.post { cb(dev, how) } }
        }
    }

    /** ペンを自動発見する（接続はしない）。結果は main スレッドで返る */
    fun resolvePenAddress(onResult: (BluetoothDevice?, String) -> Unit) {
        val report: (BluetoothDevice?, String) -> Unit = { d, how ->
            Log.i(TAG, "pen resolved: ${d?.address ?: "(not found)"} via $how")
            main.post { onResult(d, how) }
        }
        val mgr = appCtx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = mgr?.adapter
        if (adapter == null) { report(null, "no-adapter"); return }

        // ① キャッシュ
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, 0)
        prefs.getString(PREF_ADDR, null)?.let { addr ->
            try {
                report(adapter.getRemoteDevice(addr), "cache")
                return
            } catch (_: IllegalArgumentException) { /* 無効なキャッシュ → 次へ */ }
        }

        // ② ボンディング済み（ペンはペアリング済みのはず）
        try {
            adapter.bondedDevices.firstOrNull { isFocusPenName(it.name) }?.let {
                savePenAddress(it.address)
                report(it, "bonded"); return
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "bondedDevices 取得失敗（BLUETOOTH_CONNECT 未許可）: ${e.message}")
        }

        // ③ 接続中（ペンはシステムの HOGP リンクで常時接続されている）
        val candidates = ArrayList<BluetoothDevice>()
        try { mgr.getConnectedDevices(BluetoothProfile.GATT)?.let { candidates.addAll(it) } }
        catch (_: Exception) {}
        if (Build.VERSION.SDK_INT >= 28) {
            try { mgr.getConnectedDevices(BluetoothProfile.HID_DEVICE)?.let { candidates.addAll(it) } }
            catch (_: Exception) {}
        }
        candidates.firstOrNull { isFocusPenName(it.name) }?.let {
            savePenAddress(it.address)
            report(it, "connected"); return
        }

        // ④ BLE スキャン（ペンがアドバタイズ中の場合のみ）
        startPenScan(adapter, 8000) { d ->
            if (d == null) report(null, "scan-timeout")
            else { savePenAddress(d.address); report(d, "scan") }
        }
    }

    /** 解決済みアドレスのキャッシュを消す（ペンを替えたとき等） */
    fun forgetPen() {
        appCtx.getSharedPreferences(PREFS_NAME, 0).edit().remove(PREF_ADDR).apply()
    }

    private fun savePenAddress(address: String) {
        appCtx.getSharedPreferences(PREFS_NAME, 0).edit().putString(PREF_ADDR, address).apply()
    }

    private fun isFocusPenName(name: String?): Boolean =
        name != null && name.lowercase().contains(PEN_NAME_KEYWORD)

    private var scanCb: ScanCallback? = null

    /** BLE スキャン。timeoutMs 内に見つからなければ null で返す */
    private fun startPenScan(adapter: android.bluetooth.BluetoothAdapter, timeoutMs: Long, onDone: (BluetoothDevice?) -> Unit) {
        val scanner = try { adapter.bluetoothLeScanner } catch (e: Exception) { null }
        if (scanner == null) { Log.w(TAG, "BLE scanner なし"); onDone(null); return }
        var found: BluetoothDevice? = null
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (found != null) return
                val d = result.device
                val name = result.scanRecord?.deviceName ?: d.name
                val advUuids = result.scanRecord?.serviceUuids
                val hit = isFocusPenName(name)
                        || advUuids?.any { it.uuid == UUID_FE10_ADVERTISED } == true
                if (hit) {
                    found = d
                    stopPenScan(scanner)
                    onDone(d)
                }
            }
        }
        scanCb = cb
        try {
            scanner.startScan(emptyList(), ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), cb)
            main.postDelayed({
                if (found == null) { stopPenScan(scanner); onDone(null) }
            }, timeoutMs)
        } catch (e: SecurityException) {
            Log.w(TAG, "スキャン権限なし（BLUETOOTH_SCAN / 位置情報）: ${e.message}")
            onDone(null)
        }
    }

    private fun stopPenScan(scanner: android.bluetooth.le.BluetoothLeScanner) {
        scanCb?.let { try { scanner.stopScan(it) } catch (_: Exception) {} }
        scanCb = null
    }

    // ============================================================
    // BLE: 送信（コマンド）
    // ============================================================

    /** 振動。pattern は [HAPTIC_CLICK] / [HAPTIC_MEDIUM] */
    fun vibrate(pattern: Byte = HAPTIC_CLICK) = writeCmd(byteArrayOf(0x5E, 0x02, pattern, 0x80.toByte()))

    /** IMU/ジェスチャストリームの有効化（`5B0101` / `5B0100`） */
    fun enableImuStream(on: Boolean) = writeCmd(byteArrayOf(0x5B, 0x01, if (on) 0x01 else 0x00))

    private fun writeCmd(data: ByteArray) {
        val ch = cmdChar ?: return
        val g = gatt ?: return
        if (!bleConnected) return
        try {
            ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            ch.value = data
            g.writeCharacteristic(ch)
        } catch (e: SecurityException) {
            Log.e(TAG, "writeCharacteristic 失敗: ${e.message}")
            bleConnected = false
        }
    }

    // ============================================================
    // BLE: init シーケンス（20コマンド・ACK待ち）
    // ============================================================

    /**
     * ペンの完全初期化（20コマンド）をバックグラウンドで再生する。
     * 各コマンドは ACK（fe12）を待ってから次へ進む。
     *
     * ★セッションIDはシステム（9B6FEF43）と衝突しない独自値を用いる。
     *   ただし 0x0032 ストリームはこれを行っても自接続には流れない（SDK_SPEC.md §7）。
     */
    fun runInitSequence(onDone: ((okCount: Int, total: Int) -> Unit)? = null) {
        val session = byteArrayOf(0xAB.toByte(), 0xCD.toByte(), 0x12, 0x34)
        val seq = buildInitSeq(session)
        Thread {
            ackQueue.clear()
            var ok = 0
            for ((i, cmd) in seq.withIndex()) {
                ackQueue.clear()
                writeCmd(cmd)
                val acked = waitAck(cmd[0], 1200)
                if (acked) ok++
                Log.i(TAG, "init[${i + 1}/${seq.size}] ${cmd.toHex()} → ACK=$acked")
                try { Thread.sleep(60) } catch (_: InterruptedException) {}
            }
            Log.i(TAG, "init done: $ok/${seq.size} ACKed session=${session.toHex()}")
            onDone?.let { cb -> main.post { cb(ok, seq.size) } }
        }.apply { name = "pen-init" }.start()
    }

    private fun buildInitSeq(session: ByteArray): List<ByteArray> = listOf(
        byteArrayOf(0x52, 0x00),
        byteArrayOf(0x00, 0x00),
        byteArrayOf(0x01, 0x00),
        byteArrayOf(0x02, 0x00),
        byteArrayOf(0x03, 0x00),
        byteArrayOf(0x04, 0x00),
        "301EA4C3BE0DF9F00300A01E3E171A041A0300000D680000052800000D68F401".hexToBytes(),
        byteArrayOf(0x31, 0x08, 0x00, 0x03, session[0], session[1], session[2], session[3], 0x28, 0x00),
        "3203002800".hexToBytes(),
        byteArrayOf(0x04, 0x00),
        "301EA4C3BE0DF9F00301A01E3E171A041A0100000D680000052800000D68F401".hexToBytes(),
        byteArrayOf(0x31, 0x08, 0x01, 0x03, session[0], session[1], session[2], session[3], 0x28, 0x00),
        "3203012800".hexToBytes(),
        "33046B07FCDA".hexToBytes(),
        byteArrayOf(0x51, 0x01, 0x01),
        byteArrayOf(0x5F, 0x01, 0x01),
        byteArrayOf(0x5A, 0x01, 0x03),
        byteArrayOf(0x5C, 0x04, 0x01, 0xC2.toByte(), 0x01, 0x2C),
        byteArrayOf(0x61, 0x01, 0x01),
        byteArrayOf(0x5B, 0x01, 0x01),   // 最後: IMU/ジェスチャストリーム有効化
    )

    /** ACK ルール: 先頭バイトが「コマンド先頭バイト | 0x80」（52→D2, 30→B0, 5B→DB …） */
    private fun waitAck(cmdFirst: Byte, timeoutMs: Long): Boolean {
        val want = (cmdFirst.toInt() and 0xFF) or 0x80
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            val f = ackQueue.poll() ?: continue
            if (f.isNotEmpty() && (f[0].toInt() and 0xFF) == want) return true
        }
        return false
    }

    // ============================================================
    // BLE: GATT コールバック
    // ============================================================

    private var pendingQueue: List<BluetoothGattCharacteristic> = emptyList()
    private var pendingIdx = 0

    private val gattCb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile_CONNECTED -> try {
                    g.requestMtu(517)
                } catch (e: SecurityException) { Log.e(TAG, "${e.message}") }
                BluetoothProfile_DISCONNECTED -> {
                    bleConnected = false
                    main.post { listener.onPenDisconnected() }
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            Log.i(TAG, "MTU=$mtu")
            try { g.discoverServices() } catch (e: SecurityException) { Log.e(TAG, "${e.message}") }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) return
            val queue = ArrayList<BluetoothGattCharacteristic>()
            g.getService(SVC_FE10)?.let { svc ->
                cmdChar = svc.getCharacteristic(CHR_FE11)
                svc.getCharacteristic(CHR_FE12)?.let { queue.add(it) }
            }
            g.getService(SVC_BAT)?.getCharacteristic(CHR_BAT)?.let { queue.add(it) }
            subscribeNext(g, queue, 0)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            subscribeNext(g, pendingQueue, pendingIdx + 1)
        }

        private fun subscribeNext(g: BluetoothGatt, queue: List<BluetoothGattCharacteristic>, idx: Int) {
            if (idx >= queue.size) {
                bleConnected = true
                Log.i(TAG, "Pen bridge ready")
                main.post { listener.onPenConnected() }
                return
            }
            try {
                val ch = queue[idx]
                g.setCharacteristicNotification(ch, true)
                val d = ch.getDescriptor(CCCD)
                if (d == null) { subscribeNext(g, queue, idx + 1); return }
                d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                pendingQueue = queue; pendingIdx = idx
                g.writeDescriptor(d)   // onDescriptorWrite で idx+1 へ
            } catch (e: SecurityException) {
                Log.e(TAG, "notify 設定失敗: ${e.message}")
            }
        }

        // フレームワーク側は API 33 から 3 引数版へ移行したが、minSdk 26 のため
        // 2 引数版で受け取る（API 33+ はフレームワークが 2 引数版へフォールバックする）
        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            val v = ch.value ?: return
            if (v.isEmpty()) return
            if (CHR_BAT == ch.uuid) {
                main.post { listener.onBattery(v[0].toInt() and 0xFF) }
                return
            }
            if (CHR_FE12 != ch.uuid) return
            val b0 = v[0]
            if ((b0.toInt() and 0x80) != 0) ackQueue.offer(v)   // ACK 形式

            when (b0.toInt() and 0xFF) {
                EVT_SQUEEZE -> if (v.size >= 2) {
                    val down = v[1] == 0x01.toByte()
                    main.post { listener.onSqueeze(down) }
                }
                EVT_HOVER -> main.post { listener.onHoverProximity() }
                EVT_GEST_START, EVT_GEST_EXEC ->
                    main.post { listener.onGestureEvent(b0.toInt() and 0xFF, v) }
                EVT_IMU -> if (v.size >= 6) {
                    val n = minOf(8, (v.size - 2) / 2)
                    val axes = ShortArray(n)
                    for (i in 0 until n) {
                        val o = 2 + i * 2
                        axes[i] = (((v[o].toInt() and 0xFF) or (v[o + 1].toInt() shl 8))).toShort()
                    }
                    val now = SystemClock.uptimeMillis()
                    if (now - lastImuLog > 1000) {   // 50Hz を1秒に1本へ間引き
                        lastImuLog = now
                        main.post { listener.onImuFrame(axes, v) }
                    }
                }
                else -> if ((b0.toInt() and 0x80) == 0) {
                    val now = SystemClock.uptimeMillis()
                    if (now - lastUnknownLog > 1000) {
                        lastUnknownLog = now
                        Log.i(TAG, "fe12 unknown[${v.size}B] ${v.toHex()}")
                        main.post { listener.onUnknownFrame(v) }
                    }
                }
            }
        }
    }

    // ============================================================
    // PencilEngine（com.xiaomi.touchservice）— 生 Binder トランザクション
    // ============================================================

    /**
     * PencilEngineManagerService にバインドし、
     * リスナー登録 → TouchFilm/Posture 有効化まで自動で行う。
     *
     * ★Intent は必ず明示 ComponentName。action+setPackage だと
     *   exported=false の .TouchService に解決され SecurityException になる。
     */
    fun bindEngine() {
        if (engineConn != null) return
        val intent = Intent("touchservice.intent.bind").apply {
            component = ComponentName(ENGINE_PACKAGE, ENGINE_CLASS)
        }
        val cb = EngineCallback()
        engineCallback = cb
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, service: IBinder) {
                engineBinder = service
                Log.i(TAG, "PencilEngine BOUND: ${name.className}")
                engineRegister(cb, appCtx.packageName)
                engineSetFeature(FEATURE_TOUCHFILM, true)   // ジェスチャ配送スイッチ
                engineSetFeature(FEATURE_POSTURE, true)     // IMU 姿勢
                main.post { listener.onEngineBound() }
            }
            override fun onServiceDisconnected(name: ComponentName) {
                engineBinder = null
                Log.w(TAG, "PencilEngine disconnected")
            }
        }
        engineConn = conn
        try {
            val ok = appCtx.bindService(intent, conn, Context.BIND_AUTO_CREATE)
            Log.i(TAG, "bindService(直接) → $ok")
            if (!ok) engineConn = null
        } catch (e: Exception) {
            engineConn = null
            Log.e(TAG, "bindService 例外: ${e.message}")
        }
    }

    fun engineUnbind() {
        engineConn?.let { try { appCtx.unbindService(it) } catch (_: Exception) {} }
        engineConn = null
        engineBinder = null
        engineCallback = null
    }

    /**
     * リスナー登録（registerListenerByPackageName）。
     * 登録は **PID単位** で管理され、同一 PID の再登録は拒否される。
     * pkg は自アプリのパッケージ名（システムへの通知に使われる）。
     */
    fun engineRegister(cb: IBinder, pkg: String): Boolean {
        val reply = engineTransact(TXN_REGISTER_PKG) {
            writeStrongBinder(cb)   // ★binder を先に積む
            writeString(pkg)
        } ?: return false
        reply.recycle()
        return true
    }

    /** リスナー解除（引数0・enforce無し。未登録ならサーバが Log.w するだけ） */
    fun engineUnregister(): Boolean {
        val reply = engineTransact(TXN_UNREGISTER) { /* 引数なし */ } ?: return false
        reply.recycle()
        return true
    }

    /**
     * 機能トグル。
     * @param feature [FEATURE_COLORPICK] / [FEATURE_POSTURE] / [FEATURE_TOUCHFILM]
     * @param on     ColorPick は引数無視（未有効なら自動ON・無効化は不可）。他は true=ON
     * @return triggerFunction の返り値（0=成功, -1=未登録）。未バインド時は null
     */
    fun engineSetFeature(feature: Int, on: Boolean): Int? {
        val reply = engineTransact(TXN_TRIGGER) {
            writeInt(feature)
            writeInt(if (on) 1 else 0)
        } ?: return null
        try {
            reply.readInt()   // exception code (=0)
            return if (reply.dataAvail() >= 4) reply.readInt() else 0
        } finally {
            reply.recycle()
        }
    }

    /**
     * IPencilEngine への汎用トランザクション。
     *
     * ★Stub.onTransact は「enforceInterface → 引数読み出し → enforceNoDataAvail → 本体」
     *   の順で動くため、引数を積み違えると enforceNoDataAvail で弾かれ**本体は実行されない**。
     *
     * @param buildArgs data への引数書き込み
     * @return reply（position=0・サーバ例外なし確認済み）。失敗時は recycle 済みの null
     */
    private fun engineTransact(txn: Int, buildArgs: Parcel.() -> Unit): Parcel? {
        val binder = engineBinder
        if (binder == null) { Log.w(TAG, "engine 未バインド"); return null }
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        var result: Parcel? = null
        try {
            data.writeInterfaceToken(ENGINE_DESC)
            data.buildArgs()
            val ok = binder.transact(txn, data, reply, 0)
            if (ok) {
                reply.setDataPosition(0)
                reply.readException()   // サーバ側例外をここで受ける
                result = reply
            } else {
                Log.w(TAG, "txn#$txn → UNKNOWN_TRANSACTION")
            }
        } catch (e: Exception) {
            Log.e(TAG, "txn#$txn 失敗: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            data.recycle()
            if (result == null) reply.recycle()
        }
        return result
    }

    /**
     * IPencilEngineCallback の実体（AIDL 生成 Stub）。
     * descriptor = "com.xiaomi.touchservice.pencilengine.IPencilEngineCallback" が
     * サーバ側と一致するため、登録した binder に対してサーバの AIDL Proxy が
     * `onChange(type, a, b)` を呼んでくる。
     */
    private inner class EngineCallback :
        com.xiaomi.touchservice.pencilengine.IPencilEngineCallback.Stub() {
        override fun onChange(type: Int, a: Int, b: Int) {
            Log.d(TAG, "onChange(type=$type, a=$a, b=$b)")
            main.post { listener.onEngineEvent(type, a, b) }
        }
    }

    // ============================================================
    // Constants
    // ============================================================

    companion object {
        private const val TAG = "FocusPenSdk"

        // ---- 自動発見 ----
        private const val PREFS_NAME = "focus_pen_sdk"
        private const val PREF_ADDR = "pen_address"
        private const val PEN_NAME_KEYWORD = "focus pen"
        /** アドバタイズに含まれる場合がある fe10（16bit UUID の標準ベース） */
        private val UUID_FE10_ADVERTISED: UUID =
            UUID.fromString("0000fe10-0000-1000-8000-00805f9b34fb")

        // ---- GATT UUID ----
        private val SVC_FE10: UUID = UUID.fromString("0000fe10-aa6c-462a-964a-7f2ed5b3e512")
        private val CHR_FE11: UUID = UUID.fromString("0000fe11-aa6c-462a-964a-7f2ed5b3e512") // CMD (WNR)
        private val CHR_FE12: UUID = UUID.fromString("0000fe12-aa6c-462a-964a-7f2ed5b3e512") // EVT (notify)
        private val SVC_BAT: UUID = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
        private val CHR_BAT: UUID = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")
        private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        // ---- fe12 イベントコード ----
        private const val EVT_SQUEEZE = 0x53      // 押し込み（v[1]: 1=down, 0=up）
        private const val EVT_HOVER = 0xE2        // ホバー近接
        private const val EVT_GEST_START = 0xDE   // ジェスチャ検知開始
        private const val EVT_GEST_EXEC = 0xD0    // ジェスチャ実行（スワイプ確定）
        private const val EVT_IMU = 0x32          // 0x0032 IMU（システム専用リンク）

        // ---- ハプティクスパターン ----
        const val HAPTIC_CLICK: Byte = 0x03
        const val HAPTIC_MEDIUM: Byte = 0x04

        // ---- PencilEngine ----
        private const val ENGINE_PACKAGE = "com.xiaomi.touchservice"
        private const val ENGINE_CLASS =
            "com.xiaomi.touchservice.pencilengine.PencilEngineManagerService"
        private const val ENGINE_DESC =
            "com.xiaomi.touchservice.pencilengine.IPencilEngine"

        /** transaction 番号（実機で確定。詳細は SDK_SPEC.md §5） */
        const val TXN_REGISTER = 1          // registerListener(cb)
        const val TXN_UNREGISTER = 2        // unregisterListener() ※引数0・enforce無し
        const val TXN_TRIGGER = 3           // triggerFunction(f, v) → int
        const val TXN_REGISTER_PKG = 4      // registerListenerByPackageName(cb, pkg)

        /** triggerFunction の機能ID */
        const val FEATURE_COLORPICK = 0     // 浮遊カラーピッカー（enable専用・無効化不可）
        const val FEATURE_POSTURE = 1       // IMU 姿勢
        const val FEATURE_TOUCHFILM = 2     // ジェスチャ配送スイッチ

        private const val BluetoothProfile_CONNECTED = 2
        private const val BluetoothProfile_DISCONNECTED = 0

        private fun String.hexToBytes(): ByteArray =
            ByteArray(length / 2) { i -> substring(i * 2, i * 2 + 2).toInt(16).toByte() }

        private fun ByteArray.toHex(): String = joinToString("") { "%02X".format(it) }
    }
}
