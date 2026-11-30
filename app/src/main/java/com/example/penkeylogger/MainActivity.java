package com.example.penkeylogger;

import android.Manifest;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.widget.*;

import moe.shizuku.priv.api.IPencilUserServiceCallback;

public class MainActivity extends Activity
        implements XiaomiFocusPenBridge.Listener {

    private static final String TAG = "PenKey";
    /** テスト用ダミー（有効な MAC 形式。実機のアドレスは connectAuto() で自動解決する） */
    private static final String PEN_ADDRESS = "00:11:22:33:44:55";
    private static final int REQ_PERMISSION = 1;
    private static final int REQ_SHIZUKU = 2;

    private TextView tv;
    private TextView batteryLabel;
    private View hoverIndicator;
    private ScrollView logScroll;   // ログの自動スクロール用
    private XiaomiFocusPenBridge pen;

    // ==== PencilEngine 用 ====
    private ServiceConnection engineConn;
    private IBinder engineBinder;
    // probeEngine が他プロセスへ渡す Binder。参照を残さないと GC で切れる
    private final java.util.List<EngineCallback> engineCallbacks =
        new java.util.ArrayList<>();

    // triggerFunction でトグルした機能の状態（0=ColorPick 1=Posture 2=TouchFilm）
    private final boolean[] featureOn = new boolean[4];
    // 自前 BLE で有効化した 0x0032 IMU ストリームの状態
    private boolean imuStreamOn = false;

    // Shizuku UserService への接続先（コールバック登録に使用）
    private moe.shizuku.priv.api.IPencilUserService userService;
    private rikka.shizuku.Shizuku.UserServiceArgs userServiceArgs;
    private ServiceConnection userServiceConn;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(48, 48, 48, 48);

        batteryLabel = new TextView(this);
        batteryLabel.setTextSize(18);
        batteryLabel.setText("Battery: --");
        root.addView(batteryLabel);

        hoverIndicator = new View(this);
        hoverIndicator.setBackgroundColor(0xFFCCCCCC);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, 120);
        lp.topMargin = 24;
        root.addView(hoverIndicator, lp);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setPadding(0, 24, 0, 24);

        Button btnConnect = new Button(this);
        btnConnect.setText("Connect Pen");
        btnConnect.setOnClickListener(v -> {
            // 権限が未許可のまま connectGatt() を呼ぶと SecurityException で落ちる
            if (!hasBtConnectPermission()) {
                log("BLUETOOTH_CONNECT 権限をリクエストします（許可後に自動接続）");
                requestBtPermission();
                return;
            }
            connectPen();
        });
        btnRow.addView(btnConnect);

        Button btnEngine = new Button(this);
        btnEngine.setText("Bind Engine");
        btnEngine.setOnClickListener(v -> bindPencilEngine());
        btnRow.addView(btnEngine);

        Button btnVib = new Button(this);
        btnVib.setText("Vibrate");
        btnVib.setOnClickListener(v -> {
            if (pen.isConnected()) {
                pen.vibrate(XiaomiFocusPenBridge.HAPTIC_CLICK);
            } else {
                log("BLE not connected");
            }
        });
        btnRow.addView(btnVib);

        root.addView(btnRow);

        // triggerFunction の機能トグル（0=ColorPick 1=Posture 2=TouchFilm）
        LinearLayout btnRow2 = new LinearLayout(this);
        btnRow2.setOrientation(LinearLayout.HORIZONTAL);
        btnRow2.setPadding(0, 0, 0, 24);

        Button btnFilm = new Button(this);
        btnFilm.setText("TouchFilm");
        btnFilm.setOnClickListener(v -> toggleFeature(2, "TouchFilm"));
        btnRow2.addView(btnFilm);

        Button btnPosture = new Button(this);
        btnPosture.setText("Posture");
        btnPosture.setOnClickListener(v -> toggleFeature(1, "Posture"));
        btnRow2.addView(btnPosture);

        Button btnColor = new Button(this);
        btnColor.setText("ColorPick");
        btnColor.setOnClickListener(v -> toggleFeature(0, "ColorPick"));
        btnRow2.addView(btnColor);

        Button btnImu = new Button(this);
        btnImu.setText("IMU");
        btnImu.setOnClickListener(v -> {
            imuStreamOn = !imuStreamOn;
            if (pen.isConnected()) {
                pen.enableImuStream(imuStreamOn);
                log((imuStreamOn ? "✅ " : "⏹ ") + "IMU stream → "
                        + (imuStreamOn ? "ON (5B0101)" : "OFF (5B0100)"));
            } else {
                log("BLE not connected");
                imuStreamOn = !imuStreamOn;
            }
        });
        btnRow2.addView(btnImu);

        Button btnInit = new Button(this);
        btnInit.setText("INIT");
        btnInit.setOnClickListener(v -> {
            if (!pen.isConnected()) { log("BLE not connected"); return; }
            log("init シーケンス（20コマンド）を再生します…");
            pen.runInitSequence(() -> {
                imuStreamOn = true;
                log("✅ init 完了 → IMU/ジェスチャストリーム有効 (0x0032 を観測します)");
            });
        });
        btnRow2.addView(btnInit);

        root.addView(btnRow2);

        tv = new TextView(this);
        tv.setTextSize(11);
        tv.setText("=== Xiaomi Focus Pen SDK ===\n");
        ScrollView sv = new ScrollView(this);
        logScroll = sv;   // log() の自動スクロール用
        sv.addView(tv);
        root.addView(sv, new LinearLayout.LayoutParams(-1, 0, 1));

        setContentView(root);
        // ★自動発見検証: Kotlin SDK（connectAuto）のみでペンを見つけて接続する
        PenSmokeTest.start(this);
        pen = new XiaomiFocusPenBridge(this, this);







        // Shizuku の権限リクエスト結果を受け取り、許可されたら自動でバインドし直す
        try {
            rikka.shizuku.Shizuku.addRequestPermissionResultListener(
                (requestCode, grantResult) -> {
                    if (requestCode != REQ_SHIZUKU) return;
                    // コールバックは Shizuku のバインダースレッドで来ることがあるので
                    // バインド系の処理は UI スレッドへ回す
                    runOnUiThread(() -> {
                        if (grantResult == PackageManager.PERMISSION_GRANTED) {
                            log("✅ Shizuku 権限が許可されました");
                            bindPencilEngine();
                        } else {
                            log("❌ Shizuku 権限が拒否されました");
                        }
                    });
                });
        } catch (Throwable t) {
            // Shizuku 未導入でもアプリ起動自体は止めない
            Log.w(TAG, "Shizuku listener 登録失敗: " + t);
        }
    }

    @Override
    protected void onDestroy() {
        // ServiceConnection / UserService を放っておくとリークする
        if (engineConn != null) {
            try { unbindService(engineConn); } catch (Exception ignored) {}
            engineConn = null;
            engineBinder = null;
        }
        if (userServiceConn != null && userServiceArgs != null) {
            try {
                rikka.shizuku.Shizuku.unbindUserService(
                    userServiceArgs, userServiceConn, false);
            } catch (Exception ignored) {}
            userServiceConn = null;
            userServiceArgs = null;
            userService = null;
        }
        if (pen != null) pen.disconnect();
        super.onDestroy();
    }

    private void connectPen() {
        pen.connect(PEN_ADDRESS);
        log("Connecting BLE to " + PEN_ADDRESS + " ...");
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_PERMISSION) return;
        if (grantResults.length > 0
                && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            connectPen();
        } else {
            log("❌ BLUETOOTH_CONNECT が拒否されました");
        }
    }

    private void log(String s) {
        Log.d(TAG, s);
        runOnUiThread(() -> {
            tv.append(s + "\n");
            // 自動スクロール: 常に最下部を表示する
            if (logScroll != null) {
                logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
            }
        });
    }

    /**
     * Android 12 (S) 未満には BLUETOOTH_CONNECT 権限は存在せず、
     * checkSelfPermission() は常に DENIED を返す。そのまま条件にすると
     * Android 11 以下で「接続」ボタンが永远に押せなくなる。
     */
    private boolean hasBtConnectPermission() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
            return checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                    == PackageManager.PERMISSION_GRANTED;
        }
        // それ未満はインストール時の BLUETOOTH 権限で足りる
        return true;
    }

    private void requestBtPermission() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S) return;
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                new String[]{Manifest.permission.BLUETOOTH_CONNECT}, REQ_PERMISSION);
        }
    }

    // ==================== PencilEngine バインド ====================

    /**
     * Shizuku の UserService で PencilUserService を起動し、イベントを受け取る。
     * コールバック登録を忘れるとイベントが 1 件も来ないので必ず setCallback() する。
     * Shizuku が使えない環境では通常アプリとしての bindService にフォールバックする。
     */
    /**
     * PencilEngine へのバインド Intent。
     *
     * ★ action 指定（touchservice.intent.bind）で解決すると `.TouchService` に当たり、
     *   こちらは `exported=false` なので shell でも通常アプリでも必ず拒否される
     *   （info.md 7-3 の SecurityException の正体）。
     * ★ 真の対象は `.pencilengine.PencilEngineManagerService` で、
     *   `exported=true`・permission 属性なし・intent-filter なし。
     *   → つまり明示 Component で指定すれば **通常アプリでもバインド可能**。
     */
    private Intent pencilEngineIntent() {
        Intent intent = new Intent("touchservice.intent.bind");
        intent.setComponent(new ComponentName("com.xiaomi.touchservice",
            "com.xiaomi.touchservice.pencilengine.PencilEngineManagerService"));
        return intent;
    }

    private void bindPencilEngine() {
        if (engineConn != null) {
            log("既に PencilEngine をバインド済みです");
            return;
        }

        // 1) 通常アプリとして直接バインド（権限チェックを素通りできるなら Shizuku 不要）
        if (bindTouchServiceDirect()) return;

        // 2) 失敗した場合のみ Shizuku UserService 経由を試す
        boolean shizukuReady;
        try {
            shizukuReady = rikka.shizuku.Shizuku.pingBinder();
        } catch (Throwable t) {
            shizukuReady = false; // Shizuku 非導入でも落ちないように
        }
        if (!shizukuReady) {
            log("⚠ Shizuku not running");
            return;
        }

        int shizukuPermission;
        try {
            shizukuPermission = rikka.shizuku.Shizuku.checkSelfPermission();
        } catch (Throwable t) {
            log("⚠ Shizuku 権限確認に失敗 (" + t + ")");
            return;
        }
        if (shizukuPermission != PackageManager.PERMISSION_GRANTED) {
            log("⚠ Shizuku 権限が未許可 → リクエストします（許可後に自動でバインドします）");
            rikka.shizuku.Shizuku.requestPermission(REQ_SHIZUKU);
            return;
        }

        // Shizuku の UserService（shell権限）を作成
        if (userServiceConn != null) {
            log("既に UserService をバインド済みです");
            return;
        }
        userServiceArgs =
            new rikka.shizuku.Shizuku.UserServiceArgs(
                new ComponentName("com.example.penkeylogger",
                    "com.example.penkeylogger.PencilUserService"))
                .daemon(false)
                .processNameSuffix("pencil")
                .debuggable(BuildConfig.DEBUG)
                .version(1);

        userServiceConn = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder service) {
                log("✅ Shizuku UserService started");
                try {
                    userService = moe.shizuku.priv.api.IPencilUserService
                        .Stub.asInterface(service);

                    // ★コールバックを登録（これがないとイベントが来ない）
                    userService.setCallback(new IPencilUserServiceCallback.Stub() {
                        @Override
                        public void onEngineEvent(int code, int a, int b,
                                                   int c, String data) {
                            log("🔔 PencilEvent code=" + code
                                    + " [" + a + "," + b + "," + c + "] " + data);
                        }

                        @Override
                        public void onEngineStatus(String message) {
                            log("[Engine] " + message);
                        }
                    });

                    // バインド指示
                    userService.bindPencilEngine();
                } catch (Exception e) {
                    log("❌ " + e.getMessage());
                }
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                userService = null;
                userServiceConn = null;
                userServiceArgs = null;
                log("❌ Shizuku UserService disconnected");
            }
        };

        try {
            rikka.shizuku.Shizuku.bindUserService(userServiceArgs, userServiceConn);
        } catch (Exception e) {
            log("❌ bindUserService failed: " + e.getMessage());
            userServiceConn = null;
            userServiceArgs = null;
        }
    }

    /**
     * 自プロセスから touchservice の PencilEngineManagerService にバインドする。
     * 成功（= 許可されて attach 出来た）なら true。
     *
     * action で解決すると exported=false の .TouchService に当たって
     * SecurityException / PERMISSION_DENIED になるので、必ず明示 Component を使う。
     */
    private boolean bindTouchServiceDirect() {
        Intent intent = pencilEngineIntent();

        ServiceConnection conn = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder service) {
                engineBinder = service;
                log("✅ PencilEngine BOUND: " + name.getClassName());
                probeEngine(service);
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
                engineBinder = null;
                engineConn = null;
                log("❌ PencilEngine disconnected");
            }
        };

        try {
            boolean ok = bindService(intent, conn, Context.BIND_AUTO_CREATE);
            log("bindService(直接) → " + ok);
            if (ok) {
                engineConn = conn;
                return true;
            }
            log("⚠ 直接バインドは失敗 → Shizuku 経由を試す");
            return false;
        } catch (Exception e) {
            log("❌ " + e.getClass().getSimpleName() + ": " + e.getMessage());
            return false;
        }
    }

    private static final String ENGINE_DESC =
        "com.xiaomi.touchservice.pencilengine.IPencilEngine";
    private static final String CALLBACK_DESC =
        "com.xiaomi.touchservice.pencilengine.IPencilEngineCallback";

    /** 登録に使う transaction 番号（probe で確定する） */
    private int registerTxn = -1;       // registerListenerByPackageName(cb, String)
    private int registerNoPkgTxn = -1;  // registerListener(cb)
    private int triggerTxn = -1;        // triggerFunction(int,int) → int
    private int unregisterTxn = -1;     // unregisterListener() ※呼ぶと登録が消える

    /**
     * IPencilEngine の実体（TouchService.apk の dex から確定した定義）:
     *   void registerListener(IPencilEngineCallback cb)
     *   void registerListenerByPackageName(IPencilEngineCallback cb, String pkg)
     *   int  triggerFunction(int a, int b)
     *   void unregisterListener()
     *
     * Stub.onTransact は「enforceInterface → 引数読み出し → enforceNoDataAvail →
     * メソッド本体」という順なので、引数を積み違えた transaction は
     * enforceNoDataAvail で弾かれ、**メソッド本体は実行されない**（副作用ゼロ）。
     * だから「(binder, string) を送って完全消費できた transaction」だけが
     * registerListenerByPackageName と確定できる。
     */
    private void probeEngine(IBinder binder) {
        EngineCallback cbPkg = new EngineCallback("pkg");
        EngineCallback cbNopkg = new EngineCallback("nopkg");
        engineCallbacks.add(cbPkg);   // 参照を保持しないと GC でコールバックが切れる
        engineCallbacks.add(cbNopkg);

        // 残存バイト数 [txn]（-1 = 未計測、-2 = 完全消費）
        int[] unreadA = new int[9];
        int[] unreadB = new int[9];
        int[] replyB  = new int[9];

        // ---- Phase A: (callback, packageName) を全 txn に送る ----
        for (int txn = 1; txn <= 8; txn++) {
            unreadA[txn] = send(binder, txn, cbPkg, "com.example.penkeylogger");
        }

        // ---- Phase B: (int, int) を全 txn に送る ----
        for (int txn = 1; txn <= 8; txn++) {
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(ENGINE_DESC);
                data.writeInt(0);
                data.writeInt(0);
                boolean ok = binder.transact(txn, data, reply, 0);
                if (!ok) { unreadB[txn] = -3; continue; }
                reply.setDataPosition(0);
                reply.readException();
                unreadB[txn] = -2;
                replyB[txn] = reply.dataSize();
                log("txn#" + txn + " (int,int) → 完全消費 reply=" + reply.dataSize() + "B"
                        + (reply.dataSize() >= 8 ? " 返り値=" + reply.readInt() : ""));
            } catch (Exception e) {
                int u = unreadOf(e.getMessage());
                unreadB[txn] = u;
                log("txn#" + txn + " (int,int) → "
                        + (u >= 0 ? "残存" + u + "B" : e.getClass().getSimpleName()));
            } finally {
                data.recycle();
                reply.recycle();
            }
        }

        // ---- 判定 ----
        //  * (A) 残存56B ………………… String を読まず binder のみ読んだ → registerListener
        //  * (B) 返り値あり ……………… int を返す → triggerFunction
        //  * (A)(B) とも完全消費 ………… 0引数(unregister は enforce 無し) か (binder,String) の
        //                                どちらか → Phase C で判別
        int[] ambiguous = new int[9];
        int nAmb = 0;
        for (int txn = 1; txn <= 8; txn++) {
            boolean cleanA = unreadA[txn] == -2;
            boolean cleanB = unreadB[txn] == -2;
            if (cleanB && replyB[txn] >= 8 && triggerTxn < 0) {
                triggerTxn = txn;
            } else if (unreadA[txn] == 56 && registerNoPkgTxn < 0) {
                registerNoPkgTxn = txn;
            } else if (cleanA && cleanB) {
                ambiguous[nAmb++] = txn;
            }
        }

        // ---- Phase C: (callback, packageName, int) を送る ----
        //   registerListenerByPackageName は enforceNoDataAvail があるので残存1Bで弾かれる。
        //   unregisterListener は引数0・enforce 無しなので常に完全消費。
        for (int i = 0; i < nAmb; i++) {
            int txn = ambiguous[i];
            Parcel data = Parcel.obtain();
            Parcel reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(ENGINE_DESC);
                data.writeStrongBinder(cbPkg);
                data.writeString("com.example.penkeylogger");
                data.writeInt(99);
                boolean ok = b(binder).transact(txn, data, reply, 0);
                if (ok) {
                    reply.setDataPosition(0);
                    reply.readException();
                    // 完全消費 = enforce 無し = 引数0 = unregisterListener
                    if (unregisterTxn < 0) unregisterTxn = txn;
                    log("txn#" + txn + " (binder,String,int) → 完全消費 = unregisterListener");
                }
            } catch (Exception e) {
                int u = unreadOf(e.getMessage());
                if (u == 4 && registerTxn < 0) {
                    // binder + String を読み終えて末尾の int(4B) だけ残存
                    registerTxn = txn;
                    log("txn#" + txn + " (binder,String,int) → 残存4B = "
                            + "registerListenerByPackageName ✓");
                } else {
                    log("txn#" + txn + " (binder,String,int) → "
                            + (u >= 0 ? "残存" + u + "B" : e.getClass().getSimpleName()));
                }
            } finally {
                data.recycle();
                reply.recycle();
            }
        }
        log("★ registerListenerByPackageName = txn#" + registerTxn
                + " / registerListener = txn#" + registerNoPkgTxn
                + " / triggerFunction = txn#" + triggerTxn
                + " / unregisterListener = txn#" + unregisterTxn);

        // ---- 本登録（★ これが最後に来る必要がある。unregister の発火で消えるため）----
        // パラメータの意味が「登録したアプリ名」なのか「購読対象のフォアグラウンドアプリ名」なのか
        // 判明していないので、まず ByPackageName で自アプリを登録し、
        // 最後にパッケージ指定なしの registerListener で上書き＝無条件版を残す。
        registerByPackageName(cbPkg, "com.example.penkeylogger");
        registerNoPackage(cbNopkg);

        // ---- 自己テスト: 登録済みコールバックにエンジンから何か飛んでくるか ----
        // triggerFunction(f, v): f=0 ColorPick(自動有効化) / f=1 Posture / f=2 TouchFilm
        //   ※ f=0 を呼ぶと ColorPick の浮遊ウィンドウが有効化されるので注意
        int film = triggerFunction(2, 1);
        log("✅ triggerFunction(2,1) TouchFilm 有効化 → " + film);
        featureOn[2] = film == 0;
        int pos = triggerFunction(1, 1);
        log("✅ triggerFunction(1,1) Posture 有効化 → " + pos);
        featureOn[1] = pos == 0;
        log("--- probe done ---");
    }

    /** triggerFunction(f, on/off) で機能をトグルする */
    private void toggleFeature(int f, String name) {
        if (b(engineBinder) == null || triggerTxn < 0) {
            log("⚠ エンジン未バインド（Bind Engine を先に）");
            return;
        }
        boolean on = !featureOn[f];
        int r = triggerFunction(f, on ? 1 : 0);
        if (r == 0) {
            featureOn[f] = on;
            log((on ? "✅ " : "⏹ ") + name + " → " + (on ? "ON" : "OFF"));
        } else {
            log("❌ " + name + " トグル失敗 → " + r + "（-1 = 未登録）");
        }
    }

    /** transaction に (callback, packageName) を積んで送り、残存バイト数を返す（-2 = 完全消費） */
    private int send(IBinder binder, int txn, EngineCallback cb, String pkg) {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(ENGINE_DESC);
            data.writeStrongBinder(cb);        // ★ 先に binder
            data.writeString(pkg);             // ★ 後に String
            boolean ok = b(binder).transact(txn, data, reply, 0);
            if (!ok) {
                log("txn#" + txn + " → UNKNOWN_TRANSACTION (未実装)");
                return -3;
            }
            reply.setDataPosition(0);
            reply.readException();
            log("txn#" + txn + " (binder,String) → ✅ 完全消費 reply=" + reply.dataSize() + "B");
            return -2;
        } catch (Exception e) {
            int u = unreadOf(e.getMessage());
            log("txn#" + txn + " (binder,String) → "
                    + (u >= 0 ? "残存" + u + "B" : e.getClass().getSimpleName()));
            return u;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private IBinder b(IBinder def) {
        IBinder live = engineBinder;
        return live != null ? live : def;
    }

    /** registerListenerByPackageName(cb, pkg) を呼ぶ */
    private void registerByPackageName(EngineCallback cb, String pkg) {
        if (registerTxn < 0) { log("⚠ registerTxn 未特定"); return; }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            IBinder bn = b(engineBinder);
            if (bn == null) { log("❌ engineBinder 未接続"); return; }
            data.writeInterfaceToken(ENGINE_DESC);
            data.writeStrongBinder(cb);
            data.writeString(pkg);
            boolean ok = bn.transact(registerTxn, data, reply, 0);
            reply.setDataPosition(0);
            reply.readException();
            log("✅ registerListenerByPackageName(\"" + pkg + "\") → ok=" + ok);
        } catch (Exception e) {
            log("❌ registerByPackageName(\"" + pkg + "\") "
                    + e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    /** registerListener(cb) を呼ぶ（パッケージ指定なし＝無条件版） */
    private void registerNoPackage(EngineCallback cb) {
        if (registerNoPkgTxn < 0) { log("⚠ registerListener txn 未特定"); return; }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            IBinder bn = b(engineBinder);
            if (bn == null) { log("❌ engineBinder 未接続"); return; }
            data.writeInterfaceToken(ENGINE_DESC);
            data.writeStrongBinder(cb);
            boolean ok = bn.transact(registerNoPkgTxn, data, reply, 0);
            reply.setDataPosition(0);
            reply.readException();
            log("✅ registerListener(cb) → ok=" + ok);
        } catch (Exception e) {
            log("❌ registerListener " + e.getClass().getSimpleName()
                    + ": " + e.getMessage());
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    /** triggerFunction(a, b) → int */
    private int triggerFunction(int a, int bb) {
        if (triggerTxn < 0) return Integer.MIN_VALUE;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            IBinder bn = b(engineBinder);
            if (bn == null) return Integer.MIN_VALUE;
            data.writeInterfaceToken(ENGINE_DESC);
            data.writeInt(a);
            data.writeInt(bb);
            boolean ok = bn.transact(triggerTxn, data, reply, 0);
            if (!ok) return Integer.MIN_VALUE;
            reply.setDataPosition(0);
            reply.readException();
            return reply.dataAvail() >= 4 ? reply.readInt() : 0;
        } catch (Exception e) {
            log("❌ triggerFunction " + e.getClass().getSimpleName() + ": " + e.getMessage());
            return Integer.MIN_VALUE;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    /** "Parcel data not fully consumed, unread size: 60" の 60 を取り出す（無ければ -1） */
    private static int unreadOf(String msg) {
        if (msg == null) return -1;
        int i = msg.lastIndexOf("unread size:");
        if (i < 0) return -1;
        try {
            return Integer.parseInt(
                msg.substring(i + 12).trim().replaceAll("[^0-9]", ""));
        } catch (Exception e) {
            return -1;
        }
    }

    /** readException 直後の残りを String として読んでみる（String 返り値の検出用） */
    private static String readUnknown(Parcel p) {
        try {
            if (p.dataAvail() <= 0) return "(なし)";
            return "\"" + p.readString() + "\" (残り " + p.dataAvail() + "B)";
        } catch (Exception e) {
            return "(読めない: " + e.getClass().getSimpleName() + ")";
        }
    }

    private static String hex(byte[] b) {
        if (b == null) return "(marshall 不可)";
        StringBuilder sb = new StringBuilder(b.length * 3);
        for (int i = 0; i < b.length; i++) {
            if (i > 0) {
                if (i % 16 == 0) sb.append('\n');
                else if (i % 4 == 0) sb.append(' ');
            }
            sb.append(String.format("%02X", b[i]));
        }
        return sb.toString();
    }

    /** ペンエンジンからのイベントを受け取る（実体は IPencilEngineCallback.onChange(int,int,int)） */
    private class EngineCallback extends android.os.Binder {
        final String id;
        EngineCallback(String id) { this.id = id; }
        @Override
        protected boolean onTransact(int code, Parcel data,
                                     Parcel reply, int flags) {
            return handleCallback(code, data, reply, flags);
        }

        private boolean handleCallback(int code, Parcel data, Parcel reply, int flags) {
            try {
                data.enforceInterface(CALLBACK_DESC);
                int avail = data.dataAvail();
                byte[] raw = null;
                try { raw = data.marshall(); } catch (Throwable ignored) {}

                int ints = Math.min(avail / 4, 12);
                StringBuilder sb = new StringBuilder();
                StringBuilder hx = new StringBuilder();
                for (int i = 0; i < ints; i++) {
                    int iv = data.readInt();
                    if (i > 0) { sb.append(','); hx.append(','); }
                    sb.append(iv);
                    hx.append(String.format("0x%08X", iv));
                }
                log("🔔 PencilEvent cb=" + id + " txn=" + code + " avail=" + avail + "B ["
                        + sb + "]  hex=[" + hx + "]"
                        + (avail % 4 != 0 ? "  raw=" + hex(raw) : ""));
                if (avail > 0 && avail % 4 != 0) {
                    // 4 の倍数でなければ int 列ではない（String 等が混ざる）
                    try {
                        data.setDataPosition(0);
                        data.enforceInterface(CALLBACK_DESC);
                        log("    末尾 String=" + data.readString());
                    } catch (Throwable ignored) {}
                }
            } catch (Throwable t) {
                log("🔔 PencilEvent parse error code=" + code + " " + t);
            }
            return true;
        }
    }

    // ==================== PenBridge.Listener ====================

    @Override public void onPenConnected() { log("✅ Pen BLE connected"); }
    @Override public void onPenDisconnected() { log("❌ Pen BLE disconnected"); }

    @Override
    public void onHoverProximity() {
        log("🔍 HOVER (pen near screen)");
        hoverIndicator.setBackgroundColor(0xFF4CAF50);
        hoverIndicator.postDelayed(() ->
            hoverIndicator.setBackgroundColor(0xFFCCCCCC), 3000);
    }

    @Override public void onButtonPressed() { log("🔘 BUTTON down (squeeze検知)"); }
    @Override public void onButtonReleased() { log("🔘 BUTTON up"); }

    /** 0x0032 IMU フレーム（50Hz）。ログ流量制限のため 1秒に1本だけ表示 */
    private long lastImuLog = 0;

    @Override
    public void onImuFrame(short[] axes, byte[] raw) {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - lastImuLog < 1000) return;
        lastImuLog = now;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < axes.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(axes[i]);
        }
        log("[IMU] [" + sb + "] raw=" + (raw == null ? "-" : raw.length + "B"));
    }

    @Override
    public void onGestureEvent(int code, byte[] payload) {
        log("✏️ [GEST-EVT] 0x" + Integer.toHexString(code).toUpperCase()
                + (payload != null && payload.length > 1
                   ? " payload=" + hex(payload) : ""));
    }

    @Override
    public void onBatteryLevel(int percent) {
        batteryLabel.setText("Battery: " + percent + "%");
    }

    // ==================== 標準イベント（参考） ====================

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        PenSmokeTest.onKey(event);   // ★自動発見検証（Kotlin SDK でジェスチャ判別）
        if (event.getAction() == KeyEvent.ACTION_DOWN
                && event.getRepeatCount() == 0) {
            String dev = event.getDevice() != null
                    ? event.getDevice().getName() : "?";
            // 生の HID スキャンコード（= BLE ジェスチャコード 0x58/0x5B/0x61/0x6E）。
            // getScanCode() は非公開 API なのでリフレクションで取得する
            int scan = -1;
            try {
                Object v = KeyEvent.class.getMethod("getScanCode").invoke(event);
                scan = (Integer) v;
            } catch (Throwable ignored) {
            }
            log("[KEY] " + KeyEvent.keyCodeToString(event.getKeyCode())
                    + (scan >= 0 ? String.format(" scan=0x%02X", scan) : "")
                    + " src=0x" + Integer.toHexString(event.getSource())
                    + " dev=" + dev);
            // Focus Pen のジェスチャ（ペン自身が HID キーとして送ってくる）。
            // ※ KEYCODE_BUTTON_* への変換はベンダー KL 依存なので、
            //    スキャンコード（Linux キーコード）で判定するのが確実。
            String g = gestureName(scan);
            if (g != null) log("🖊️ [GESTURE] " + g);
        }
        return super.dispatchKeyEvent(event);
    }

    /** Focus Pen の HID スキャンコード（Linux キーコード）→ ジェスチャ名（実機検証済み） */
    private static String gestureName(int scan) {
        switch (scan) {
            case 96:  return "DOUBLE_TAP HID=0x58 KEY_KPENTER";
            case 81:  return "SWIPE_DOWN HID=0x5B KEY_KP3";
            case 73:  return "SWIPE_UP   HID=0x61 KEY_KP9";
            case 189: return "SQUEEZE (押し込み) HID=0x6E KEY_F19";
            default:  return null;
        }
    }

    private long lastAxisLog = 0;

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent event) {
        int a = event.getActionMasked();
        if (a == MotionEvent.ACTION_HOVER_ENTER) {
            log("[HOVER] x=" + event.getX() + " y=" + event.getY());
        } else if (a == MotionEvent.ACTION_HOVER_EXIT) {
            hoverIndicator.setBackgroundColor(0xFFCCCCCC);
        } else if (a == MotionEvent.ACTION_SCROLL) {
            // 側旋（ペンの軸回転）がスクロールとして来る可能性の観測
            log("[SCROLL] v=" + event.getAxisValue(MotionEvent.AXIS_VSCROLL)
                    + " h=" + event.getAxisValue(MotionEvent.AXIS_HSCROLL));
        }
        // 側旋＝ペン軸の回転は TILT / ORIENTATION 軸に現れる可能性がある
        // （Mouse ソースのホバーには無く、Stylus ソースで報告される）
        if (event.getSource() == (event.getSource() | android.view.InputDevice.SOURCE_CLASS_POINTER)
                && (event.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS
                    || event.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER)) {
            long now = android.os.SystemClock.uptimeMillis();
            if (now - lastAxisLog > 250) {
                lastAxisLog = now;
                float tilt = event.getAxisValue(MotionEvent.AXIS_TILT);
                float ori = event.getAxisValue(MotionEvent.AXIS_ORIENTATION);
                log("[STYLUS] act=" + MotionEvent.actionToString(a)
                        + " x=" + event.getX() + " y=" + event.getY()
                        + " pressure=" + event.getPressure()
                        + String.format(" tilt=%.3f orient=%.3f", tilt, ori));
            }
        }
        return super.dispatchGenericMotionEvent(event);
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        // ペン先タッチ（描画）時のスタイラス軸も同じフォーマットで観測する
        if (event.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS
                || event.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER) {
            long now = android.os.SystemClock.uptimeMillis();
            if (now - lastAxisLog > 250) {
                lastAxisLog = now;
                float tilt = event.getAxisValue(MotionEvent.AXIS_TILT);
                float ori = event.getAxisValue(MotionEvent.AXIS_ORIENTATION);
                log("[TOUCH] act=" + MotionEvent.actionToString(event.getActionMasked())
                        + " x=" + event.getX() + " y=" + event.getY()
                        + " pressure=" + event.getPressure()
                        + String.format(" tilt=%.3f orient=%.3f", tilt, ori));
            }
        }
        return super.dispatchTouchEvent(event);
    }
}
