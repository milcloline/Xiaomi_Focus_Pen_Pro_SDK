# Xiaomi Focus Pen Pro SDK 仕様書

> English: [SDK_SPEC_en.md](SDK_SPEC_en.md)

**対象**: `:focuspen` ライブラリモジュール（`FocusPenSdk.kt` / `PenGattLink.kt` / `GattTransport.kt`）
**検証環境**: Xiaomi `piano_global`（25091RP04G）/ Android 16（API 36）/ HyperOS
**検証日**: 2026-11-27〜28（すべての数値は実機測定値）

---

## 1. 概要

Xiaomi Focus Pen Pro を root 不要・Miui SDK 不要・Mi Canvas 不要で扱うための SDK。
本体は利用者向け API（`FocusPenSdk`）と、Android 非依存の GATT リンク（`PenGattLink`:
接続状態遷移・購読順・書き込み直列化・ACK 照合）に分かれ、`:focuspen` ライブラリモジュール（AAR）として配布する。
BLE は `GattTransport` 境界越しに扱うため、実測フレームを再生するフェイクで JVM テストできる。
機能は 3 つの経路で構成される。

```
┌────────────────────────────────────────────────────────────────┐
│                        FocusPenSdk                             │
├──────────────────┬──────────────────────┬──────────────────────┤
│ ① BLE 直接制御    │ ② PencilEngine 制御   │ ③ ジェスチャ受信      │
│   (GATT fe10/fe11 │   (生 Binder transact │   (KeyEvent スキャン  │
│    /fe12 + 180F)  │    IPencilEngine)     │    コード判別)        │
├──────────────────┼──────────────────────┼──────────────────────┤
│ 受信:             │ 受信:                 │ 受信:                 │
│  ・squeeze(HID前) │  ・onChange(type,a,b) │  ・押し込み           │
│  ・ホバー近接     │    (type=0 ColorPick) │  ・スワイプ上/下      │
│  ・バッテリ       │                       │  ・ダブルタップ       │
│  ・IMU(※届かない) │ 送信:                 │                      │
│ 送信:             │  ・リスナー登録        │ 必要条件:             │
│  ・振動           │  ・機能トグル          │  ・bindEngine() 済み  │
│  ・init 20コマンド │   (TouchFilm等)       │  ・自アプリがフォーカス│
└──────────────────┴──────────────────────┴──────────────────────┘
```

| 機能 | 経路 | 条件 |
|---|---|---|
| 押し込み/スワイプ/ダブルタップ | ③ KeyEvent | TouchFilm 有効化＋フォーカス |
| ホバー近接 | ① fe12 `E2` | BLE 接続のみ（常時） |
| squeeze 検知（HID 前） | ① fe12 `53` | BLE 接続のみ。ただし既定の配信元は KeyEvent（§8 `squeezeSource`） |
| バッテリ | ① 2A19 | BLE 接続のみ（常時） |
| 振動 | ① fe11 `5E` | BLE 接続のみ（常時） |
| ペン設定初期化 | ① fe11 init 20コマンド | BLE 接続のみ |
| ColorPick イベント | ② onChange | ColorPick 有効化＋リスナー登録 |
| IMU (0x0032) | — | **通常アプリからは取得不可**（§7） |

---

## 2. セットアップ

### 2-1. Gradle

SDK は Android ライブラリモジュール `:focuspen`（パッケージ `io.github.milcloline.focuspen`）として
配布する。AIDL・library Manifest・consumer ProGuard ルールは AAR に同梱される。

**このリポジトリから使う場合**

```groovy
// settings.gradle
include ':focuspen'

// app/build.gradle
dependencies {
    implementation project(':focuspen')
}
```

**AAR / ローカル Maven として使う場合**

```bash
./gradlew :focuspen:publishToMavenLocal   # io.github.milcloline:focuspen:1.0.0
```

```groovy
repositories { mavenLocal() }
dependencies { implementation 'io.github.milcloline:focuspen:1.0.0' }
```

`focuspen/build/outputs/aar/focuspen-release.aar` を `libs/` に置いて
`implementation files('libs/focuspen-release.aar')` としてもよい。

- SDK は `kotlinx-coroutines-android` を **api** 依存に持つ（POM では compile スコープ。
  `StateFlow` / `SharedFlow` が公開 API に含まれるため）。ホストは依存を自動的に引き継ぎ、
  `launch` / `runBlocking` で Coroutine API を呼べる
- リリースビルド用の R8/ProGuard ルール（`consumer-rules.pro`）は AAR に同梱され、
  利用側アプリのビルドに自動適用される

### 2-2. AndroidManifest.xml

ライブラリの Manifest が Manifest Merger 経由で以下を利用側アプリへマージする。

```xml
<uses-permission android:name="android.permission.BLUETOOTH" android:maxSdkVersion="30"/>
<uses-permission android:name="android.permission.BLUETOOTH_ADMIN" android:maxSdkVersion="30"/>
<uses-permission android:name="android.permission.BLUETOOTH_CONNECT"/>
<queries>
    <package android:name="com.xiaomi.touchservice"/>
</queries>
```

- `BLUETOOTH_CONNECT` は**実行時パーミッション**。ホストアプリ側で `requestPermissions()` 等の
  要求処理が必要（SDK 内では要求しない）
- BLE スキャン（`connectAuto()` の④）を使う場合のみ、ホスト側で追加する:

```xml
<uses-permission android:name="android.permission.BLUETOOTH_SCAN"
    android:usesPermissionFlags="neverForLocation"/>
```

