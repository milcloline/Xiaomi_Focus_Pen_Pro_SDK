# Xiaomi_Focus_Pen_Pro_SDK

***このプロジェクトはすべてAI生成です。***

Xiaomi Focus Pen Pro のすべての機能を利用することができる SDK です。
root 不要・Miui SDK 不要・Mi Canvas 不要・Shizuku 不要で、通常アプリ（UID 10xxx）から動作します。

詳細な仕様・実測値は [`FocusPenProSDK/SDK_SPEC.md`](FocusPenProSDK/SDK_SPEC.md) を参照してください。

---

## 目次

1. [動作環境](#動作環境)
2. [できること / できないこと](#できること--できないこと)
3. [使い方](#使い方)
4. [ビルドと実行](#ビルドと実行)
5. [SDK ファイルの正本について](#sdk-ファイルの正本について)
6. [クイックスタート](#クイックスタート)
7. [API リファレンス](#api-リファレンス)
8. [ディレクトリ構成](#ディレクトリ構成)
9. [検証状況](#検証状況)
10. [ライセンス](#ライセンス)

---

## 動作環境

### 1. クライアントに必要なデバイス

- タブレット: Xiaomi Pad 6S Pro、Xiaomi Pad 7 以上、Xiaomi Pad 7 Pro 以上
- ペン: Xiaomi Focus Pen Pro

### 2. OS

- Xiaomi HyperOS 3.0.0.0 以上

### 3. 権限

`:focuspen` ライブラリの Manifest が Bluetooth 権限とパッケージ可視性の `<queries>` を宣言しており、
Manifest Merger が利用側アプリへ自動でマージします。

| 宣言 | 由来 | 備考 |
|---|---|---|
| `BLUETOOTH` / `BLUETOOTH_ADMIN`（〜API 30） | ライブラリ Manifest | マージ済み。追加作業は不要 |
| `BLUETOOTH_CONNECT` | ライブラリ Manifest | **実行時パーミッション**。ホストアプリ側で `requestPermissions()` 等の要求が必要（SDK 内では要求しません） |
| `<queries><package android:name="com.xiaomi.touchservice"/></queries>` | ライブラリ Manifest | マージ済み。Android 11+ のパッケージ可視性（PencilEngine バインド用） |
| `BLUETOOTH_SCAN`（〜API 30 は `ACCESS_FINE_LOCATION`） | **利用側アプリ**・任意 | BLE スキャン経路（`connectAuto()` の④）を使う場合のみ。`android:usesPermissionFlags="neverForLocation"` を付ける |

スキャン経路を使わなければ位置情報権限は不要です（スキャンせず MAC アドレス直指定で `connectGatt` するため）。

### 4. ビルド環境

- Android Gradle Plugin 8.1.4 / Kotlin 1.9.22 / JDK 17
- `compileSdk 34`・`minSdk 26`・`targetSdk 34`、`buildToolsVersion '34.0.0'`
- コールバック AIDL は `:focuspen` モジュール側で `buildFeatures { aidl true }` を有効にしているため、利用側アプリでの AIDL 設定は不要

---

## できること / できないこと

機能は 3 つの経路で構成されます。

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
│  ・init 20コマンド│   (TouchFilm等)       │  ・自アプリがフォーカス│
└──────────────────┴──────────────────────┴──────────────────────┘
```

| 機能 | 経路 | 条件 |
|---|---|---|
| 押し込み / スワイプ上・下 / ダブルタップ | ③ KeyEvent | TouchFilm 有効化＋フォーカス |
| ホバー近接 | ① fe12 `E2` | BLE 接続のみ（常時） |
| squeeze 検知（HID 前） | ① fe12 `53` | BLE 接続のみだが**既定では配信しない**（`squeezeSource`） |
| バッテリ残量 | ① 2A19 | BLE 接続のみ（常時） |
| 振動フィードバック | ① fe11 `5E` | BLE 接続のみ（常時） |
| ペン設定初期化（20 コマンド） | ① fe11 init | BLE 接続のみ |
| ColorPick イベント | ② onChange | ColorPick 有効化＋リスナー登録 |
| IMU (0x0032) | — | **通常アプリからは取得不可**（SDK_SPEC §7） |

### ジェスチャとキーの対応（実機検証済み）

| ジェスチャ | HID usage | Linux キー | Android キーコード |
|---|---|---|---|
| 押し込み (squeeze) | `0x6E` | `KEY_F19` (189) | `KEYCODE_BUTTON_7` |
| ダブルタップ | `0x58` | `KEY_KPENTER` (96) | `KEYCODE_BUTTON_8` |
| スワイプ上 | `0x61` | `KEY_KP9` (73) | `KEYCODE_BUTTON_9` |
| スワイプ下 | `0x5B` | `KEY_KP3` (81) | `KEYCODE_BUTTON_10` |

判定は **スキャンコード（`KeyEvent.getScanCode()`・公開 API）** を使います。
`KEYCODE_BUTTON_*` への変換はベンダー KeyLayoutFile 依存のため信頼しません。

### 制限事項（実測で確定した「できないこと」）

- **IMU（0x0032）は取得不可** — システムの HOGP（HID 接続）側でのみ流れる特権データで、
  init を 20/20 ACK させても自接続には届きません
- **側旋（ペン軸まわりのロール）は取得不可** — システム内部の `PencilPostureService` が消費します。
  `AXIS_TILT` / `AXIS_ORIENTATION` は NVT デジタイザ由来で側旋とは無関係です
- **ColorPick（`triggerFunction(0, …)`）は無効化不可** — 浮遊カラーピッカーが attach されるため実験以外では ON にしない
- **エンジン登録は実質 1 回/プロセス** — サーバ側が同一 PID の再登録を拒否します

---

## 使い方

以下のコードを実行してください。

```bash
git clone https://github.com/milcloline/Xiaomi_Focus_Pen_Pro_SDK
```

### SDK を取り込む

SDK は Android ライブラリモジュール（`:focuspen`、パッケージ `io.github.milcloline.focuspen`）として
配布します。コールバック用 AIDL・ライブラリ Manifest の権限・consumer ProGuard ルールは AAR に
同梱されるため、ファイルを手でコピーする必要はありません。

**A. このリポジトリから使う**

```groovy
// settings.gradle
include ':focuspen'
```

```groovy
// app/build.gradle
dependencies {
    implementation project(':focuspen')
}
```

**B. ローカル Maven / AAR として使う**

```bash
./gradlew :focuspen:publishToMavenLocal   # io.github.milcloline:focuspen:1.2.1
```

```groovy
repositories { mavenLocal() }
dependencies { implementation 'io.github.milcloline:focuspen:1.2.1' }
```

`focuspen/build/outputs/aar/focuspen-release.aar` を `libs/` に置き
`implementation files('libs/focuspen-release.aar')` としても使えます。

タグ（`v*`）を push すると `.github/workflows/release.yml` がタグ名をバージョンとして
GitHub Packages へ公開します。POM には name / license / SCM を設定し、GPG 署名は
`-PsigningKey` / `-PsigningPassword` を渡したときだけ行います。

> **GitHub Packages の注意:** 公開リポジトリでも、GitHub Packages の maven アーティファクトの
> 取得には認証（`read:packages` 付きの個人アクセストークン）が必要です（Gradle は匿名では
> 取り込めません）。[GitHub Releases](https://github.com/milcloline/Xiaomi_Focus_Pen_Pro_SDK/releases)
> のページに添付した AAR にはその制約がありません。導入を簡単にするため、
> JitPack や Maven Central への公開も検討の価値があります。

ライブラリの Manifest が `BLUETOOTH` / `BLUETOOTH_ADMIN` / `BLUETOOTH_CONNECT` と
`com.xiaomi.touchservice` の `<queries>` をアプリへマージするため、Manifest の追記は不要です。
BLE スキャン（`connectAuto()` の④）を使う場合のみ、次を追加してください。

```xml
<uses-permission android:name="android.permission.BLUETOOTH_SCAN"
    android:usesPermissionFlags="neverForLocation" />
```

`BLUETOOTH_CONNECT` は**実行時パーミッション**です。ホストアプリ側で要求してください
（SDK は `missingPermissions()` を返すだけです）。

---

## ビルドと実行

同梱の検証アプリ（`app/`）をビルドする手順です。

### 前提条件

- JDK 17
- Android SDK（`ANDROID_HOME` が有効、または `local.properties` に `sdk.dir=...` を記述）
  - Platform **android-34** と Build-Tools **34.0.0**（AGP の既定 33.0.1 はこの環境で動きません）
- 初回は Maven（google / mavenCentral）から依存を取得するためネットワーク接続

### コマンド

```bash
cd Xiaomi_Focus_Pen_Pro_SDK        # 「使い方」で clone 済み

./gradlew assembleDebug          # デバッグ APK をビルド
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

- 起動メニュー上の表示名は **FocusPenDebug**、`applicationId` は `com.example.penkeylogger`
  （パッケージ名は既存インストールとの互換のため据え置き）。
- Gradle ラッパー（`gradlew` / `gradle/wrapper/`）は同梱しており、**Gradle 8.5** に固定
 しています（AGP 8.1.4 との互換性のため。手元の Gradle 9.x では動作しません）。
- ビルド成果物（`build/`, `.gradle/`, `app/build/` 等）は `.gitignore` で除外済みです。
- 2026-11-28 に `./gradlew assembleDebug` でのビルド成功を確認済みです
  （JDK 17 / Android SDK platform-34 / build-tools 34.0.0）。

### テストと CI

```bash
./scripts/check-sdk-sync.sh        # FocusPenProSDK/ と app/ 側コピーの一致検査
./gradlew testDebugUnitTest        # JVM ユニットテスト（プロトコル・判定・GATT 状態遷移/ACK）
./gradlew :app:assembleRelease     # R8（minifyEnabled）ビルド。:focuspen の consumer rules を適用
./gradlew :focuspen:lintDebug :focuspen:apiCheck :sample:assembleDebug   # lint / API ダンプ / サンプル
```

`.github/workflows/ci.yml` が push / PR ごとに同期検査・ユニットテスト・`assembleDebug`・AAR のビルド/公開確認・minify 有効の release ビルド・lint・`apiCheck`・サンプルアプリのビルドを実行します。

release ビルドが consumer rules の R8 検証です。`app/build/outputs/mapping/release/mapping.txt` で
`FocusPenSdk` と `IPencilEngineCallback$Stub` が改名されていないことを確認します。

GATT の状態遷移・購読順・書き込み直列化・ACK 照合は `PenGattLink` にあり、JVM でテストします。
`FakeGattTransport` が実測の GATT コールバックと fe12 フレーム（`81 02 71 03` のバージョン ACK を含む）を
`GattTransport` 境界越しに再生します。

### 動作確認

アプリを起動するとログで次の順に通ります（`adb logcat -s PenSmoke`）:

```
② engine bound (登録+TouchFilm+Posture 完了)
① BLE ready
① fe12 squeeze down=true / ① battery=xx%
③ Gesture via KeyEvent: 押し込み / ダブルタップ / スワイプ上 / スワイプ下
```

[`FocusPenProSDK/PenSmokeTest.kt`](FocusPenProSDK/PenSmokeTest.kt) は `connectAuto()` でペンを自動発見するため、
アドレスの書き換えは不要です。固定したい場合は `connect("AA:BB:CC:DD:EE:FF")` を使ってください。

---

## SDK ファイルの正本について

SDK 本体・AIDL・consumer ProGuard ルールは **`:focuspen` ライブラリモジュール
（`focuspen/src/main/…`）だけ**に存在します。同期が必要なコピーはありません。

`FocusPenProSDK/` には配布用サンプル（`PenSmokeTest.kt` / `FocusPenService.kt`）、仕様書、
Manifest の例を置いています。検証アプリはこの 2 サンプルのコピーを使い、CI が一致を検査します。

```bash
./scripts/check-sdk-sync.sh   # FocusPenProSDK/ のサンプル == app/ 側コピー
```

サンプルを編集したらコピーしてください。

```bash
cp FocusPenProSDK/PenSmokeTest.kt \
   app/src/main/java/com/example/penkeylogger/PenSmokeTest.kt
cp FocusPenProSDK/FocusPenService.kt \
   app/src/main/java/com/example/penkeylogger/FocusPenService.kt
```

---

## クイックスタート

```kotlin
class MyActivity : Activity() {
    private val pen = FocusPenSdk(this, object : FocusPenSdk.Listener {
        override fun onSqueeze(down: Boolean)  { /* BLE の押し込み。squeezeSource = BLE/BOTH のときだけ */ }
        override fun onHoverProximity()        { /* ペン接近 */ }
        override fun onBattery(pct: Int)       { /* バッテリ残量 */ }
        override fun onEngineEvent(t: Int, a: Int, b: Int) { /* ColorPick 等 */ }
    })

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        pen.connectAuto()                   // ペンを自動発見して接続（アドレス不要）
        pen.bindEngine()                    // 登録 + TouchFilm/Posture 自動有効化
    }

    // ジェスチャ受信（押し込み / スワイプ / ダブルタップ）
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

最小の実行例として [`FocusPenProSDK/PenSmokeTest.kt`](FocusPenProSDK/PenSmokeTest.kt)
（SDK 呼び出し 20 行のみのハーネス）が同梱されています。

### パッケージ名

- SDK 本体のパッケージは `io.github.milcloline.focuspen`（AAR の namespace と一致）
- `applicationId` とは独立で、一致させる必要はありません
- AIDL の `com.xiaomi.touchservice.pencilengine` は**絶対に変更しません**
  （システムサービスとの Binder descriptor そのものです）
- `FocusPenProSDK/` のサンプルは `com.example.penkeylogger` にあります。アプリへコピーする
  場合は `import io.github.milcloline.focuspen.FocusPenSdk` を追加してください

---

## API リファレンス

### 接続

| API | 説明 |
|---|---|
| `connect(address: String)` | BLE 接続（`autoConnect=true`, `TRANSPORT_LE`, MTU 517 要求） |
| `disconnect()` | 切断＋engineUnbind（明示切断後は `autoRecovery` で再接続しない。再開は `connect()`） |
| `isBleConnected(): Boolean` | 接続状態 |
| `runInitSequence(onDone: ((ok, total) -> Unit)?)` | 20 コマンドの init 再生（全 ACK 待ち） |
| `enableImuStream(on: Boolean): Boolean` | `5B0101` / `5B0100`（ACK は返るが IMU は届かない） |
| `vibrate(pattern: Byte = HAPTIC_CLICK): Boolean` | 振動（`HAPTIC_CLICK` / `HAPTIC_MEDIUM_1` / `HAPTIC_MEDIUM_2`） |
| `sendRawCommand(bytes: ByteArray): Boolean` | 任意の fe11 コマンド送信（未接続・準備未完了なら false） |
| `missingPermissions(forScan: Boolean = false)` | 欠けている実行時権限（スキャン経路を使う場合のみ `forScan = true`） |
| `close()` | レシーバ / ContentObserver / 書き込みスレッド / engine を解放（`onDestroy` から呼ぶ）。`AutoCloseable` 実装 |
| `connectionState: StateFlow<ConnectionState>` | GATT 状態（`DISCONNECTED`/`CONNECTING`/`DISCOVERING`/`SUBSCRIBING`/`READY`） |
| `events: SharedFlow<PenEvent>` | コールバックと同じ内容の型付きイベント（購読者なしでも可） |
| `logLevel` | `NONE`/`ERROR`/`WARN`/`INFO`/`DEBUG`（既定 `WARN`） |
| `squeezeSource` | 押し込みを配信する経路（既定 `KEY_EVENT`。BLE の `53` は捨てる）／`BLE`／`BOTH` |

`ListenerAdapter` は Java 向けの空実装です。init は ACK が無いコマンドを 1 回だけ再送します
（成功経路の挙動は変わりません）。

**押し込みの配信元:** 既定は `SqueezeSource.KEY_EVENT` のため、1 回の押し込みは
`onKeyEvent(...) == Gesture.SQUEEZE` として 1 回だけ届き、BLE の `53` は捨てます。
KeyEvent は `bindEngine()`（TouchFilm）とフォーカスが必要です。背面で受ける
フォアグラウンドサービスでは `squeezeSource = SqueezeSource.BLE` を設定してください
（1.1.0 までの両方配信に戻すなら `BOTH`）。

### ジェスチャ

| API | 説明 |
|---|---|
| `onKeyEvent(event: KeyEvent): Gesture?` | `dispatchKeyEvent` から呼ぶ。スキャンコードで判別 |
| `Gesture.SQUEEZE / SWIPE_UP / SWIPE_DOWN / DOUBLE_TAP` | 各 `hidUsage` / `linuxScan` / `androidKeycode` / `label` を保持 |

### PencilEngine

| API | 説明 |
|---|---|
| `bindEngine()` | バインド → 登録 → TouchFilm/Posture 有効化まで自動 |
| `engineUnbind()` | アンバインド |
| `engineRegister(cb, pkg): Boolean` | txn#4（parcel は **binder を先、String を後**） |
| `engineUnregister(): Boolean` | txn#2（引数 0・enforce 無し） |
| `engineSetFeature(feature, on): Int?` | txn#3。`FEATURE_COLORPICK` / `FEATURE_POSTURE` / `FEATURE_TOUCHFILM` |
| `TXN_REGISTER=1 / TXN_UNREGISTER=2 / TXN_TRIGGER=3 / TXN_REGISTER_PKG=4` | transaction 番号 |

### Listener（すべてデフォルト実装つき・必要なものだけ override）

`onPenConnected` / `onPenDisconnected` / `onHoverProximity` / `onSqueeze(down)` /
`onGestureEvent(code, payload)` / `onImuFrame(axes, raw)` / `onBattery(pct)` /
`onUnknownFrame(raw)` / `onInitComplete(ok, total)` / `onEngineEvent(type, a, b)` /
`onEngineBound()` / `onEngineDisconnected()`

### Coroutine（suspend）と背面受信

| API | 説明 |
|---|---|
| `suspend startUp(timeoutMs): Boolean` | 発見→接続→init→engine バインドを**一括** |
| `suspend resolvePen / connectPen / awaitConnected / runInit / awaitGesture / awaitSqueeze / awaitEngineBound / awaitEngineEvent` | 待ち合わせ系（タイムアウト付き。詳細は SDK_SPEC §10-1） |
| `stylusSetting(key)` / `observeStylusSettings { k, v -> … }` / `gestureAssignments()` | スタイラス設定の読取・変更監視（**権限不要**。機能ID対応表は §5-6） |
| `FocusPenService.kt`（同梱） | 背面でも fe12 系を受信し続ける**フォアグラウンドサービス雛形**（squeeze は `squeezeSource = SqueezeSource.BLE` が必要・§10-2） |

★`kotlinx-coroutines-android` は SDK の **api** 依存（POM の compile スコープ）なので、
ホストが追加で宣言しなくても `lifecycleScope.launch { … }` で Coroutine API を呼べます。

---

## ディレクトリ構成

```
.
├── focuspen/                           ← SDK ライブラリモジュール（AAR）
│   ├── build.gradle                    ← namespace / publishing（io.github.milcloline:focuspen:1.2.1）
│   ├── consumer-rules.pro              ← 利用側アプリに適用される R8 ルール
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml     ← 権限と <queries> をホストへマージ
│       │   ├── aidl/…/IPencilEngineCallback.aidl
│       │   └── java/io/github/milcloline/focuspen/
│       │       ├── FocusPenSdk.kt          ← 公開 API / フレーム振り分け
│       │       ├── PenGattLink.kt          ← 接続状態・ACK 照合（Android 非依存）
│       │       ├── GattTransport.kt        ← トランスポート境界 + UUID
│       │       └── AndroidGattTransport.kt ← BluetoothGatt アダプタ
│       └── test/…/                         ← FocusPenSdkProtocolTest / PenGattLinkTest / FakeGattTransport
├── FocusPenProSDK/                     ← サンプル + 仕様書
│   ├── PenSmokeTest.kt                 ← 最小実行例
│   ├── FocusPenService.kt              ← フォアグラウンドサービス雛形
│   ├── AndroidManifest.example.xml
│   └── SDK_SPEC.md
├── sample/                             ← Shizuku なしの最小サンプルアプリ
├── app/                                ← 検証用デバッグアプリ
│   └── src/main/…
├── focuspen/api/focuspen.api           ← 公開 API ダンプ（apiCheck）
├── CHANGELOG.md
├── scripts/check-sdk-sync.sh
├── .github/workflows/ci.yml
├── README.md / README_ja.md
├── LICENSE
└── gradlew …
```

---

## 検証状況

- **検証環境**: Xiaomi `piano_global`（25091RP04G）/ Android 16（API 36）/ HyperOS
- **検証日**: 2026-11-27〜28（仕様書の数値はすべて実機測定値）

`PenSmokeTest.kt`（Kotlin SDK 単体・Java プロトタイプ非依存）で全経路を通過:

```
② engine bound (登録+TouchFilm+Posture 完了)      ← bindEngine() 1 呼び出しで完了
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

さらに詳しい検証ログは [`FocusPenProSDK/SDK_SPEC.md`](FocusPenProSDK/SDK_SPEC.md) §9 を参照してください。

---

## ライセンス

[MIT License](LICENSE) © 2026 milcloline

> 本プロジェクトはすべて AI が生成したものです。Xiaomi Focus Pen Pro / HyperOS は
> Xiaomi の製品であり、本 SDK は Xiaomi 公式のものではありません。
> 使用は自己責任で、非公式プロトコルのため今後の OS 更新で動かなくなる可能性があります。
