# Xiaomi_Focus_Pen_Pro_SDK

***This is made by AI***

An SDK that exposes every feature of the Xiaomi Focus Pen Pro.
Works without root, without the Miui SDK, without Mi Canvas, and without Shizuku — from a normal app (UID 10xxx).

See [`FocusPenProSDK/SDK_SPEC_en.md`](FocusPenProSDK/SDK_SPEC_en.md) for the full specification and all measured values.

> 日本語版: [README_ja.md](README_ja.md)

---

## Table of contents

1. [Requirements](#requirements)
2. [What works / what does not](#what-works--what-does-not)
3. [Getting started](#getting-started)
4. [Building and running](#building-and-running)
5. [Which copy is the source of truth](#which-copy-is-the-source-of-truth)
6. [Quick start](#quick-start)
7. [API reference](#api-reference)
8. [Directory layout](#directory-layout)
9. [Verification status](#verification-status)
10. [License](#license)

---

## Requirements

### 1. Devices

- Tablet: Xiaomi Pad 6S Pro, Xiaomi Pad 7 or later, Xiaomi Pad 7 Pro or later
- Pen: Xiaomi Focus Pen Pro

### 2. OS

- Xiaomi HyperOS 3.0.0.0 or later

### 3. Permissions

The `:focuspen` library manifest already declares the Bluetooth permissions and the
package-visibility `<queries>` entry, so Manifest Merger adds them to your app automatically:

| Declaration | Comes from | Notes |
|---|---|---|
| `BLUETOOTH` / `BLUETOOTH_ADMIN` (≤ API 30) | library manifest | merged; no action needed |
| `BLUETOOTH_CONNECT` | library manifest | **runtime** permission: the host app must request it (e.g. `requestPermissions()`); the SDK never requests it itself |
| `<queries><package android:name="com.xiaomi.touchservice"/></queries>` | library manifest | merged; package visibility on Android 11+ for binding PencilEngine |
| `BLUETOOTH_SCAN` (and `ACCESS_FINE_LOCATION` ≤ API 30) | **your app**, optional | only for the BLE-scan fallback (`connectAuto()` path ④); add it with `android:usesPermissionFlags="neverForLocation"` |

Without the scan fallback no location permission is required (the pen is not scanned;
`connectGatt` is called with the MAC address directly).

### 4. Build environment

- Android Gradle Plugin 8.1.4 / Kotlin 1.9.22 / JDK 17
- `compileSdk 34`, `minSdk 26`, `targetSdk 34`, `buildToolsVersion '34.0.0'`
- The `:focuspen` module enables `buildFeatures { aidl true }` for the callback AIDL; host apps need no AIDL setup

---

## What works / what does not

Features are split across three paths:

```
┌────────────────────────────────────────────────────────────────┐
│                        FocusPenSdk                             │
├──────────────────┬──────────────────────┬──────────────────────┤
│ (1) Direct BLE   │ (2) PencilEngine     │ (3) Gesture receive  │
│  (GATT fe10/fe11 │  (raw Binder         │  (KeyEvent scan-code │
│   /fe12 + 180F)  │   transact on         │   dispatch)          │
│                  │   IPencilEngine)      │                      │
├──────────────────┼──────────────────────┼──────────────────────┤
│ RX:              │ RX:                  │ RX:                  │
│  ・squeeze(pre-HID)│  ・onChange(type,a,b)│  ・press             │
│  ・hover proximity│   (type=0 ColorPick) │  ・swipe up/down     │
│  ・battery        │                      │  ・double tap        │
│  ・IMU (※never    │ TX:                  │                      │
│     arrives)     │  ・listener register  │ Preconditions:       │
│ TX:              │  ・feature toggles   │  ・bindEngine() done │
│  ・haptics        │   (TouchFilm etc.)   │  ・app has focus     │
│  ・init (20 cmds) │                      │                      │
└──────────────────┴──────────────────────┴──────────────────────┘
```

| Feature | Path | Condition |
|---|---|---|
| Press / swipe up・down / double tap | (3) KeyEvent | TouchFilm enabled + focus |
| Hover proximity | (1) fe12 `E2` | BLE connected only (always) |
| Squeeze detection (pre-HID) | (1) fe12 `53` | BLE connected only — but **not delivered by default** (`squeezeSource`) |
| Battery level | (1) 2A19 | BLE connected only (always) |
| Haptic feedback | (1) fe11 `5E` | BLE connected only (always) |
| Pen setup (20-command init) | (1) fe11 init | BLE connected only |
| ColorPick events | (2) onChange | ColorPick enabled + listener registered |
| IMU (0x0032) | — | **Not obtainable from a normal app** (SDK_SPEC §7) |

### Gesture ↔ key mapping (verified on device)

| Gesture | HID usage | Linux key | Android keycode |
|---|---|---|---|
| Press (squeeze) | `0x6E` | `KEY_F19` (189) | `KEYCODE_BUTTON_7` |
| Double tap | `0x58` | `KEY_KPENTER` (96) | `KEYCODE_BUTTON_8` |
| Swipe up | `0x61` | `KEY_KP9` (73) | `KEYCODE_BUTTON_9` |
| Swipe down | `0x5B` | `KEY_KP3` (81) | `KEYCODE_BUTTON_10` |

Dispatch is decided by the **scan code** (`KeyEvent.getScanCode()`, a public framework API).
The conversion to `KEYCODE_BUTTON_*` depends on the vendor KeyLayoutFile and is not trusted.

### Limitations (confirmed by measurement)

- **IMU (0x0032) cannot be read** — it is privileged data that only flows over the system's HOGP
  (HID) link; even with a 20/20 ACKed init it never reaches our own connection.
- **Twirl (roll around the pen axis) cannot be read** — the system-internal `PencilPostureService`
  consumes it. `AXIS_TILT` / `AXIS_ORIENTATION` come from the NVT digitizer and are unrelated to twirl.
- **ColorPick (`triggerFunction(0, …)`) cannot be disabled** — it attaches a floating color picker,
  so do not turn it on outside of experiments.
- **Engine registration is effectively once per process** — the server rejects re-registration
  from the same PID.

---

## Getting started

```bash
git clone https://github.com/milcloline/Xiaomi_Focus_Pen_Pro_SDK
```

### Embedding the SDK

The SDK ships as an Android library module (`:focuspen`, package
`io.github.milcloline.focuspen`). The callback AIDL, the library manifest permissions and the
consumer ProGuard rules are packaged inside the AAR, so nothing has to be copied by hand.

**Option A — build from this repo**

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

**Option B — local Maven or a raw AAR**

```bash
./gradlew :focuspen:publishToMavenLocal   # io.github.milcloline:focuspen:1.2.0
```

```groovy
repositories { mavenLocal() }
dependencies { implementation 'io.github.milcloline:focuspen:1.2.0' }
```

Or copy `focuspen/build/outputs/aar/focuspen-release.aar` into `libs/` and use
`implementation files('libs/focuspen-release.aar')`.

Tagged releases (`v*`) publish to GitHub Packages through `.github/workflows/release.yml`
with the version taken from the tag. The POM carries name/license/SCM metadata, and GPG
signing only runs when `-PsigningKey`/`-PsigningPassword` are supplied.

> **Note on GitHub Packages:** even for a public repository, resolving maven artifacts
> from GitHub Packages requires authentication (a personal access token with
> `read:packages`) — Gradle cannot fetch them anonymously. The AAR attached to the
> [GitHub Releases](https://github.com/milcloline/Xiaomi_Focus_Pen_Pro_SDK/releases)
> page has no such requirement. Publishing to JitPack or Maven Central (both resolvable
> without a token) is worth considering for smoother adoption.

The library manifest merges `BLUETOOTH`, `BLUETOOTH_ADMIN`, `BLUETOOTH_CONNECT` and the
`<queries>` entry for `com.xiaomi.touchservice` into your app, so no manifest edit is needed.
Only if you use the BLE-scan fallback (`connectAuto()` path ④) add:

```xml
<uses-permission android:name="android.permission.BLUETOOTH_SCAN"
    android:usesPermissionFlags="neverForLocation" />
```

`BLUETOOTH_CONNECT` is a **runtime** permission: request it from the host app
(the SDK only reports `missingPermissions()`).

---

## Building and running

How to build the bundled verification app (`app/`).

### Prerequisites

- JDK 17
- Android SDK (a valid `ANDROID_HOME`, or `sdk.dir=...` in `local.properties`)
  - Platform **android-34** and Build-Tools **34.0.0** (AGP's default 33.0.1 does not work here)
- Network access on the first build (dependencies come from google / mavenCentral)

### Commands

```bash
cd Xiaomi_Focus_Pen_Pro_SDK        # already cloned under "Getting started"

./gradlew assembleDebug          # build the debug APK
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

- The launcher label is **FocusPenDebug** while `applicationId` is
  `com.example.penkeylogger` (the package is kept as-is for install continuity).
- The bundled Gradle wrapper pins **Gradle 8.5** for compatibility with AGP 8.1.4
  (a locally installed Gradle 9.x will not work).
- Build outputs (`build/`, `.gradle/`, `app/build/`, …) are excluded via `.gitignore`.
- Verified with `./gradlew assembleDebug` on 2026-11-28
  (JDK 17 / Android SDK platform-34 / build-tools 34.0.0).

### Tests and CI

```bash
./scripts/check-sdk-sync.sh        # verify FocusPenProSDK/ matches the copies under app/
./gradlew testDebugUnitTest        # JVM unit tests (protocol, decisions, GATT state machine/ACKs)
./gradlew :app:assembleRelease     # R8 (minifyEnabled) build; applies the :focuspen consumer rules
./gradlew :focuspen:lintDebug :focuspen:apiCheck :sample:assembleDebug   # lint / API dump / sample
```

`.github/workflows/ci.yml` runs the sync check, the unit tests, `assembleDebug`, the AAR build/publish check, the minified release build, lint, `apiCheck` and the sample app build on every push / pull request.

The release build is the R8 check for the AAR: `app/build/outputs/mapping/release/mapping.txt`
must list `FocusPenSdk` and `IPencilEngineCallback$Stub` without renaming.

The GATT state machine, subscription order, write serialisation and ACK correlation live in
`PenGattLink` and are tested on the JVM: `FakeGattTransport` replays measured GATT callbacks and
fe12 frames (including the `81 02 71 03` version ACK) through the `GattTransport` boundary.

### Smoke check

On launch the log shows (follow with `adb logcat -s PenSmoke`):

```
② engine bound (register + TouchFilm + Posture done)
① BLE ready
① fe12 squeeze down=true / ① battery=xx%
③ Gesture via KeyEvent: press / double tap / swipe up / swipe down
```

[`FocusPenProSDK/PenSmokeTest.kt`](FocusPenProSDK/PenSmokeTest.kt) auto-discovers the pen through
`connectAuto()`, so no address is needed. Use `connect("AA:BB:CC:DD:EE:FF")` if you want to pin one.

---

## Which copy is the source of truth

The SDK, its AIDL and the consumer ProGuard rules live **only** in the `:focuspen` library
module (`focuspen/src/main/…`). There is no second copy to keep in sync.

`FocusPenProSDK/` holds the distribution samples (`PenSmokeTest.kt`, `FocusPenService.kt`),
the specification and the manifest example. The verification app uses copies of the two
samples, and CI verifies they are identical:

```bash
./scripts/check-sdk-sync.sh   # FocusPenProSDK/ samples == app/ copies
```

After editing a sample, copy it over:

```bash
cp FocusPenProSDK/PenSmokeTest.kt \
   app/src/main/java/com/example/penkeylogger/PenSmokeTest.kt
cp FocusPenProSDK/FocusPenService.kt \
   app/src/main/java/com/example/penkeylogger/FocusPenService.kt
```

---

## Quick start

```kotlin
class MyActivity : Activity() {
    private val pen = FocusPenSdk(this, object : FocusPenSdk.Listener {
        override fun onSqueeze(down: Boolean)  { /* BLE squeeze; needs squeezeSource = BLE/BOTH */ }
        override fun onHoverProximity()        { /* pen near the screen */ }
        override fun onBattery(pct: Int)       { /* battery level */ }
        override fun onEngineEvent(t: Int, a: Int, b: Int) { /* ColorPick etc. */ }
    })

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        pen.connectAuto()                   // auto-discover the pen (no address needed)
        pen.bindEngine()                    // register + auto-enable TouchFilm/Posture
    }

    // Gesture reception (press / swipe / double tap)
    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        pen.onKeyEvent(e)?.let { g ->
            when (g) {
                FocusPenSdk.Gesture.SQUEEZE    -> {} // press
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

A minimal runnable example ships as
[`FocusPenProSDK/PenSmokeTest.kt`](FocusPenProSDK/PenSmokeTest.kt)
(a harness consisting of ~20 lines of SDK calls only).

### Package names

- The library package is `io.github.milcloline.focuspen` (same as the AAR namespace).
- `applicationId` is independent — they do **not** have to match.
- The AIDL package `com.xiaomi.touchservice.pencilengine` is **never** changed: it is the
  Binder descriptor of the system service.
- The samples in `FocusPenProSDK/` live in `com.example.penkeylogger`; when you copy them
  into an app, add `import io.github.milcloline.focuspen.FocusPenSdk`.

---

## API reference

### Connection

| API | Description |
|---|---|
| `connect(address: String)` | BLE connect (`autoConnect=true`, `TRANSPORT_LE`, requests MTU 517) |
| `disconnect()` | Disconnect + engineUnbind (no `autoRecovery` reconnection afterwards; call `connect()` to resume) |
| `isBleConnected(): Boolean` | Connection state |
| `runInitSequence(onDone: ((ok, total) -> Unit)?)` | Replay the 20-command init (waits for every ACK) |
| `enableImuStream(on: Boolean): Boolean` | `5B0101` / `5B0100` (ACK is returned, but IMU data never arrives) |
| `vibrate(pattern: Byte = HAPTIC_CLICK): Boolean` | Haptics (`HAPTIC_CLICK` / `HAPTIC_MEDIUM_1` / `HAPTIC_MEDIUM_2`) |
| `sendRawCommand(bytes: ByteArray): Boolean` | Raw fe11 write (returns false when not connected/ready) |
| `missingPermissions(forScan: Boolean = false)` | Missing runtime permissions (`forScan = true` only if you use the BLE-scan fallback) |
| `close()` | Release the receiver / content observer / write thread / engine (call from `onDestroy`); implements `AutoCloseable` |
| `connectionState: StateFlow<ConnectionState>` | GATT state (`DISCONNECTED`/`CONNECTING`/`DISCOVERING`/`SUBSCRIBING`/`READY`) |
| `events: SharedFlow<PenEvent>` | Typed stream of the same events as the callbacks (no subscriber is required) |
| `logLevel` | `NONE`/`ERROR`/`WARN`/`INFO`/`DEBUG` (default `WARN`) |
| `squeezeSource` | Which path delivers squeeze: `KEY_EVENT` (default; BLE `53` is dropped), `BLE`, or `BOTH` |

`ListenerAdapter` is an empty implementation of `Listener` for Java callers. `init` retries a
command once when its ACK is missing (the successful path is unchanged).

**Squeeze delivery:** the default is `SqueezeSource.KEY_EVENT`, so one physical press produces
exactly one `onKeyEvent(...) == Gesture.SQUEEZE` and the BLE `53` frame is ignored. KeyEvent
requires `bindEngine()` (TouchFilm) and app focus; for background squeeze (foreground service)
set `squeezeSource = SqueezeSource.BLE` (or `BOTH` for the pre-1.1.0 behaviour).

### Gestures

| API | Description |
|---|---|
| `onKeyEvent(event: KeyEvent): Gesture?` | Call from `dispatchKeyEvent`; decides by scan code |
| `Gesture.SQUEEZE / SWIPE_UP / SWIPE_DOWN / DOUBLE_TAP` | Each carries `hidUsage` / `linuxScan` / `androidKeycode` / `label` |

### PencilEngine

| API | Description |
|---|---|
| `bindEngine()` | Bind → register → enable TouchFilm/Posture, all automatic |
| `engineUnbind()` | Unbind |
| `engineRegister(cb, pkg): Boolean` | txn#4 (parcel order: **binder first, String second**) |
| `engineUnregister(): Boolean` | txn#2 (0 args, no enforce) |
| `engineSetFeature(feature, on): Int?` | txn#3. `FEATURE_COLORPICK` / `FEATURE_POSTURE` / `FEATURE_TOUCHFILM` |
| `TXN_REGISTER=1 / TXN_UNREGISTER=2 / TXN_TRIGGER=3 / TXN_REGISTER_PKG=4` | Transaction numbers |

### Listener (all with default implementations — override only what you need)

`onPenConnected` / `onPenDisconnected` / `onHoverProximity` / `onSqueeze(down)` /
`onGestureEvent(code, payload)` / `onImuFrame(axes, raw)` / `onBattery(pct)` /
`onUnknownFrame(raw)` / `onInitComplete(ok, total)` / `onEngineEvent(type, a, b)` /
`onEngineBound()` / `onEngineDisconnected()`

### Coroutine (suspend) & background reception

| API | Description |
|---|---|
| `suspend startUp(timeoutMs): Boolean` | One-shot setup: discovery → connect → init → engine bind |
| `suspend resolvePen / connectPen / awaitConnected / runInit / awaitGesture / awaitSqueeze / awaitEngineBound / awaitEngineEvent` | Timeout-aware awaiters (details in SDK_SPEC §10-1) |
| `stylusSetting(key)` / `observeStylusSettings { k, v -> … }` / `gestureAssignments()` | Read/observe stylus gesture-assignment settings (**no permission needed**, function-ID table in §5-6) |
| `FocusPenService.kt` (bundled) | Foreground-service template that keeps fe12 events (squeeze …) flowing while backgrounded; set `squeezeSource = SqueezeSource.BLE` (§10-2) |

★`kotlinx-coroutines-android` is an **api** dependency of the SDK (compile scope in the POM),
so hosts can call the coroutine API with `lifecycleScope.launch { … }` without adding it.

---

## Directory layout

```
.
├── focuspen/                           ← SDK library module (AAR)
│   ├── build.gradle                    ← namespace + publishing (io.github.milcloline:focuspen:1.2.0)
│   ├── consumer-rules.pro              ← R8 rules applied to host apps
│   └── src/
│       ├── main/
│       │   ├── AndroidManifest.xml     ← permissions + <queries> merged into the host
│       │   ├── aidl/…/IPencilEngineCallback.aidl
│       │   └── java/io/github/milcloline/focuspen/
│       │       ├── FocusPenSdk.kt          ← user-facing API / frame dispatch
│       │       ├── PenGattLink.kt          ← connection state, ACKs (no Android imports)
│       │       ├── GattTransport.kt        ← transport boundary + UUIDs
│       │       └── AndroidGattTransport.kt ← BluetoothGatt adapter
│       └── test/…/                         ← FocusPenSdkProtocolTest, PenGattLinkTest, FakeGattTransport
├── FocusPenProSDK/                     ← samples + specification
│   ├── PenSmokeTest.kt                 ← minimal runnable example
│   ├── FocusPenService.kt              ← foreground-service template
│   ├── AndroidManifest.example.xml
│   ├── SDK_SPEC.md                    ← Japanese specification
│   └── SDK_SPEC_en.md                 ← English specification
├── sample/                             ← minimal Shizuku-free sample app
├── app/                                ← verification / debug app
│   └── src/main/…
├── focuspen/api/focuspen.api           ← public API dump (apiCheck)
├── CHANGELOG.md
├── scripts/check-sdk-sync.sh
├── .github/workflows/ci.yml            ← build / test / lint / R8 / sample
├── .github/workflows/release.yml       ← tag-triggered GitHub Packages release
├── README.md / README_ja.md
├── LICENSE
└── gradlew …
```

---

## Verification status

- **Device**: Xiaomi `piano_global` (25091RP04G) / Android 16 (API 36) / HyperOS
- **Dates**: 2026-11-27〜28 (every value in the spec is measured on hardware)

All paths passed with `PenSmokeTest.kt` (Kotlin SDK alone, no dependency on the Java prototype):

```
② engine bound (register + TouchFilm + Posture done)      ← one bindEngine() call
① BLE ready
① fe12 squeeze down=true / ① battery=xx%
③ Gesture via KeyEvent: press
③ Gesture via KeyEvent: double tap
③ Gesture via KeyEvent: swipe up
③ Gesture via KeyEvent: swipe down
```

Server-side log (same moment):

```
PencilEngine_Service:   Add client record, client pid = 25139, client records count = 1
PencilEngine_TouchFilm: Client 25139 request touch film = true
PencilEngine_Posture:   Client 25139 request pencil posture = true
```

See [`FocusPenProSDK/SDK_SPEC_en.md`](FocusPenProSDK/SDK_SPEC_en.md) §9 for further verification logs.

---

## License

[MIT License](LICENSE) © 2026 milcloline

> This project is entirely AI-generated. Xiaomi Focus Pen Pro and HyperOS are Xiaomi products;
> this SDK is not an official Xiaomi offering. Use it at your own risk — the unofficial protocol
> may stop working after future OS updates.