### 2-3. AIDL（AAR に同梱）

`focuspen/src/main/aidl/com/xiaomi/touchservice/pencilengine/IPencilEngineCallback.aidl`:

```aidl
package com.xiaomi.touchservice.pencilengine;
interface IPencilEngineCallback {
    void onChange(int type, int a, int b);
}
```

生成される `IPencilEngineCallback.Stub` の Binder descriptor
（`com.xiaomi.touchservice.pencilengine.IPencilEngineCallback`）が実機のサーバ側実装と一致するため、
そのままコールバックとして登録できる。ライブラリ側で `buildFeatures { aidl true }` を有効にしてあるため、
利用側での AIDL 設定は不要。

**★AIDL の `package com.xiaomi.touchservice.pencilengine;` は「絶対に変更禁止」**
（システム側 interface の descriptor＝プロトコルの一部）。

### 2-4. パッケージ名

- SDK 本体のパッケージは `io.github.milcloline.focuspen`（AAR の namespace と一致）
- `applicationId` とは独立。一致させる必要はない
- `FocusPenProSDK/` のサンプルは `com.example.penkeylogger`。アプリへコピーする場合は
  `import io.github.milcloline.focuspen.FocusPenSdk` を追加する
- AIDL のパッケージだけは変更しない（§2-3）

---

## 3. クイックスタート

```kotlin
class MyActivity : Activity() {
    private val pen = FocusPenSdk(this, object : FocusPenSdk.Listener {
        override fun onSqueeze(down: Boolean)  { /* 押し込み（HID経路とは独立） */ }
        override fun onHoverProximity()        { /* ペン接近 */ }
        override fun onBattery(pct: Int)       { /* バッテリ残量 */ }
        override fun onEngineEvent(t: Int, a: Int, b: Int) { /* ColorPick 等 */ }
    })

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        pen.connectAuto()                   // ★ペンを自動発見して接続（アドレス不要）
        //  明示的に指定する場合: pen.connect("00:11:22:33:44:55")
        pen.bindEngine()                    // 登録+TouchFilm/Posture 自動有効化
    }

    // ジェスチャ受信（押し込み/スワイプ/ダブルタップ）
    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        pen.onKeyEvent(e)?.let { g ->
            when (g) {
                FocusPenSdk.Gesture.SQUEEZE    -> {} // 押し込み
                FocusPenSdk.Gesture.SWIPE_UP   -> {}
                FocusPenSdk.Gesture.SWIPE_DOWN -> {}
                FocusPenSdk.Gesture.DOUBLE_TAP -> {}
            }
        }
        return super.dispatchKeyEvent(e)
    }

    override fun onDestroy() { pen.close(); super.onDestroy() }
}
```

---

## 4. BLE プロトコル仕様（①の経路）

### 4-0. ペンの自動発見（`connectAuto()` / `resolvePenAddress()`）

アドレスのハードコード不要。**最初に見つかった手段**で解決する:

| 順 | 手段 | 必要権限 | 備考 |
|---|---|---|---|
| ① | キャッシュ（以前の解決結果。SharedPreferences） | なし | `forgetPen()` で消せる |
| ①b | **`Settings.Secure.miui_bluetooth_store_pen_address`** | なし | システムがペンのアドレスを記録している（実測値 `XX:XX:XX:XX:XX:XX`）。DFU用は `miui_bluetooth_store_pen_dfu_address` |
| ② | ボンディング済みデバイスから名前一致（"focus pen" 含む・大小文字無視） | BLUETOOTH_CONNECT | 通常はここで解決される |
| ③ | 接続中デバイス（`getConnectedDevices(GATT / HID_DEVICE)`） | BLUETOOTH_CONNECT | ペンはシステムの HOGP リンクで常時接続 |
| ④ | BLE スキャン（8秒・名前一致 or アドバタイズ UUID `0xFE10`） | API31+: `BLUETOOTH_SCAN`（neverForLocation 推奨）/ 〜API30: `ACCESS_FINE_LOCATION` | ペンがシステム接続中はアドバタイズしないことが多く、最終手段 |

- 実測: **①b（Secure設定）または②bonded で即解決**（`pen resolved: XX:XX:XX:XX:XX:XX via ...`）
- 結果は `(BluetoothDevice?, how)` で main スレッドへ返却。`how` は `cache / secure-settings / bonded / connected / scan / scan-timeout / no-adapter`
- `④` を使う場合は Manifest に `BLUETOOTH_SCAN` を追加し、実行時要求もホスト側で行うこと:

```xml
<uses-permission android:name="android.permission.BLUETOOTH_SCAN"
    android:usesPermissionFlags="neverForLocation"/>
```

### 4-1. GATT 構成

| Service / Characteristic | UUID | 種別 |
|---|---|---|
| ファームウェア制御 | `0000fe10-aa6c-462a-964a-7f2ed5b3e512` | Service |
| ├ コマンド送信 | `0000fe11-…` | Write Without Response |
| └ イベント受信 | `0000fe12-…` | Notify |
| バッテリ | `0000180f-…` / `00002a19-…` | 標準 / Read+Notify |
| CCCD | `00002902-…` | Descriptor |

MTU は 517 を要求。接続は `connectGatt(autoConnect=true, TRANSPORT_LE)`。

### 4-2. ACK ルール

fe12 に返る ACK の**先頭バイト = コマンド先頭バイト | 0x80**。
（`52`→`D2`, `30`→`B0`, `31`→`B1`, `5B`→`DB`, `5E`→`DE` …）

