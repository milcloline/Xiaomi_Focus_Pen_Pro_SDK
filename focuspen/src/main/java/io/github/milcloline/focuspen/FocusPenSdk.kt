@file:Suppress("DEPRECATION")

package io.github.milcloline.focuspen

import android.app.Activity
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.database.ContentObserver
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.Manifest
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import android.net.Uri
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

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
    userListener: Listener,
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
        /** GATT 切断時の status≠0 や書き込み失敗などの内部エラー */
        fun onPenError(status: Int, message: String) {}
        /** すべての fe12 フレーム（ACK 含む・間引きなし）。プロトコル観察用 */
        fun onRawFe12Frame(raw: ByteArray) {}
        /** PencilEngine callback `onChange(type, a, b)`。type=0 は ColorPick 専用 */
        fun onEngineEvent(type: Int, a: Int, b: Int) {}
        /** PencilEngine バインド完了（登録 + TouchFilm/Posture 有効化まで済み） */
        fun onEngineBound() {}
        /** PencilEngine との接続が切れた（autoRecovery=true なら自動で再接続する） */
        fun onEngineDisconnected() {}
    }

    /**
     * 実際の配信先。**全コールバックはここを経由**し、Coroutine API（awaitXxx）の
     * 内部待ち合わせもここで受けられるようにしている。
     */
    private val listener: Listener = object : Listener {
        override fun onPenConnected() {
            resumeAll(waitConnected, true)
            userListener.onPenConnected()
        }
        override fun onPenDisconnected() {
            resumeAll(waitConnected, false)
            userListener.onPenDisconnected()
        }
        override fun onHoverProximity() { userListener.onHoverProximity() }
        override fun onSqueeze(down: Boolean) {
            // squeeze 押下は awaitSqueeze と awaitGesture(SQUEEZE) の両方に届ける
            if (down) resumeGesture(Gesture.SQUEEZE)
            userListener.onSqueeze(down)
        }
        override fun onGestureEvent(code: Int, payload: ByteArray) {
            gestureFromCode(code)?.let { resumeGesture(it) }
            userListener.onGestureEvent(code, payload)
        }
        override fun onImuFrame(axes: ShortArray, raw: ByteArray) { userListener.onImuFrame(axes, raw) }
        override fun onBattery(levelPercent: Int) { userListener.onBattery(levelPercent) }
        override fun onUnknownFrame(raw: ByteArray) { userListener.onUnknownFrame(raw) }
        override fun onInitComplete(okCount: Int, total: Int) {
            resumeAll(waitInit, okCount to total)
            userListener.onInitComplete(okCount, total)
        }
        override fun onPenError(status: Int, message: String) {
            resumeAll(waitConnected, false)   // 接続待ちの失敗を早期に確定させる
            userListener.onPenError(status, message)
        }
        override fun onRawFe12Frame(raw: ByteArray) { userListener.onRawFe12Frame(raw) }
        override fun onEngineEvent(type: Int, a: Int, b: Int) {
            resumeEngineEvent(type, a, b)
            userListener.onEngineEvent(type, a, b)
        }
        override fun onEngineBound() {
            resumeAll(waitEngineBound, true)
            userListener.onEngineBound()
        }
        override fun onEngineDisconnected() { userListener.onEngineDisconnected() }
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
            private val byKeyCode = entries.associateBy { it.androidKeycode }

            fun fromScanCode(scan: Int): Gesture? = byScan[scan]

            /** `getScanCode()` が使えない環境向けのフォールバック（ベンダー KeyLayout 依存） */
            fun fromKeyCode(keyCode: Int): Gesture? = byKeyCode[keyCode]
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
        // リフレクション探索は 1 度だけ（旧実装はキーイベントごとに getMethod を呼んでいた）
        val getter = scanCodeGetter
        val scan: Int? = if (getter != null) {
            try {
                getter.invoke(event) as? Int
            } catch (t: Throwable) {
                null   // getScanCode() 自体が使えない端末
            }
        } else null

        val g: Gesture? = if (scan != null) {
            // スキャンコードが取得できた場合はそれだけで判定する。
            // （未知のスキャンコードを keyCode で拾うと通常キーをペン扱いしてしまう）
            Gesture.fromScanCode(scan)
        } else {
            // getScanCode() 自体が使えない場合のみ keyCode へフォールバック（ベンダー KeyLayout 依存）
            if (!scanCodeFallbackLogged) {
                scanCodeFallbackLogged = true
                Log.w(TAG, "getScanCode() を取得できないため keyCode で判定します（ベンダー KeyLayout 依存）")
            }
            Gesture.fromKeyCode(event.keyCode)
        }
        if (g == null) return null
        val id = if (scan != null) "scan=0x%02X".format(scan) else "keyCode=0x%02X".format(event.keyCode)
        Log.d(TAG, "Gesture: ${g.label} ($id hid=0x%02X)".format(g.hidUsage))
        resumeGesture(g)   // Coroutine API（awaitGesture/awaitSqueeze）へ通知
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

    /** 進行中の init を直列化するロック（[runInitBlocking]） */
    private val initLock = Any()
    /** [close] 済みか（エンジンの自動再バインドを止める） */
    @Volatile private var closed = false
    /** すべての fe12 フレームを [Listener.onRawFe12Frame] に流すか（既定 true・IMU 50Hz では重い） */
    @Volatile var emitRawFrames: Boolean = true
    /** 非公開 API `KeyEvent#getScanCode()` を 1 度だけ解決して使い回す */
    private val scanCodeGetter: java.lang.reflect.Method? by lazy {
        try { KeyEvent::class.java.getMethod("getScanCode") } catch (t: Throwable) { null }
    }
    private var scanCodeFallbackLogged = false

    // ---- Coroutine API: 待ち合わせリスト（resume 後はすぐ掃除される） ----
    private val waitConnected = CopyOnWriteArrayList<CancellableContinuation<Boolean>>()
    private val waitInit = CopyOnWriteArrayList<CancellableContinuation<Pair<Int, Int>>>()
    private val waitGesture = CopyOnWriteArrayList<Pair<Gesture, CancellableContinuation<Gesture>>>()
    private val waitSqueeze = CopyOnWriteArrayList<CancellableContinuation<Boolean>>()
    private val waitEngineBound = CopyOnWriteArrayList<CancellableContinuation<Boolean>>()
    private val waitEngineEvent =
        CopyOnWriteArrayList<Pair<Int?, CancellableContinuation<Triple<Int, Int, Int>>>>()

    /** fe12 ACK フレームの受け渡し（init シーケンスの応答待ちに使用） */
    private val ackQueue = ArrayBlockingQueue<ByteArray>(32)
    private var lastUnknownLog = 0L
    private var lastImuLog = 0L

    // ---- 自動リカバリ / エラー通知 ----
    /** Bluetooth OFF→ON 後に自動で再接続し、init 済みなら init も再生する（既定 true） */
    var autoRecovery: Boolean = true
    private var lastAddress: String? = null
    private var initWasRun = false
    private var btReceiverRegistered = false
    private var penVersionHex: String? = null   // init cmd#3 の ACK（バージョン照会）から取得

    /**
     * GATT 書き込みの直列化キュー。
     * vibrate / init / enableImuStream が同時に走っても GATT の書き込み順が守られ、
     * 欠落しないようにする（GATT は連続 write を取りこぼすことがある）。
     */
    @Volatile private var writeExec: java.util.concurrent.ExecutorService = newWriteExec()

    private fun newWriteExec(): java.util.concurrent.ExecutorService =
        java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "pen-write") }

    // PencilEngine
    private var engineBinder: IBinder? = null
    private var engineConn: ServiceConnection? = null
    private var engineCallback: EngineCallback? = null   // GC で切れないよう保持
    /** このインスタンスでサーバ登録 (txn#4) が成功したか（PID 単位で 1 回しか通らない・SDK_SPEC §7-3） */
    @Volatile private var engineRegistered = false
    /** 登録 + TouchFilm/Posture 有効化まで到達したか（[awaitEngineBound] の判定に使う） */
    @Volatile private var engineReady = false

    // ============================================================
    // BLE: 接続・切断
    // ============================================================

    /** ペンに接続（autoConnect=true で切断後も自動再接続） */
    fun connect(address: String) {
        if (bleConnected && lastAddress == address) return   // 接続済みなら何もしない
        if (writeExec.isShutdown) writeExec = newWriteExec()  // close() 後に再接続された場合
        closed = false
        // 不正なアドレスを lastAddress に入れると autoRecovery がそれを再試行し続けるため先に検証する
        if (!BluetoothAdapter.checkBluetoothAddress(address)) {
            Log.e(TAG, "不正なアドレス $address")
            main.post { listener.onPenError(-1, "bad address: $address") }
            return
        }
        // 既存の接続は明示的に切る（close だけだと onPenDisconnected が来ない）
        gatt?.let { g ->
            try { g.disconnect() } catch (_: Exception) {}
            try { g.close() } catch (_: Exception) {}
        }
        bleConnected = false
        gatt = null; cmdChar = null
        lastAddress = address
        registerBtStateReceiver()
        val mgr = appCtx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = mgr?.adapter
        if (adapter == null) { Log.e(TAG, "Bluetooth adapter なし"); return }
        try {
            val dev = adapter.getRemoteDevice(address)
            gatt = dev.connectGatt(appCtx, true, gattCb, BluetoothDevice.TRANSPORT_LE)
            Log.i(TAG, "Connecting to $address")
        } catch (e: IllegalArgumentException) {
            Log.e(TAG, "不正なアドレス $address: ${e.message}")
            main.post { listener.onPenError(-1, "bad address: $address") }
        } catch (e: SecurityException) {
            Log.e(TAG, "BLUETOOTH_CONNECT 権限なし: ${e.message}")
            main.post { listener.onPenError(-2, "BLUETOOTH_CONNECT not granted") }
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

    /**
     * このインスタンスが掴んでいるリソースをすべて解放する。
     *
     * [disconnect] との違い: BroadcastReceiver / ContentObserver / 書き込みスレッド /
     * 待機中の suspend 呼び出しも片付ける。Activity#onDestroy など、SDK を
     * 使い終わるときに 1 度呼ぶこと。呼んだ後に [connect] すれば内部リソースは再生成される。
     */
    fun close() {
        closed = true
        if (engineBinder != null && engineUnregister()) engineRegistered = false  // サーバ側に死んだコールバックを残さない
        disconnect()
        unobserveStylusSettings()
        unregisterBtStateReceiver()
        // 待機中の awaitXxx をタイムアウトまで放置しない
        resumeAll(waitConnected, false)
        resumeAll(waitInit, 0 to 0)
        resumeAll(waitSqueeze, false)
        resumeAll(waitEngineBound, false)
        waitGesture.clear()
        waitEngineEvent.clear()
        writeExec.shutdownNow()
    }

    // ============================================================
    // Bluetooth 状態の自動リカバリ（BT OFF→ON 後の再接続）
    // ============================================================

    private fun registerBtStateReceiver() {
        if (btReceiverRegistered) return
        btReceiverRegistered = true
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) {
            appCtx.registerReceiver(btStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            appCtx.registerReceiver(btStateReceiver, filter)
        }
    }

    /** BT 状態レシーバを解除する（[close] から呼ばれる） */
    private fun unregisterBtStateReceiver() {
        if (!btReceiverRegistered) return
        btReceiverRegistered = false
        try { appCtx.unregisterReceiver(btStateReceiver) } catch (_: Exception) {}
    }

    private val btStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                BluetoothAdapter.STATE_ON -> {
                    if (!autoRecovery) return
                    val addr = lastAddress ?: return
                    if (bleConnected) return
                    Log.i(TAG, "BT ON → 再接続 $addr（1.2秒後）")
                    main.postDelayed({
                        if (!bleConnected) connect(addr)
                        // init 再生は onPenConnected（bridge ready）後に自動で走る
                    }, 1200)
                }
                BluetoothAdapter.STATE_OFF, BluetoothAdapter.STATE_TURNING_OFF -> {
                    if (bleConnected) {
                        bleConnected = false
                        main.post { listener.onPenDisconnected() }
                    }
                }
            }
        }
    }

    /**
     * この SDK が動くために欠けている実行時権限の一覧。
     * ホスト側で requestPermissions(…, requestCode) して結果を処理すること。
     *
     * ★通常の経路（キャッシュ / Secure設定 / ボンディング / 接続中デバイス）は
     *   `BLUETOOTH_CONNECT` だけで動く。スキャン権限（API31+ は `BLUETOOTH_SCAN`、
     *   〜API30 は位置情報）は [connectAuto] の④BLEスキャンまで使う場合のみ要求する。
     *
     * @param forScan true なら BLE スキャン用の権限も含める（既定 false）
     */
    @JvmOverloads
    fun missingPermissions(forScan: Boolean = false): List<String> {
        val need = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            need += Manifest.permission.BLUETOOTH_CONNECT
            if (forScan) need += Manifest.permission.BLUETOOTH_SCAN
        } else if (forScan) {
            need += Manifest.permission.ACCESS_FINE_LOCATION   // 〜API30: スキャン用
        }
        return need.filter {
            appCtx.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }
    }

    /**
     * 任意の fe11 コマンドを送る。応答フレーム（ACK 等）は onRawFe12Frame に流れる。
     * @return 送信キューに受け付けたら true（未接続・ブリッジ未完了なら false）
     */
    fun sendRawCommand(data: ByteArray): Boolean = writeCmd(data)

    /** ペンのファームウェアバージョン（init cmd#3 の ACK から。未取得なら null） */
    fun penVersion(): String? = penVersionHex

    // ============================================================
    // システムのスタイラス設定（Settings.System / 読み取り専用 + 変更監視）
    // ============================================================

    /**
     * Settings.System のスタイラス設定キー（実機で確認済みの実キー）。
     *
     * ★ [DOUBLE_CLICK] / [PINCH] は「ジェスチャに割り当てた機能ID」を保持する。
     *   0 = 割当なし。**0 に書き込むとペン入力全体（描画/ホバー/ジェスチャ）が
     *   停止することが実測されている**ため、SDK は読み取り専用で提供する。
     *   書き戻す場合も実測値（double_click=1 / pinch=3）へ戻すこと。
     */
    object StylusKey {
        const val DOUBLE_CLICK = "stylus_double_click_status"   // 実測値: 1
        const val PINCH = "stylus_pinch_status"                 // 実測値: 3（押し込み系）
        const val HOVER_ENABLE = "stylus_hover_enable"          // 実測値: 1
        const val BRUSH_PREVIEW = "stylus_brush_preview_enable" // 実測値: 1
        const val QUICK_NOTE_SCREEN_OFF = "stylus_quick_note_screen_off" // 実測値: 0
        const val HALL_STATUS = "stylus_hall_status"            // 実測値: 1
        const val HANDWRITING_ENABLE = "stylus_handwriting_enable"
        const val ENGINE_VERSION = "stylus_pencil_engine_version" // "0.3.2"（String）

        /** 監視既定キー（ジェスチャ割当に関係するもの） */
        val DEFAULT_WATCHED = listOf(DOUBLE_CLICK, PINCH, HOVER_ENABLE)
    }

    /**
     * ジェスチャに割り当てられる機能ID（[StylusKey.DOUBLE_CLICK] / [StylusKey.PINCH] の値）。
     *
     * ★設定UIの全選択肢を実機で順に選んで確定させた対応表（IDはジエステラではなく
     *   機能側に紐づくグローバル番号 — double_click=4 と pinch=4 が同じ機能だった）。
     */
    object StylusFunc {
        const val NONE = 0               // ⚠️ 書き込むとペン入力全体が停止（実測）
        const val BRUSH_ERASER_TOGGLE = 1 // ブラシ⇄消しゴム 切り替え（既定: double_click）
        const val PREV_BRUSH = 2          // 前のブラシに切り替え
        const val COLOR_WHEEL = 3         // カラーホイール表示（既定: pinch）
        const val BRUSH_SETTINGS = 4      // ブラシ設定を表示
        const val SHORTCUT_PANEL = 5      // ショートカットパネル表示
    }

    /** 現在のジェスチャ割当をまとめて取得（double_click / pinch の機能ID） */
    fun gestureAssignments(): Pair<Int, Int> =
        stylusSetting(StylusKey.DOUBLE_CLICK) to stylusSetting(StylusKey.PINCH)

    /** スタイラス設定（Settings.System int）を読む。読み取りに権限は不要 */
    fun stylusSetting(key: String, def: Int = 0): Int = try {
        Settings.System.getInt(appCtx.contentResolver, key, def)
    } catch (e: Exception) {
        def
    }

    /**
     * スタイラス設定（Settings.System String）を読む。読み取りに権限は不要。
     * [StylusKey.ENGINE_VERSION] のような文字列設定用（int 設定は [stylusSetting]）。
     */
    @JvmOverloads
    fun stylusSettingString(key: String, def: String? = null): String? = try {
        Settings.System.getString(appCtx.contentResolver, key) ?: def
    } catch (e: Exception) {
        def
    }

    /** ペン設定エンジンのバージョン（`stylus_pencil_engine_version`・実測 "0.3.2"） */
    fun engineVersion(): String? = stylusSettingString(StylusKey.ENGINE_VERSION)

    private var stylusObserver: ContentObserver? = null

    /**
     * スタイラス設定の変更を監視する（[StylusKey.DEFAULT_WATCHED] 等を指定）。
     * 変更があるたび onChange(key, value) が main スレッドで呼ばれる。
     * 解除は [unobserveStylusSettings]。
     */
    fun observeStylusSettings(
        keys: List<String> = StylusKey.DEFAULT_WATCHED,
        onChange: (key: String, value: Int) -> Unit,
    ) {
        unobserveStylusSettings()
        val resolver = appCtx.contentResolver
        val obs = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                val key = uri?.lastPathSegment ?: return
                if (key !in keys) return
                val v = stylusSetting(key)
                Log.d(TAG, "stylus setting $key = $v")
                main.post { onChange(key, v) }
            }
        }
        keys.forEach {
            resolver.registerContentObserver(Settings.System.getUriFor(it), false, obs)
        }
        stylusObserver = obs
    }

    fun unobserveStylusSettings() {
        stylusObserver?.let {
            try { appCtx.contentResolver.unregisterContentObserver(it) } catch (_: Exception) {}
        }
        stylusObserver = null
    }

    // ---- スタイラス設定の書き込み（WRITE_SETTINGS が必要・取り扱い注意） ----

    /** 実測の既定値（書き込みで壊したときの復元用） */
    val STYLUS_DEFAULTS: Map<String, Int> = mapOf(
        StylusKey.DOUBLE_CLICK to 1,
        StylusKey.PINCH to 3,
    )

    /** システム設定の書き込みが許可されているか（WRITE_SETTINGS appop） */
    fun canWriteStylusSettings(): Boolean =
        if (Build.VERSION.SDK_INT >= 23) Settings.System.canWrite(appCtx) else true

    /**
     * 「設定を変更できるアプリ」の許可画面を開く。
     * ユーザーが許可したら戻ってきて [canWriteStylusSettings] が true になる。
     */
    fun openWriteSettingsScreen(activity: Activity) {
        if (Build.VERSION.SDK_INT < 23) return
        activity.startActivity(
            Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS,
                Uri.parse("package:" + appCtx.packageName))
        )
    }

    /**
     * スタイラス設定（ジェスチャ→機能ID の割当）を書き込む。
     *
     * ★★★ 危険性（実測）: value=0 にするとペン入力全体（描画/ホバー/ジェスチャ）が
     *     停止する。この SDK は 0 の書き込みを [allowUnsafe]=true のとき以外拒否する。
     *     壊した場合は [restoreStylusDefaults] で復元（double_click=1 / pinch=3）。
     *
     * @return 書き込み＋読み戻しが一致したら true（WRITE_SETTINGS 未許可なら false）
     */
    fun setStylusSetting(key: String, value: Int, allowUnsafe: Boolean = false): Boolean {
        // 任意の Settings.System キーを書き換えないよう、既知の書き込み可能キーだけ許可する
        when (StylusWriteRules.check(key, value, allowUnsafe)) {
            StylusWriteRules.Result.OK -> Unit
            StylusWriteRules.Result.UNKNOWN_KEY -> {
                Log.w(TAG, "書き込み非対応のスタイラス設定キー: $key")
                return false
            }
            StylusWriteRules.Result.OUT_OF_RANGE -> {
                Log.w(TAG, "機能IDは 0〜5 のみ（[StylusFunc] 参照）: $key=$value")
                return false
            }
            StylusWriteRules.Result.BLOCKED_ZERO -> {
                Log.w(TAG, "stylus 設定に 0 は書き込みません（全入力停止の実測あり）: $key")
                return false
            }
        }
        if (!canWriteStylusSettings()) {
            Log.w(TAG, "WRITE_SETTINGS 未許可 → openWriteSettingsScreen() で許可を求める")
            return false
        }
        return try {
            Settings.System.putInt(appCtx.contentResolver, key, value)
            stylusSetting(key, value) == value   // 読み戻し確認
        } catch (e: Exception) {
            Log.e(TAG, "stylus 設定書き込み失敗: ${e.message}")
            false
        }
    }

    /** 実測の既定値（double_click=1 / pinch=3）に戻す */
    fun restoreStylusDefaults(): Boolean {
        var ok = true
        STYLUS_DEFAULTS.forEach { (k, v) -> if (!setStylusSetting(k, v, allowUnsafe = true)) ok = false }
        return ok
    }

    // ============================================================
    // Coroutine API（suspend）— SDK 本体は Kotlin 標準ライブラリのみ（追加依存なし）
    // 呼び出し側は kotlinx-coroutines の launch / runBlocking 等から呼ぶ
    // ============================================================

    /** 同じ値で全待機者を完了させる（内部用） */
    private fun <T> resumeAll(list: CopyOnWriteArrayList<CancellableContinuation<T>>, value: T) {
        val snapshot = list.toList()
        list.clear()
        snapshot.forEach { if (it.isActive) it.resume(value) }
    }

    /** 該当ジェスチャの待機者を完了させる（squeeze は squeeze 待ちリストも兼ねる） */
    private fun resumeGesture(g: Gesture) {
        val snapshot = waitGesture.toList()
        waitGesture.removeAll { it.first == g }
        snapshot.forEach { (want, cont) -> if (want == g && cont.isActive) cont.resume(g) }
        if (g == Gesture.SQUEEZE) resumeAll(waitSqueeze, true)
    }

    /** engine onChange の待機者を完了させる（type=null は任意の type で一致） */
    private fun resumeEngineEvent(type: Int, a: Int, b: Int) {
        val snapshot = waitEngineEvent.toList()
        waitEngineEvent.removeAll { it.first == null || it.first == type }
        snapshot.forEach { (want, cont) ->
            if ((want == null || want == type) && cont.isActive) cont.resume(Triple(type, a, b))
        }
    }

    /** fe12 のジェスチャコード → Gesture（linuxScan / HID usage の両方で照会） */
    private fun gestureFromCode(code: Int): Gesture? =
        Gesture.fromScanCode(code) ?: Gesture.entries.find { it.hidUsage == code }

    /**
     * suspend 待ち合わせの共通実装（標準ライブラリのみ）。
     * [register] が待機者を登録し、[timeoutMs] を過ぎると [timeoutValue] で返る。
     * 完了・キャンセル時は [unregister] で必ず掃除される。
     */
    private suspend fun <T> awaitT(
        timeoutMs: Long,
        timeoutValue: T,
        register: (CancellableContinuation<T>) -> Unit,
        unregister: (CancellableContinuation<T>) -> Unit,
    ): T {
        var mine: CancellableContinuation<T>? = null
        try {
            return suspendCancellableCoroutine { cont ->
                mine = cont
                if (timeoutMs > 0) {
                    main.postDelayed({ if (cont.isActive) cont.resume(timeoutValue) }, timeoutMs)
                }
                register(cont)
            }
        } finally {
            mine?.let { r -> try { unregister(r) } catch (_: Throwable) {} }
        }
    }

    /** [connectAuto] の suspend 版: ペンを自動発見する（見つからなければ null） */
    suspend fun resolvePen(timeoutMs: Long = 12_000): BluetoothDevice? =
        awaitT<BluetoothDevice?>(timeoutMs, null, { cont ->
            resolvePenAddress { dev, _ -> if (cont.isActive) cont.resume(dev) }
        }, {})

    /** 自動発見 → 接続 → GATT 確立まで待つ。成功時はデバイス、失敗時は null */
    suspend fun connectPen(timeoutMs: Long = 20_000): BluetoothDevice? {
        val dev = resolvePen(minOf(timeoutMs, 12_000)) ?: return null
        connect(dev.address)
        return if (awaitConnected(timeoutMs)) dev else null
    }

    /** GATT 接続確立（notify 購読完了）を待つ。既に接続済みなら即 true */
    suspend fun awaitConnected(timeoutMs: Long = 15_000): Boolean {
        if (bleConnected) return true
        return awaitT(timeoutMs, false, { waitConnected.add(it) }, { waitConnected.remove(it) })
    }

    /** init シーケンスの完了 (ok, total) を待つ（タイムアウトは null） */
    suspend fun awaitInit(timeoutMs: Long = 20_000): Pair<Int, Int>? =
        awaitT<Pair<Int, Int>?>(timeoutMs, null, { waitInit.add(it) }, { waitInit.remove(it) })

    /** init を実行して完了を待つ。戻り値 = (ACK 成功数, コマンド数) */
    suspend fun runInit(timeoutMs: Long = 25_000): Pair<Int, Int>? =
        awaitT<Pair<Int, Int>?>(timeoutMs, null, { cont ->
            runInitSequence { ok, total -> if (cont.isActive) cont.resume(ok to total) }
        }, {})

    /** 次に [target] のジェスチャが発生するのを待つ（発生したらその Gesture、なければ null） */
    suspend fun awaitGesture(target: Gesture, timeoutMs: Long = 30_000): Gesture? =
        awaitT<Gesture?>(timeoutMs, null, { waitGesture.add(target to it) }, { waitGesture.remove(target to it) })

    /** 次の押し込み（squeeze 押下）を待つ */
    suspend fun awaitSqueeze(timeoutMs: Long = 30_000): Boolean =
        awaitT(timeoutMs, false, { waitSqueeze.add(it) }, { waitSqueeze.remove(it) })

    /** PencilEngine バインド完了を待つ（[bindEngine] の後に呼ぶ） */
    suspend fun awaitEngineBound(timeoutMs: Long = 10_000): Boolean {
        // バインドだけでなく、登録 + 機能トグルまで成功していることを条件にする
        if (engineBinder != null && engineReady) return true
        return awaitT(timeoutMs, false, { waitEngineBound.add(it) }, { waitEngineBound.remove(it) })
    }

    /** PencilEngine の onChange を待つ（type 指定可・null なら任意）。戻り値 = (type, a, b) */
    suspend fun awaitEngineEvent(type: Int? = null, timeoutMs: Long = 30_000): Triple<Int, Int, Int>? =
        awaitT<Triple<Int, Int, Int>?>(timeoutMs, null, { waitEngineEvent.add(type to it) }, { waitEngineEvent.remove(type to it) })

    /**
     * Coroutine 向けワンショット初期化: 自動発見 → 接続 → init → PencilEngine バインド。
     *
     * ```kotlin
     * lifecycleScope.launch { if (sdk.startUp()) { /* ペン準備完了 */ } }
     * ```
     *
     * 既に初期化済みのインスタンスでも安全（各工程が冪等にスキップされる）。
     * @return 全工程が成功したら true
     */
    suspend fun startUp(timeoutMs: Long = 45_000): Boolean {
        // 旧実装は各工程に timeoutMs を丸ごと渡していたため、最悪 2×timeoutMs+15 秒かかった
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        fun remain(): Long = (deadline - SystemClock.uptimeMillis()).coerceAtLeast(1)
        val dev = connectPen(remain()) ?: return false
        Log.i(TAG, "startUp: connected ${dev.address}")
        if (!initWasRun) {
            val res = runInit(remain()) ?: return false
            if (res.first == 0) return false
            Log.i(TAG, "startUp: init ${res.first}/${res.second}")
        }
        bindEngine()
        if (!awaitEngineBound(remain())) return false
        Log.i(TAG, "startUp: ready")
        return true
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

        // ① キャッシュ（ペンを替えた等で古いアドレスが残っていると無言で接続失敗し続けるため検証する）
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, 0)
        prefs.getString(PREF_ADDR, null)?.let { addr ->
            if (isCachedPenValid(adapter, addr)) {
                try {
                    report(adapter.getRemoteDevice(addr), "cache")
                    return
                } catch (_: IllegalArgumentException) { /* 無効なキャッシュ → 次へ */ }
            }
            forgetPen()
            Log.w(TAG, "古いペンキャッシュを破棄: $addr")
        }

        // ①b システム設定に記録されたペンアドレス（miui_bluetooth_store_pen_address。
        //     BT 権限なしで読める）。実測: 28:CE:15:2B:CF:20 が保存されている
        try {
            Settings.Secure.getString(
                appCtx.contentResolver, "miui_bluetooth_store_pen_address"
            )?.trim()?.let { addr ->
                if (addr.matches(Regex("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}"))) {
                    report(adapter.getRemoteDevice(addr), "secure-settings")
                    return
                }
            }
        } catch (_: Exception) {}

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
        val hasConnect = appCtx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
        val candidates = ArrayList<BluetoothDevice>()
        if (hasConnect) {
            try { mgr.getConnectedDevices(BluetoothProfile.GATT)?.let { candidates.addAll(it) } }
            catch (_: Exception) {}
            if (Build.VERSION.SDK_INT >= 28) {
                try { mgr.getConnectedDevices(BluetoothProfile.HID_DEVICE)?.let { candidates.addAll(it) } }
                catch (_: Exception) {}
            }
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

    /**
     * キャッシュ済みアドレスが今もペンらしいか。
     * 名前が読めない場合（権限なし・未キャッシュ）は判定不能なので受け入れる
     * （その場合の失敗は接続時の [Listener.onPenError] で通知される）。
     */
    private fun isCachedPenValid(adapter: android.bluetooth.BluetoothAdapter, address: String): Boolean =
        try {
            val name = adapter.getRemoteDevice(address).name
            name == null || isFocusPenName(name)
        } catch (_: SecurityException) {
            true
        } catch (_: IllegalArgumentException) {
            false
        }

    private var scanCb: ScanCallback? = null
    private var scanScanner: android.bluetooth.le.BluetoothLeScanner? = null

    /** BLE スキャン。timeoutMs 内に見つからなければ null で返す */
    private fun startPenScan(adapter: android.bluetooth.BluetoothAdapter, timeoutMs: Long, onDone: (BluetoothDevice?) -> Unit) {
        // 前のスキャンが残ったまま新しいスキャンを始めると stopScan できず電池を食う
        cancelPenScan()
        val scanner = try { adapter.bluetoothLeScanner } catch (e: Exception) { null }
        if (scanner == null) { Log.w(TAG, "BLE scanner なし"); onDone(null); return }
        val delivered = java.util.concurrent.atomic.AtomicBoolean(false)
        val finish: (BluetoothDevice?) -> Unit = { d ->
            if (delivered.compareAndSet(false, true)) onDone(d)
        }
        var found: BluetoothDevice? = null
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (found != null) return
                val d = result.device
                val name = result.scanRecord?.deviceName
                    ?: try { d.name } catch (e: SecurityException) { null }
                val advUuids = result.scanRecord?.serviceUuids
                val hit = isFocusPenName(name)
                        || advUuids?.any { it.uuid == UUID_FE10_ADVERTISED } == true
                if (hit) {
                    found = d
                    cancelPenScan()
                    finish(d)
                }
            }
        }
        scanCb = cb
        scanScanner = scanner
        // スキャン権限を明示チェック（API31+: BLUETOOTH_SCAN / 〜API30: 位置情報）
        val denied = if (Build.VERSION.SDK_INT >= 31) {
            appCtx.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) !=
                PackageManager.PERMISSION_GRANTED
        } else {
            appCtx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) !=
                PackageManager.PERMISSION_GRANTED
        }
        if (denied) {
            Log.w(TAG, "スキャン権限なし — ④BLEスキャンをスキップ（②③で解決される）")
            cancelPenScan()
            finish(null)
            return
        }
        try {
            scanner.startScan(emptyList(), ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), cb)
            main.postDelayed({
                if (found == null) { cancelPenScan(); finish(null) }
            }, timeoutMs)
        } catch (e: SecurityException) {
            Log.w(TAG, "スキャン権限なし（BLUETOOTH_SCAN / 位置情報）: ${e.message}")
            cancelPenScan()
            finish(null)
        }
    }

    /** 進行中のスキャンを止める（多重起動・タイムアウト後の遅延通知対策） */
    private fun cancelPenScan() {
        val cb = scanCb
        val scanner = scanScanner
        scanCb = null
        scanScanner = null
        if (cb == null || scanner == null) return
        try { scanner.stopScan(cb) } catch (_: Exception) {}
    }

    // ============================================================
    // BLE: 送信（コマンド）
    // ============================================================

    /**
     * 振動。pattern は [HAPTIC_CLICK] / [HAPTIC_MEDIUM]。
     * @return 送信キューに受け付けたら true（未接続・ブリッジ未完了なら false）
     */
    fun vibrate(pattern: Byte = HAPTIC_CLICK): Boolean =
        writeCmd(byteArrayOf(0x5E, 0x02, pattern, 0x80.toByte()))

    /**
     * IMU/ジェスチャストリームの有効化（`5B0101` / `5B0100`）。
     * @return 送信キューに受け付けたら true
     */
    fun enableImuStream(on: Boolean): Boolean =
        writeCmd(byteArrayOf(0x5B, 0x01, if (on) 0x01 else 0x00))

    /**
     * fe11 へ 1 コマンドを送る（直列化キュー経由）。
     *
     * @return キューに受け付けたら true。未接続・ブリッジ未完了・[close] 後は false。
     *   GATT は非同期なので、true は「送信を開始できた」ことのみを意味する
     *   （実際の失敗は [Listener.onPenError] で通知）。
     */
    private fun writeCmd(data: ByteArray): Boolean {
        val ch = cmdChar
        val g = gatt
        if (ch == null || g == null || !bleConnected) {
            Log.w(TAG, "write skipped (not ready): ${data.toHex()}")
            return false
        }
        val exec = writeExec
        if (exec.isShutdown) {
            Log.w(TAG, "write skipped (closed): ${data.toHex()}")
            return false
        }
        return try {
            exec.execute {
                val c = cmdChar
                val gg = gatt
                if (c == null || gg == null || !bleConnected) return@execute
                try {
                    c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                    c.value = data
                    val started = gg.writeCharacteristic(c)
                    if (!started) {
                        Log.e(TAG, "writeCharacteristic が false を返した: ${data.toHex()}")
                        main.post { listener.onPenError(-1, "writeCharacteristic rejected") }
                    }
                    // GATT が連続 write を取りこぼさないよう最小限の間隔を空ける
                    Thread.sleep(30)
                } catch (e: SecurityException) {
                    Log.e(TAG, "writeCharacteristic 失敗: ${e.message}")
                    bleConnected = false
                    main.post { listener.onPenError(-1, "writeCharacteristic: ${e.message}") }
                } catch (_: InterruptedException) {}
            }
            true
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            Log.w(TAG, "write skipped (executor shutdown): ${data.toHex()}")
            false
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
        initWasRun = true
        val session = byteArrayOf(0xAB.toByte(), 0xCD.toByte(), 0x12, 0x34)
        val seq = buildInitSeq(session)
        Thread {
            runInitBlocking(seq, session, onDone)
        }.apply { name = "pen-init" }.start()
    }

    /**
     * 20 コマンドを ACK 待ちしながら順に送る。
     * BT 復帰時の自動再生とホストの [runInitSequence] が同時に走ると
     * `ackQueue.clear()` を奪い合って ACK を取りこぼすため、[initLock] で直列化する。
     */
    private fun runInitBlocking(
        seq: List<ByteArray>,
        session: ByteArray,
        onDone: ((okCount: Int, total: Int) -> Unit)?,
    ) = synchronized(initLock) {
        ackQueue.clear()
        var ok = 0
        for ((i, cmd) in seq.withIndex()) {
            ackQueue.clear()
            if (!writeCmd(cmd)) {
                Log.w(TAG, "init aborted at [${i + 1}/${seq.size}]: not ready")
                break
            }
            val acked = waitAck(cmd[0], 1200)
            if (acked) ok++
            Log.i(TAG, "init[${i + 1}/${seq.size}] ${cmd.toHex()} → ACK=$acked")
            try { Thread.sleep(60) } catch (_: InterruptedException) {}
        }
        Log.i(TAG, "init done: $ok/${seq.size} ACKed session=${session.toHex()}")
        main.post {
            listener.onInitComplete(ok, seq.size)   // 一括待ちはここが合図
            onDone?.invoke(ok, seq.size)
        }
    }

    private fun buildInitSeq(session: ByteArray): List<ByteArray> = PenInitSequence.build(session)

    /** ACK ルール: 先頭バイトが「コマンド先頭バイト | 0x80」（52→D2, 30→B0, 5B→DB …） */
    private fun waitAck(cmdFirst: Byte, timeoutMs: Long): Boolean {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (true) {
            val remain = deadline - SystemClock.uptimeMillis()
            if (remain <= 0) return false
            // ブロッキング取得（旧実装は poll() + continue のビジーウェイトで
            // ACK 欠落時に 1 コマンドあたり最大 1.2 秒 1 コアを占有していた）
            val f = try {
                ackQueue.poll(remain, TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            } ?: return false
            if (PenProtocol.isAckFor(cmdFirst, f)) return true
        }
    }

    // ============================================================
    // BLE: GATT コールバック
    // ============================================================

    private var pendingQueue: List<BluetoothGattCharacteristic> = emptyList()
    private var pendingIdx = 0

    private val gattCb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile_CONNECTED -> {
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        // エラー状態の GATT クライアントは close しないと枠（端末あたり最大 32）を
                        // 解放しない。要求を続けても notify は来ないため即座に諦める。
                        Log.e(TAG, "connect 失敗 status=$status → close")
                        main.post { listener.onPenError(status, "connect status=$status") }
                        try { g.close() } catch (_: Exception) {}
                        if (gatt === g) { gatt = null; cmdChar = null }
                        return
                    }
                    try { g.requestMtu(517) } catch (e: SecurityException) { Log.e(TAG, "${e.message}") }
                }
                BluetoothProfile_DISCONNECTED -> {
                    bleConnected = false
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        main.post { listener.onPenError(status, "disconnect status=$status") }
                    }
                    main.post { listener.onPenDisconnected() }
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            Log.i(TAG, "MTU=$mtu")
            try { g.discoverServices() } catch (e: SecurityException) { Log.e(TAG, "${e.message}") }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.e(TAG, "discoverServices 失敗 status=$status")
                main.post { listener.onPenError(status, "discoverServices status=$status") }
                return
            }
            val queue = ArrayList<BluetoothGattCharacteristic>()
            var fe12: BluetoothGattCharacteristic? = null
            g.getService(SVC_FE10)?.let { svc ->
                cmdChar = svc.getCharacteristic(CHR_FE11)
                fe12 = svc.getCharacteristic(CHR_FE12)
                fe12?.let { queue.add(it) }
            }
            if (cmdChar == null || fe12 == null) {
                // サービスが見つからないまま「接続済み」にすると無言で死ぬ
                Log.e(TAG, "ペンサービス fe10/fe11/fe12 が見つからない")
                main.post { listener.onPenError(-1, "pen GATT service not found (fe10/fe11/fe12)") }
                return
            }
            g.getService(SVC_BAT)?.getCharacteristic(CHR_BAT)?.let { queue.add(it) }
            subscribeNext(g, queue, 0)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                // 購読失敗を「接続済み」として扱わない（notify が来ないまま
                // bleConnected=true になり、以降イベントが無言で落ちるのを防ぐ）
                Log.e(TAG, "notify 購読失敗 status=$status uuid=${d.uuid}")
                main.post { listener.onPenError(status, "notify subscribe failed (${d.uuid})") }
                return
            }
            subscribeNext(g, pendingQueue, pendingIdx + 1)
        }

        private fun subscribeNext(g: BluetoothGatt, queue: List<BluetoothGattCharacteristic>, idx: Int) {
            if (idx >= queue.size) {
                bleConnected = true
                Log.i(TAG, "Pen bridge ready")
                main.post { listener.onPenConnected() }
                // BT 復帰後の再接続では init も自動再生する（ストリーム/セッション復元）
                if (initWasRun) runInitSequence()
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
                // 握り潰すと購読が途中で止まったまま awaitConnected が
                // タイムアウトまで待つだけになるため、必ず通知する
                Log.e(TAG, "notify 設定失敗: ${e.message}")
                main.post { listener.onPenError(-1, "notify subscribe: ${e.message}") }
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
            // 生フレーム（ACK 含む全て）を観察用に配送（IMU 50Hz では重いので停止可能に）
            if (emitRawFrames) main.post { listener.onRawFe12Frame(v.copyOf()) }
            if ((b0.toInt() and 0x80) != 0) {
                ackQueue.offer(v)   // ACK 形式
                if (b0.toInt() == 0x81 && v.size >= 4) {
                    // バージョン照会（cmd#3 `0100`）の ACK `81-02-71-03`
                    penVersionHex = v.drop(2).joinToString(" ") { "%02X".format(it) }
                }
            }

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
                // 登録は PID 単位で 1 回しか通らない（SDK_SPEC §7-3）。
                // 再バインド時は再登録せず、機能トグルの戻り値で生存確認する。
                if (!engineRegistered) {
                    engineRegistered = engineRegister(cb, appCtx.packageName)
                    if (!engineRegistered) Log.w(TAG, "engineRegister 拒否（同一 PID の再登録は不可）")
                }
                val film = engineSetFeature(FEATURE_TOUCHFILM, true)   // ジェスチャ配送スイッチ
                val posture = engineSetFeature(FEATURE_POSTURE, true)  // IMU 姿勢
                if (film == 0 && posture == 0) {
                    engineReady = true
                    main.post { listener.onEngineBound() }
                } else {
                    // 旧実装は戻り値を無視して必ず onEngineBound() を発火していた
                    Log.e(TAG, "engine 機能トグル失敗 touchFilm=$film posture=$posture")
                    main.post {
                        listener.onPenError(
                            -3,
                            "PencilEngine feature toggle failed (touchFilm=$film, posture=$posture)"
                        )
                    }
                }
            }
            override fun onServiceDisconnected(name: ComponentName) {
                engineBinder = null
                engineReady = false
                Log.w(TAG, "PencilEngine disconnected")
                main.post { listener.onEngineDisconnected() }
                // システム側の再起動などで切れた場合は張り直す（再登録は engineRegistered でスキップ）
                if (autoRecovery && !closed) {
                    engineConn?.let { c -> try { appCtx.unbindService(c) } catch (_: Exception) {} }
                    engineConn = null
                    main.postDelayed({
                        if (engineConn == null && !closed) bindEngine()
                    }, 1000)
                }
            }
        }
        engineConn = conn
        try {
            val ok = appCtx.bindService(intent, conn, Context.BIND_AUTO_CREATE)
            Log.i(TAG, "bindService(直接) → $ok")
            if (!ok) {
                engineConn = null
                main.post { listener.onPenError(-3, "bindService(com.xiaomi.touchservice) failed") }
            }
        } catch (e: Exception) {
            engineConn = null
            Log.e(TAG, "bindService 例外: ${e.message}")
            main.post { listener.onPenError(-3, "bindService failed: ${e.message}") }
        }
    }

    fun engineUnbind() {
        engineConn?.let { try { appCtx.unbindService(it) } catch (_: Exception) {} }
        engineConn = null
        engineBinder = null
        engineCallback = null
        engineReady = false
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

        private fun ByteArray.toHex(): String = joinToString("") { "%02X".format(it) }
    }
}

// ============================================================
// 判定ロジック（JVM ユニットテストから検証する internal API）
// SDK 本体は 1 ファイルのまま、Android に依存しない部分だけをここに切り出す
// ============================================================

/** ペン名に含まれるキーワード（自動発見） */
internal const val FOCUS_PEN_NAME_KEYWORD = "focus pen"

/** デバイス名が Xiaomi Focus Pen らしいか（大小文字無視） */
internal fun isFocusPenName(name: String?): Boolean =
    name != null && name.lowercase().contains(FOCUS_PEN_NAME_KEYWORD)

/**
 * fe12 ACK の照合ルール。
 * 先頭バイトが「コマンド先頭バイト | 0x80」（52→D2, 30→B0, 5B→DB …）。
 */
internal object PenProtocol {
    /** コマンド先頭バイト → 期待する ACK 先頭バイト */
    fun ackByteFor(cmdFirst: Byte): Int = (cmdFirst.toInt() and 0xFF) or 0x80

    /** [frame] が [cmdFirst] で始まるコマンドへの ACK か */
    fun isAckFor(cmdFirst: Byte, frame: ByteArray): Boolean =
        frame.isNotEmpty() && (frame[0].toInt() and 0xFF) == ackByteFor(cmdFirst)
}

/** 20 コマンドの init シーケンス（SDK_SPEC §4-3）。 */
internal object PenInitSequence {
    /** @param session 4 バイトのセッションID（システムの 9B6FEF43 と衝突しない独自値） */
    fun build(session: ByteArray): List<ByteArray> {
        require(session.size == 4) { "session must be 4 bytes, was ${session.size}" }
        return listOf(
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
    }

    private fun String.hexToBytes(): ByteArray =
        ByteArray(length / 2) { i -> substring(i * 2, i * 2 + 2).toInt(16).toByte() }
}

/**
 * スタイラス設定（Settings.System）の書き込み可否ルール。
 * 任意のキーを書き換えないための検証をここに集約する。
 */
internal object StylusWriteRules {
    /** 書き込みを許可するキー（HALL_STATUS / ENGINE_VERSION などの読み取り専用キーは除外） */
    val WRITABLE_KEYS: Set<String> = setOf(
        FocusPenSdk.StylusKey.DOUBLE_CLICK,
        FocusPenSdk.StylusKey.PINCH,
        FocusPenSdk.StylusKey.HOVER_ENABLE,
        FocusPenSdk.StylusKey.BRUSH_PREVIEW,
        FocusPenSdk.StylusKey.QUICK_NOTE_SCREEN_OFF,
        FocusPenSdk.StylusKey.HANDWRITING_ENABLE,
    )

    /** 書き込み可否の判定結果 */
    enum class Result { OK, UNKNOWN_KEY, OUT_OF_RANGE, BLOCKED_ZERO }

    /** ジェスチャに機能ID（0〜5）を割り当てるキーか */
    fun isAssignmentKey(key: String): Boolean =
        key == FocusPenSdk.StylusKey.DOUBLE_CLICK || key == FocusPenSdk.StylusKey.PINCH

    /**
     * @param allowUnsafe true なら値 0 の書き込みも許可（復元用）
     */
    fun check(key: String, value: Int, allowUnsafe: Boolean): Result {
        if (key !in WRITABLE_KEYS) return Result.UNKNOWN_KEY
        if (!isAssignmentKey(key)) return Result.OK
        if (value < 0 || value > 5) return Result.OUT_OF_RANGE
        if (value == 0 && !allowUnsafe) return Result.BLOCKED_ZERO
        return Result.OK
    }
}
