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

| 権限 | 種類 | 備考 |
|---|---|---|
| `android.permission.BLUETOOTH_CONNECT` | 実行時パーミッション | ホストアプリ側で `requestPermissions()` 等の要求が必要（SDK 内では要求しません） |
| `<queries><package android:name="com.xiaomi.touchservice"/></queries>` | マニフェスト宣言 | Android 11+ のパッケージ可視性（PencilEngine バインド用） |

位置情報権限は不要です（スキャンせず MAC アドレス直指定で `connectGatt` するため）。

### 4. ビルド環境

- Android Gradle Plugin 8.1.4 / Kotlin 1.9.22 / JDK 17
- `compileSdk 34`・`minSdk 26`・`targetSdk 34`、`buildToolsVersion '34.0.0'`
- AGP 8 では `buildFeatures { buildConfig true; aidl true }` の明示的有効化が必要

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
| squeeze 検知（HID 前） | ① fe12 `53` | BLE 接続のみ（常時） |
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

判定は **スキャンコード（`KeyEvent.getScanCode()`・非公開 API のためリフレクション）** を使います。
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

SDK 本体は単一ファイル完結です。次の 2 ファイルを自分のプロジェクトにコピーしてください。

```
FocusPenProSDK/FocusPenSdk.kt                              ← SDK 本体（561 行）
FocusPenProSDK/aidl/com/xiaomi/touchservice/pencilengine/
    IPencilEngineCallback.aidl                              ← コールバック用 AIDL
```

`app/build.gradle` への設定例:

```groovy
android {
    buildFeatures {
        buildConfig true
        aidl true          // AGP 8 では明示指定が必要
    }
}
```

`AndroidManifest.xml` への設定例:

```xml
<uses-permission android:name="android.permission.BLUETOOTH_CONNECT"/>
<queries>
    <package android:name="com.xiaomi.touchservice"/>
</queries>
```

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
./gradlew testDebugUnitTest        # JVM ユニットテスト（プロトコル定数・判定ロジック）
```

`.github/workflows/ci.yml` が push / PR ごとに同期検査・ユニットテスト・`assembleDebug` を実行します。

### 動作確認

アプリを起動するとログで次の順に通ります（`adb logcat -s PenSmoke`）:

```
② engine bound (登録+TouchFilm+Posture 完了)
① BLE ready
① fe12 squeeze down=true / ① battery=xx%
③ Gesture via KeyEvent: 押し込み / ダブルタップ / スワイプ上 / スワイプ下
```

ペンの BLE アドレスは [`FocusPenProSDK/PenSmokeTest.kt`](FocusPenProSDK/PenSmokeTest.kt) の
`PEN_ADDRESS` を自分の実機のものに書き換えてください。

---

## SDK ファイルの正本について

同じファイルが 2 か所に存在します。**正本は `FocusPenProSDK/` 配下**です。
`app/` 内のものは、検証アプリに取り込んで実行するためのコピーで、現在は正本と完全一致しています。

| 正本（`FocusPenProSDK/`） | コピー（`app/src/main/java/...` など） |
|---|---|
| `FocusPenSdk.kt` | `app/src/main/java/com/example/penkeylogger/FocusPenSdk.kt` |
| `PenSmokeTest.kt` | `app/src/main/java/com/example/penkeylogger/PenSmokeTest.kt` |
| `aidl/.../IPencilEngineCallback.aidl` | `app/src/main/aidl/.../IPencilEngineCallback.aidl` |

正本を変更したときは、次のコマンドでコピーへ反映してください:

```bash
cd Xiaomi_Focus_Pen_Pro_SDK
cp FocusPenProSDK/FocusPenSdk.kt \
   app/src/main/java/com/example/penkeylogger/FocusPenSdk.kt
cp FocusPenProSDK/PenSmokeTest.kt \
   app/src/main/java/com/example/penkeylogger/PenSmokeTest.kt
cp FocusPenProSDK/aidl/com/xiaomi/touchservice/pencilengine/IPencilEngineCallback.aidl \
   app/src/main/aidl/com/xiaomi/touchservice/pencilengine/IPencilEngineCallback.aidl

# 差分が出ないことの確認
diff FocusPenProSDK/FocusPenSdk.kt app/src/main/java/com/example/penkeylogger/FocusPenSdk.kt
```

---

## クイックスタート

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

    override fun onDestroy() { pen.disconnect(); super.onDestroy() }
}
```