### 4-3. init シーケンス（20コマンド・全 ACK 待ち）

| # | コマンド (hex) | 期待ACK | 意味 |
|---|---|---|---|
| 1 | `5200` | `D2-01-01` | 初期化開始 |
| 2 | `0000` | `80-01-FF` | 状態照会 |
| 3 | `0100` | `81-02-71-03` | バージョン照会 |
| 4 | `0200` | `82-02-00-00` | 照会 |
| 5 | `0300` | `83-03-01-01-00` | 照会 |
| 6 | `0400` | `84-01-00/FF` | スロット切替 |
| 7 | `301EA4C3BE0DF9F00300A01E3E171A041A0300000D680000052800000D68F401` | `B0-00` | 設定ブロブ#1 (30B) |
| 8 | `3108**00**03[セッションID4B]2800` | `B1-00` | セッション登録 slot=0 |
| 9 | `3203002800` | `B2-00` | 設定 |
| 10 | `0400` | `84-01-01/FF` | スロット切替 |
| 11 | `301EA4C3BE0DF9F00301A01E3E171A041A0100000D680000052800000D68F401` | `B0-00` | 設定ブロブ#2 |
| 12 | `3108**01**03[セッションID4B]2800` | `B1-00` | セッション登録 slot=1 |
| 13 | `3203012800` | `B2-00` | 設定 |
| 14 | `33046B07FCDA` | `B3-00` | 確定 |
| 15 | `510101` | `D1-00` | 設定ON |
| 16 | `5F0101` | `DF-01-01` | 設定ON |
| 17 | `5A0103` | `DA-01-01` | 設定ON |
| 18 | `5C0401C2012C` | `DC-01-01` | 設定ON |
| 19 | `610101` | `E1-00` | 設定ON |
| 20 | `5B0101` | `DB-01-01` | **IMU/ジェスチャストリーム有効化** |

- セッションID はシステム（`9B6FEF43`）と衝突しない独自値（既定 `ABCD1234`）を推奨
- 実測: 全20コマンド ACK 成功（`onInitComplete(ok, 20)`）
- `33` の 4 バイトは固定値で OK、セッションID は `AABBCCDD` 等に差し替え可能

### 4-4. イベントコード（fe12 通知）

| 先頭バイト | 形式 | 意味 | Listener |
|---|---|---|---|
| `53 01 01` / `53 01 00` | 2B | 押し込み 押下/解放 | `onSqueeze(down)`（`squeezeSource` が `BLE`/`BOTH` のときのみ） |
| `E2 00` | 2B | ホバー近接（画面接近） | `onHoverProximity()` |
| `DE 00` | 2B | ジェスチャ検知開始 | `onGestureEvent(0xDE, …)` |
| `D0 00` | 2B | ジェスチャ実行（スワイプ確定） | `onGestureEvent(0xD0, …)` |
| `0x32…` | 20B | IMU フレーム（**通常届かない** §7） | `onImuFrame(axes, raw)` |
| 上記以外 (b0&0x80==0) | — | 未知フレーム | `onUnknownFrame(raw)` |
| b0&0x80!=0 | — | ACK（init 待ちで消費） | — |

補足: スワイプは `DE-00` → 約100ms後 → `D0-00` の時系列。ダブルタップは `DE-00` のみ。

### 4-5. 送信コマンド

| 目的 | コマンド | API |
|---|---|---|
| 振動（クリック） | `5E 02 03 80` | `vibrate(HAPTIC_CLICK)` — 強い短いクリック（実機体感確認済み） |
| 振動（MEDIUM_1） | `5E 02 04 80` | `vibrate(HAPTIC_MEDIUM_1)` — トンと下に振動、弱い長め（実機体感確認済み） |
| 振動（MEDIUM_2） | `5E 02 05 80` | `vibrate(HAPTIC_MEDIUM_2)` — タンと上に振動、弱い長め。MEDIUM_1 と同程度だが方向が異なる（実機体感確認済み） |

`HAPTIC_MEDIUM` は 1.1.x の名前で、`HAPTIC_MEDIUM_1`（`0x04`）の `@Deprecated` エイリアス
（`DeprecationLevel.WARNING`・`ReplaceWith("FocusPenSdk.HAPTIC_MEDIUM_1")`）として残している。新規コードは
`HAPTIC_MEDIUM_1` を使うこと。`HAPTIC_SOFT_LONG`（`0x05`）は未リリースのまま改名されたため
エイリアスは無い。
| ※他の pattern | `5E 02 xx 80` | ACK は返るが振動しない（0x03/0x04/0x05 以外は無反応） |
| ストリーム ON | `5B 01 01` | `enableImuStream(true)` |
| ストリーム OFF | `5B 01 00` | `enableImuStream(false)` |

### 4-6. IMU フレーム（0x0032）形式

- 20B / 約50Hz / ヘッダ2B + int16 LE 列
- 静止時 `az≈0x1000`(4096, 1G)、ジェスチャ時に gy/gx が数千に振れる
- **受信は不可能**（§7）。parse 実装のみ提供

### 4-7. 堅牢性（書き込みキュー / BT 自動リカバリ / エラー通知）

- **書き込み直列化キュー**: すべての fe11 書き込み（vibrate / init / enableImuStream /
  sendRawCommand）は単一スレッドのキューを通る。GATT は連続 write を取りこぼす
  ことがあるため、各 write 後に 30ms の間隔を空けている
- **BT 自動リカバリ**（`autoRecovery = true` が既定）:
  - Bluetooth OFF → `onPenDisconnected()`
  - Bluetooth ON → 1.2秒後に自動再接続 → bridge ready 後、**init を実行済みなら自動再生**
    （ストリーム/セッションの復元。実測: `81 02 71 03`（バージョンACK）まで確認）
- **エラー通知**: GATT 切断の `status≠0` や書き込み失敗は `onPenError(status, message)` へ
- **バージョン取得**: init cmd#3（`0100`）の ACK `81-02-71-03` から
  `penVersion()` で参照可能（"71 03" 形式の生バイト列）

### 4-8. 生フレーム / 生コマンド（プロトコル観察用）

| API | 説明 |
|---|---|
| `sendRawCommand(bytes: ByteArray)` | 任意の fe11 コマンド送信 |
| `Listener.onRawFe12Frame(raw)` | **すべての** fe12 フレーム（ACK 含む・間引きなし）。`emitRawFrames = false` で抑止できる |

既知イベント以外のフレームは `onUnknownFrame(raw)` にも流れる（1秒に1本へ間引き）。
新しいコマンドを発見したらこの 2 つで観察 → 定数/API に昇格、が拡張フロー。

---

## 5. PencilEngine 仕様（②の経路）

### 5-1. バインド条件

実機 `TouchService.apk` のマニフェスト（aapt2 で確認）:

```
service com.xiaomi.touchservice.TouchService
    exported=false                                ← action "touchservice.intent.bind" はこっち
service com.xiaomi.touchservice.pencilengine.PencilEngineManagerService
    exported=true  permission=null  intent-filter なし
sharedUserId="android.uid.system"
```

- **必ず明示 ComponentName を使う**。`action + setPackage` だと
  `exported=false` の `.TouchService` に解決され `SecurityException` になる
- UID 1000 / sharedUserId はバインドの可否に**無関係**（通常アプリ UID 10xxx で成功実測）
- Shizuku も不要

```java
Intent i = new Intent("touchservice.intent.bind");
i.setComponent(new ComponentName("com.xiaomi.touchservice",
    "com.xiaomi.touchservice.pencilengine.PencilEngineManagerService"));
```

### 5-2. IPencilEngine transaction マップ（実測確定）

interface descriptor: `com.xiaomi.touchservice.pencilengine.IPencilEngine`

| txn | メソッド | 引数（parcel 積み順） | 返り値 |
|---|---|---|---|
| 1 | `registerListener(IPencilEngineCallback)` | StrongBinder | void |
| 2 | `unregisterListener()` | **なし**（enforce 無し・常に成功） | void |
| 3 | `triggerFunction(int f, int v)` | Int, Int | **Int**（0=成功, -1=未登録） |
| 4 | `registerListenerByPackageName(cb, String pkg)` | **StrongBinder → String** | void |

**parcel 積み順の注意**: register 系は **binder を先、String を後**に積む。
（逆順だとサーバが文字列の長さ域を binder として読み、登録が無効になる）

**判定に使える仕様**: Stub.onTransact は「enforceInterface → 引数読み出し →
`enforceNoDataAvail` → メソッド本体」の順。引数を積み違えると enforceNoDataAvail
で弾かれ**メソッド本体は実行されない**（副作用ゼロ）。txn#2 のみ引数0のため
enforce が無く、どんな cargo を積んでも成功返却＝常に unregister が発火する。
→ probe 時は **登録を最後に**行うこと。

### 5-3. クライアント管理（サーバ側実装・逆アセンブルで確定）

- `SparseArray<ClientRecord>` **PID がキー**
- 同一 PID の再登録は `"Can't register repeat client"` で拒否（上書きされない）
- 登録時の `pkg` は自アプリのパッケージ名として記録され、
  `getPackageNameByPid(pid)` → システム通知（TouchFilm/Posture の対象識別）に使われる
- callback binder は `linkToDeath` 済み。プロセス死で自動解放

### 5-4. 機能トグル `triggerFunction(f, v)`

| f | Controller | 動作 |
|---|---|---|
| 0 | ColorPickController | **引数 v を無視**。未有効なら自動 ON（`enableStylusTouchFilmForApp` ではなく色ピッカー）。**無効化は不可** |
| 1 | PencilPostureController | `v != 0` で ON/OFF（IMU 姿勢計算。`PencilPostureService` が system_server で稼働） |
| 2 | **TouchFilmController** | `v != 0` で ON/OFF。**ジェスチャキーをフォーカスアプリへ配送するスイッチ** |

内部経路: `setEnabled(pid, on)` → `getPackageNameByPid(pid)` → Bundle{package_name, enable_status}
→ `miui.hardware.input.MiuiInputManager.enableStylusTouchFilmForApp(pkg, on)`（リフレクション）

### 5-5. onChange コールバック

interface descriptor: `com.xiaomi.touchservice.pencilengine.IPencilEngineCallback`

```
onChange(int type, int a, int b)
```

- **type=0 は ColorPick 専用**（ColorPickController が `notifyClient(pid, 0, a, b)` を
  発行する唯一の呼び出し元）
- 実測値: `(0, 7, 0xFFFAFAFA)` = (colorSpace=7, ARGB color)。ホバー接近のたびに 1 発
- **IMU / ジェスチャは callback には流れない**（§6 の KeyEvent 経路が正解）
- ColorPick を有効化すると浮遊カラーピッカー（`PencilEngine_FloatPicker`）が
  attach される点に注意（無効化は不可。unregister/再起動で消える）