最小の実行例として [`FocusPenProSDK/PenSmokeTest.kt`](FocusPenProSDK/PenSmokeTest.kt)
（SDK 呼び出し 20 行のみのハーネス）が同梱されています。

### 持ち出し（移植）時のパッケージ書き換え

| ファイル | 扱い |
|---|---|
| `FocusPenSdk.kt` | 先頭の `package com.example.penkeylogger` を**自アプリのパッケージに変える（これだけ）**。SDK は他ファイルを参照しない自己完結なので、これ以外の変更は不要 |
| `PenSmokeTest.kt` / `FocusPenService.kt` | 雛形。使うなら同一パッケージに統一（互いに参照し合う）。不要なら削除可 |
| `aidl/…/IPencilEngineCallback.aidl` | **package・ディレクトリとも変更禁止**（Binder descriptor がプロトコルの一部） |

`package` と `applicationId` は別物で一致不要です（詳細は SDK_SPEC §2-4）。

---

## API リファレンス

### 接続

| API | 説明 |
|---|---|
| `connect(address: String)` | BLE 接続（`autoConnect=true`, `TRANSPORT_LE`, MTU 517 要求） |
| `disconnect()` | 切断＋engineUnbind |
| `isBleConnected(): Boolean` | 接続状態 |
| `runInitSequence(onDone: ((ok, total) -> Unit)?)` | 20 コマンドの init 再生（全 ACK 待ち） |
| `enableImuStream(on: Boolean): Boolean` | `5B0101` / `5B0100`（ACK は返るが IMU は届かない） |
| `vibrate(pattern: Byte = HAPTIC_CLICK): Boolean` | 振動（`HAPTIC_CLICK` / `HAPTIC_MEDIUM`） |
| `sendRawCommand(bytes: ByteArray): Boolean` | 任意の fe11 コマンド送信（未接続・準備未完了なら false） |
| `missingPermissions(forScan: Boolean = false)` | 欠けている実行時権限（スキャン経路を使う場合のみ `forScan = true`） |
| `close()` | レシーバ / ContentObserver / 書き込みスレッド / engine を解放（`onDestroy` から呼ぶ） |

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
| `FocusPenService.kt`（同梱） | 背面でも fe12 系（squeeze 等）を受信し続ける**フォアグラウンドサービス雛形**（§10-2） |

★Coroutine API の利用には呼び出し側に `kotlinx-coroutines-android` が必要
（`lifecycleScope.launch { … }` で呼ぶため。SDK ファイル自体は 1 ファイルのまま）。

---

## ディレクトリ構成

```
.
├── FocusPenProSDK/                     ← SDK 配布物
│   ├── FocusPenSdk.kt                  ← SDK 本体（単一ファイル完結）
│   ├── PenSmokeTest.kt                 ← 最小実行例（スモークテスト）
│   ├── FocusPenService.kt              ← フォアグラウンドサービス雛形（背面受信）
│   ├── AndroidManifest.example.xml     ← 追記すべき Manifest の断片
│   ├── SDK_SPEC.md                     ← 仕様書（プロトコル・実測値）
│   └── aidl/com/xiaomi/touchservice/pencilengine/
│       └── IPencilEngineCallback.aidl
├── README.md
├── README_ja.md
├── LICENSE                            ← MIT
├── app/                                ← 検証用デバッグアプリ
│   ├── build.gradle
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── aidl/                       ← AIDL ファイル
│       │   ├── com/xiaomi/touchservice/pencilengine/
│       │   │   ├── IPencilEngineCallback.aidl
│       │   │   └── IPencilUserServiceCallback.aidl
│       │   └── moe/shizuku/priv/api/
│       │       ├── IPencilUserService.aidl
│       │       └── IPencilUserServiceCallback.aidl
│       └── java/com/example/penkeylogger/
│           ├── FocusPenSdk.kt          ← 正本のコピー（下記「SDK ファイルの正本について」参照）
│           ├── PenSmokeTest.kt
│           ├── MainActivity.java       ← Java プロトタイプ
│           ├── PencilUserService.java
│           └── XiaomiFocusPenBridge.java
├── gradlew                             ← Gradle ラッパー（Gradle 8.5）
├── gradle/wrapper/
│   ├── gradle-wrapper.jar
│   └── gradle-wrapper.properties
├── build.gradle
├── gradle.properties
├── settings.gradle
└── .gitignore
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