### 5-6. システムのスタイラス設定（Settings.System）

実機の `settings list system` で確認した実キー（SDK から権限なしで読み取り可）:

| キー | 実測値 | 意味 |
|---|---|---|
| `stylus_double_click_status` | **1** | **ダブルタップに割り当てた機能ID**（0=割当なし） |
| `stylus_pinch_status` | **3** | **押し込み(pinch/squeeze)系に割り当てた機能ID**（0=割当なし） |
| `stylus_hover_enable` | 1 | ホバー |
| `stylus_brush_preview_enable` | 1 | ブラシプレビュー |
| `stylus_quick_note_screen_off` | 0 | 画面オフ時クイックノート |
| `stylus_hall_status` | 1 | ホール（ペン装着） |
| `stylus_handwriting_enable` | null | 手書き |
| `stylus_pencil_engine_version` | "0.3.2" | PencilEngine のバージョン |
| `stylus_pinch_pressure_adjust` | 1 | ピンチ筆圧調整 |

**機能ID 対応表（設定UIの全選択肢を実機で選択して確定）**:

| ID | 機能 | 備考 |
|---|---|---|
| 0 | 割当なし | ⚠️ 書き込むとペン入力全体が停止（実測） |
| 1 | ブラシ⇄消しゴム 切り替え | double_click の既定値 |
| 2 | 前のブラシに切り替え | |
| 3 | カラーホイール表示 | pinch の既定値 |
| 4 | ブラシ設定を表示 | |
| 5 | ショートカットパネル表示 | |

- **ID はジエステラ側ではなく機能側に紐づくグローバル番号**（`double_click=4` と
  `pinch=4` が同一機能「ブラシ設定表示」だったことで確定）
- 設定画面の選択肢は上記のみ（追加項目なし＝表は完全）
- `observeStylusSettings()` が設定UIからの連続書き込みを全て捕捉することを実測

**★重大な注意（実測）**: `stylus_double_click_status` と `stylus_pinch_status` を
`0` に書き込むと、ジェスチャキー注入が止まるだけでなく
**ペン入力全体（描画/ホバー含む）が停止した**。
→ SDK はこれらを**読み取り専用**（`stylusSetting(key)` + `observeStylusSettings()`）
で提供する。書き戻す場合も実測値（1 / 3）へ戻すこと。

Mi Canvas 側は `stylus_double_click_status` を **ContentObserver で監視**し、
0 なら "Stylus double tap is disabled"、非0なら**その値を機能IDとして**
内部コールバックへ渡す実装（逆アセンブルで確認）。つまりこの値は
「ジェスチャ → 機能」の割当設定であり、設定 UI（ペン設定画面）が書き込む。

---

## 6. ジェスチャ仕様（③の経路）

### 6-1. データの流れ（実測確定）

```
ペンファームウェア（ボタンなし。ジェスチャを自前で HID キーに変換）
  → Bluetooth HID (HOGP) → カーネル uhid → event16/17/18
    → InputReader（3デバイスは UniqueId=BLEアドレス で統合、
      単一 InputDevice "Xiaomi Focus Pen Pro Mouse" になる）
    → ベンダー KL で KEYCODE_BUTTON_* に変換
    → フォーカスアプリへ KeyEvent
```

`event16`＝Mouse / `event17`＝Keyboard / `event18`＝ベンダー（無音）。
いずれも `bus=0x0005 / vendor=0x0022 / product=0x5081`。

### 6-2. ジェスチャ ↔ キーマッピング（実機検証済み）

| ジェスチャ | BLE/fe12 コード | HID usage (MSC_SCAN) | Linux キー（scan） | Android キーコード |
|---|---|---|---|---|
| **押し込み (squeeze)** | — | `0x6E` | `KEY_F19` (189) | `KEYCODE_BUTTON_7` |
| **ダブルタップ** | `DE` | `0x58` | `KEY_KPENTER` (96) | `KEYCODE_BUTTON_8` |
| **スワイプ上** | `DE→D0` | `0x61` | `KEY_KP9` (73) | `KEYCODE_BUTTON_9` |
| **スワイプ下** | `DE→D0` | `0x5B` | `KEY_KP3` (81) | `KEYCODE_BUTTON_10` |

> ⚠️ 旧資料では `0x58`=押し込み / `0x6E`=ダブルタップとされていたが**実機では逆**。
> アプリ側判定は **スキャンコード（`KeyEvent.getScanCode()`・公開 API）**
> を使う。`KEYCODE_BUTTON_*` への変換はベンダー KL 依存のため信頼しない。

### 6-3. 受信条件（TouchFilm スイッチの挙動・実測）

| ジェスチャ | TouchFilm ON | TouchFilm OFF |
|---|---|---|
| 押し込み (F19) | ✅ 届く | ❌ カーネルには来るがアプリでは消える |
| スワイプ上/下 (KP9/KP3) | ✅ 届く | ❌ 同上 |
| ダブルタップ (KPENTER) | ✅ 届く | ✅ 届く（独自設定管理） |

- TouchFilm ON ＝ `triggerFunction(2, 1)` ＝ `enableStylusTouchFilmForApp(pkg, true)`
- 対象は「**有効化したクライアントのパッケージがフォーカスを持っている間**」
- OFF 時はペンは HID レポートを出し続けているが、システムが消費する

---

## 7. 制限事項（実測で確定した「できないこと」）

### 7-1. IMU（0x0032）は通常アプリから取得不可能

| 検証 | 結果 |
|---|---|
| 自接続から init 20コマンド完全再生 | **ACK 20/20** だが 0x0032 は自接続に届かず |
| 独自セッションID（ABCD1234）で `31` 登録し直し | ACK 返るがストリームは来ない |
| `5B0101` 単独送信 | ACK `DB-01-01` が返るのみ |
| HID Report (0x2A4D) 購読 | `BLUETOOTH_PRIVILEGED` で拒否 |

→ IMU ストリームは **システムの HOGP リンク（HID 接続）側でのみ流れる特権データ**。
nRF Connect にも届かない（info.md §12-1 と整合）。

### 7-2. 側旋（ペン軸まわりのロール）は取得不可能

| 検証 | 結果 |
|---|---|
| ペン先を完全固定して側旋 → `AXIS_TILT` / `AXIS_ORIENTATION` | **13サンプル連続で不変**（tilt=0.304 / orient=-0.416）→ 両軸は NVT デジタイザ由来 |
| 側旋中の fe12 イベント | `DE`/`D0` 等は発生せず |
| event18（ベンダー HID） | 無音 |

→ 側旋の IMU データはシステム内部（`PencilPostureService`）で消費される。
アプリからは取得できない。tilt/orient 軸は「ペンの傾き方向」の近似としてのみ使える。

### 7-3. その他の注意

- `triggerFunction(0, …)`（ColorPick）は浮遊ウィンドウを出す＆無効化できない。
  実験以外で ON にしないこと
- 同一 PID からの再登録は拒否されるため、`bindEngine()` の再実行はプロセス再起動を
  挟むか `engineUnregister()` → （PIDが同じなので）再登録は不可。実質 1 回/プロセス
- **`disconnect()`（engineUnbind）では client record が消えない**（2026-11-30 実測）:
  同一 PID で unbind → 再 bindEngine すると、再登録なしで
  `PencilEngine_TouchFilm: Client <pid> request touch film = true`（W: has been set enabled）
  が返りトグルは成功（0）。よって **`disconnect()` は意図的に `engineUnregister()` を
  呼ばない**（呼ぶと同一 PID の再登録拒否でエンジンが死ぬリスクを作る）。
  サーバ再起動などで record が失われた場合（トグル -1）は SDK が 1 回だけ再登録する
- ダブルタップのみ TouchFilm OFF でも届く（システムの「スタイラスダブルタップ」設定管理）

---

## 8. API リファレンス（FocusPenSdk.kt）

### 接続

| API | 説明 |
|---|---|
| `connect(address: String)` | BLE 接続（autoConnect=true・アドレス明示） |
| `connectAuto(onResult: ((BluetoothDevice?, String) -> Unit)?)` | **自動発見して接続**（§4-0） |
| `resolvePenAddress(onResult: (BluetoothDevice?, String) -> Unit)` | 自動発見のみ（接続しない） |
| `forgetPen()` | 解決アドレスのキャッシュを消す |
| `missingPermissions(forScan: Boolean = false): List<String>` | 欠けている実行時権限の一覧（`forScan = true` でスキャン用も含める） |
| `sendRawCommand(bytes: ByteArray): Boolean` | 任意の fe11 コマンド送信（§4-8。未接続・準備未完了なら false） |
| `penVersion(): String?` | ファームウェアバージョン（init 後に取得、§4-7） |
| `autoRecovery: Boolean` | BT OFF→ON の自動再接続＋init 再生（既定 true）。**明示 `disconnect()` 後は再接続しない** |
| `disconnect()` | 切断＋engineUnbind（明示切断後の BT 復帰では自動再接続しない。再開は `connect()`） |
| `isBleConnected(): Boolean` | 接続状態 |
| `runInitSequence(onDone: ((ok, total) -> Unit)?)` | 20コマンド init 再生 |
| `enableImuStream(on: Boolean): Boolean` | `5B0101` / `5B0100` |
| `vibrate(pattern: Byte = HAPTIC_CLICK): Boolean` | 振動（`HAPTIC_CLICK`=強い短いクリック / `HAPTIC_MEDIUM_1`=トンと下に振動 / `HAPTIC_MEDIUM_2`=タンと上に振動） |
| `close()` | 全リソース解放（disconnect + レシーバ解除 + 待機解除 + 書き込みスレッド停止）。`AutoCloseable` |
| `connectionState: StateFlow<ConnectionState>` | GATT 状態（`DISCONNECTED`/`CONNECTING`/`DISCOVERING`/`SUBSCRIBING`/`READY`） |
| `events: SharedFlow<PenEvent>` | コールバックと同内容の型付きイベント |
| `logLevel` | `NONE`/`ERROR`/`WARN`/`INFO`/`DEBUG`（既定 `WARN`） |
| `squeezeSource` | 押し込みの配信元。既定 `KEY_EVENT`（KeyEvent のみ。BLE の `53` は捨てる）／`BLE`／`BOTH` |

既定の `squeezeSource = KEY_EVENT` では、押し込みは `onKeyEvent()` の `Gesture.SQUEEZE` として
1 回だけ届きます（`bindEngine()` の TouchFilm とフォーカスが必要）。背面で受ける場合は
`squeezeSource = SqueezeSource.BLE`、1.0.0 と同じ両方配信は `BOTH` を指定してください。

### ジェスチャ

| API | 説明 |
|---|---|
| `onKeyEvent(event: KeyEvent): Gesture?` | dispatchKeyEvent から呼ぶ。スキャンコード判別 |
| `Gesture.SQUEEZE / SWIPE_UP / SWIPE_DOWN / DOUBLE_TAP` | 各 `hidUsage` / `linuxScan` / `androidKeycode` を保持 |

### PencilEngine

| API | 説明 |
|---|---|
| `bindEngine()` | バインド→登録→TouchFilm/Posture 有効化まで自動 |
| `engineUnbind()` | アンバインド |
| `engineRegister(cb, pkg): Boolean` | txn#4（binder→String の順） |
| `engineUnregister(): Boolean` | txn#2 |
| `engineSetFeature(feature, on): Int?` | txn#3。`FEATURE_COLORPICK/POSTURE/TOUCHFILM` |
| 定数: `TXN_REGISTER=1 / TXN_UNREGISTER=2 / TXN_TRIGGER=3 / TXN_REGISTER_PKG=4` | transaction 番号 |

### スタイラス設定（§5-6）

| API | 説明 |
|---|---|
| `stylusSetting(key, def): Int` | Settings.System から読み取り（権限不要） |
| `stylusSettingString(key, def): String?` / `engineVersion()` | String 設定の読み取り（`stylus_pencil_engine_version` = 実測 "0.3.2"） |
| `observeStylusSettings(keys, onChange)` / `unobserveStylusSettings()` | 設定変更の監視（ContentObserver・main スレッド通知） |
| `gestureAssignments(): Pair<Int, Int>` | 現在の割当（double_click, pinch の機能ID） |
| `StylusKey.DOUBLE_CLICK / PINCH / HOVER_ENABLE / ...` | 実キー定数 |
| `StylusFunc.NONE / BRUSH_ERASER_TOGGLE / PREV_BRUSH / COLOR_WHEEL / BRUSH_SETTINGS / SHORTCUT_PANEL` | 機能ID（0〜5・全選択肢） |
| `canWriteStylusSettings()` / `openWriteSettingsScreen(activity)` | 書き込み可否 / 許可画面（WRITE_SETTINGS） |
| `setStylusSetting(key, value, allowUnsafe): Boolean` | 書き込み＋読み戻し確認。**ID=0 は safety ガードで拒否** |
| `restoreStylusDefaults(): Boolean` | 実測既定値（double_click=1 / pinch=3）へ復元 |

### Listener（すべてデフォルト実装つき・必要なものだけ override）

`onPenConnected` / `onPenDisconnected` / `onHoverProximity` / `onSqueeze(down)` /
`onGestureEvent(code, payload)` / `onImuFrame(axes, raw)` / `onBattery(pct)` /
`onUnknownFrame(raw)` / `onInitComplete(ok, total)`（`runInitSequence` 完了時に発火）/
`onPenError(status, message)` / `onRawFe12Frame(raw)` / `onEngineEvent(type, a, b)` /
`onEngineBound()` / `onEngineDisconnected()`

### Coroutine API（suspend — 詳細は §10）

★`kotlinx-coroutines` は SDK の api 依存として付いてくる（`launch` / `runBlocking` で呼ぶ。
SDK は `suspendCancellableCoroutine` を使用し、タイムアウトは Handler 実装）。

| API | 説明 |
|---|---|
| `suspend resolvePen(timeoutMs): BluetoothDevice?` | `connectAuto` の suspend 版 |
| `suspend connectPen(timeoutMs): BluetoothDevice?` | 自動発見 → 接続 → GATT 確立まで |
| `suspend awaitConnected(timeoutMs): Boolean` | 接続確立を待つ（済みなら即 true） |
| `suspend runInit(timeoutMs): Pair<Int, Int>?` | init を実行し完了を待つ (ok, total) |
| `suspend awaitInit(timeoutMs): Pair<Int, Int>?` | 自動再生される init の完了を待つ |
| `suspend awaitGesture(target, timeoutMs): Gesture?` | 次の指定ジェスチャを待つ |
| `suspend awaitSqueeze(timeoutMs): Boolean` | 次の押し込み（押下）を待つ |
| `suspend awaitEngineBound(timeoutMs): Boolean` | PencilEngine バインド完了を待つ |
| `suspend awaitEngineEvent(type?, timeoutMs): Triple<Int, Int, Int>?` | engine onChange を待つ |
| `suspend startUp(timeoutMs): Boolean` | **ワンショット初期化**（発見→接続→init→engine バインド） |

---

## 9. 検証ログ（抜粋）

### 9-1. 持ち出し検証（PenSmokeTest — Kotlin SDK 単体での全経路通過）

デバッグアプリに `PenSmokeTest.kt`（SDK 呼び出し 20 行のみの最小ハーネス）を組み込み、
Java プロトタイプに頼らず **FocusPenSdk.kt だけ**で動かした結果（2026-11-28 実機）:

```
② engine bound (登録+TouchFilm+Posture 完了)      ← bindEngine() 1呼び出しで完了
① BLE ready
① fe12 squeeze down=true / ① battery=xx%
③ Gesture via KeyEvent: 押し込み
③ Gesture via KeyEvent: ダブルタップ
③ Gesture via KeyEvent: スワイプ上
③ Gesture via KeyEvent: スワイプ下
```

サーバ側ログ（同時刻）:

```
PencilEngine_Service:   Add client record, client pid = 25139, client records count = 1
PencilEngine_TouchFilm: Client 25139 request touch film = true
PencilEngine_Posture:   Client 25139 request pencil posture = true
```

→ **仕様書 §2〜§6 の手順で外部アプリに持ち出せば動作する**ことを実証済み。
`PenSmokeTest.kt` が最小ハーネス（実装例）として同梱されている。

### 9-2. 初期調査時のログ（transaction 特定・ジェスチャ同時照合）

```
# バインド（通常アプリ UID 10423 から）
bindService(直接) → true
✅ PencilEngine BOUND: com.xiaomi.touchservice.pencilengine.PencilEngineManagerService

# 登録＋機能トグル（サーバ側ログ UID 1000）
PencilEngine_Service:  Add client record, client pid = 20751, client records count = 2
PencilEngine_TouchFilm: Client 20751 request touch film = true
PencilEngine_Posture:   Client 20751 request pencil posture = true

# ジェスチャ受信（getevent と KeyEvent の同時照合、カーネル14 = アプリ14）
[KEY] KEYCODE_BUTTON_8  scan=0x60 (96)  ← HID 0x58 KPENTER  = ダブルタップ
[KEY] KEYCODE_BUTTON_7  scan=0xBD (189) ← HID 0x6E F19       = 押し込み
[KEY] KEYCODE_BUTTON_9  scan=0x49 (73)  ← HID 0x61 KP9       = スワイプ上
[KEY] KEYCODE_BUTTON_10 scan=0x51 (81)  ← HID 0x5B KP3       = スワイプ下

# init 再生（自アプリ接続から）
init[20/20] 5B0101 → ACK=true
init done: 20/20 ACKed session=ABCD1234
```

---

## 10. Coroutine API とフォアグラウンドサービス

### 10-1. Coroutine API（suspend）

`FocusPenSdk.kt` の suspend 関数は `suspendCancellableCoroutine`（kotlinx.coroutines）
で実装されている。`kotlinx-coroutines-android` は SDK の **api** 依存（POM の compile
スコープ）なので、ホストが追加で依存を宣言する必要はない（通常の Android アプリでは
`lifecycleScope.launch` 等でそのまま呼べる）:

```gradle
implementation 'org.jetbrains.kotlinx:kotlinx-coroutines-android:1.6.4'  // 以上
```

```kotlin
lifecycleScope.launch {
    if (!sdk.startUp()) return@launch      // 発見→接続→init→engine バインドまで一括

    // あとは suspend で待つだけ
    sdk.awaitGesture(FocusPenSdk.Gesture.DOUBLE_TAP, 60_000)?.let { g ->
        Log.i(TAG, "ジェスチャ: ${g.label}")
    }
    val (ok, total) = sdk.runInit() ?: (0 to 0)
    val ev = sdk.awaitEngineEvent(type = 0)   // ColorPick の onChange を待つ
}
```

- 全関数に `timeoutMs`（既定 10〜45 秒）。タイムアウト時の戻り値は
  `false` / `null`（`runInit`/`awaitInit` は `null`）
- コルーチンがキャンセルされたら待ち合わせも自動で掃除される
- すべて main スレッド配信のイベントから resume される

**実機検証（2026-11-28）**:

```
⑤[suspend] resolvePen = XX:XX:XX:XX:XX:XX
⑤[suspend] awaitConnected = true
⑤[suspend] runInit = 20/20
⑤[suspend] awaitGesture(SQUEEZE) = 押し込み    ← ペン押し込みを suspend で待機→捕捉
⑤[suspend] coroutine API done
```

### 10-2. フォアグラウンドサービス（背面受信テンプレート）

同梱の `FocusPenService.kt` は、アプリが背面でも fe12 系（squeeze / hover / バッテリ）と
PencilEngine callback を受信し続けるための雛形。ホストへの移植手順:

```xml
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE" />
<!-- API 33+: 通知を表示するなら実行時許可 POST_NOTIFICATIONS も要る
     （無くても startForeground は成功しサービスは稼働するが通知は非表示） -->

<service android:name=".FocusPenService"
         android:exported="false"
         android:foregroundServiceType="connectedDevice" />
```

```kotlin
context.startForegroundService(Intent(context, FocusPenService::class.java))
// 終了: context.stopService(Intent(context, FocusPenService::class.java))
```

- `startForeground()` は `startForegroundService()` の **5 秒以内**に呼ぶ必要がある
  （テンプレートでは `onStartCommand` の先頭で実行、API 29+ は type 指定付き）
- ★**Android 14+（API 34）では `connectedDevice` 型の startForeground に
  `BLUETOOTH_CONNECT` の実行時許可が付与済みであることが必要**（Manifest 宣言だけでは
  足りない）。未許可のまま呼ぶと SecurityException になるため、テンプレートは
  `onStartCommand` で許可状態を確認し、例外時は `stopSelf()` する。ホスト側は
  サービス起動前に `missingPermissions()` の要求を済ませておくこと
- **SDK インスタンスはアプリ内に 1 つだけ**にすること（2 つ作ると GATT 接続が競合する）。
  テンプレートは既存シングルトンを再利用する形になっている
- ★限界（§7 実測どおり）: **ジェスチャ（KeyEvent 経路）はフォーカス必須のため背面では
  届かない**。背面で確実に届くのは fe12 系・engine 系のみ

**実機検証（2026-11-28・アプリを HOME に退けた状態でペン押し込み）**:

```
isForeground=true types=0x00000010 (connectedDevice)
21:07:53  ① fe12 squeeze down=true   ← 背面で受信
21:07:59  ① fe12 squeeze down=true
21:08:05  ① fe12 squeeze down=true
（③ Gesture via KeyEvent は背面では発火せず = 仕様どおり）
```
