# Xiaomi_Focus_Pen_Pro_SDK

***This is made by AI***

An SDK that exposes every feature of the Xiaomi Focus Pen Pro.
Works without root, without the Miui SDK, without Mi Canvas, and without Shizuku — from a normal app (UID 10xxx).

See [`FocusPenProSDK/SDK_SPEC.md`](FocusPenProSDK/SDK_SPEC.md) for the full specification and all measured values.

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

| Permission | Type | Notes |
|---|---|---|
| `android.permission.BLUETOOTH_CONNECT` | Runtime permission | The host app must request it (e.g. `requestPermissions()`); the SDK never requests it itself |
| `<queries><package android:name="com.xiaomi.touchservice"/></queries>` | Manifest declaration | Package visibility on Android 11+ (needed to bind PencilEngine) |

No location permission is required (the pen is not scanned; `connectGatt` is called with the MAC address directly).

### 4. Build environment

- Android Gradle Plugin 8.1.4 / Kotlin 1.9.22 / JDK 17
- `compileSdk 34`, `minSdk 26`, `targetSdk 34`, `buildToolsVersion '34.0.0'`
- With AGP 8 you must enable `buildFeatures { buildConfig true; aidl true }` explicitly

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
| Squeeze detection (pre-HID) | (1) fe12 `53` | BLE connected only (always) |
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

Dispatch is decided by the **scan code** (`KeyEvent.getScanCode()`, a hidden API accessed via reflection).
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

The SDK is a single file. Copy these two files into your project:

```
FocusPenProSDK/FocusPenSdk.kt                              ← the SDK (561 lines)
FocusPenProSDK/aidl/com/xiaomi/touchservice/pencilengine/
    IPencilEngineCallback.aidl                              ← callback AIDL
```

Example `app/build.gradle`:

```groovy
android {
    buildFeatures {
        buildConfig true
        aidl true          // required explicitly with AGP 8
    }
}
```

Example `AndroidManifest.xml`:

```xml
<uses-permission android:name="android.permission.BLUETOOTH_CONNECT"/>
<queries>
    <package android:name="com.xiaomi.touchservice"/>
</queries>
```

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
./gradlew testDebugUnitTest        # JVM unit tests (protocol constants and decision logic)
```

`.github/workflows/ci.yml` runs the sync check, the unit tests and `assembleDebug` on every push / pull request.

### Smoke check

On launch the log shows (follow with `adb logcat -s PenSmoke`):

```
② engine bound (register + TouchFilm + Posture done)
① BLE ready
① fe12 squeeze down=true / ① battery=xx%
③ Gesture via KeyEvent: press / double tap / swipe up / swipe down
```

Replace `PEN_ADDRESS` in [`FocusPenProSDK/PenSmokeTest.kt`](FocusPenProSDK/PenSmokeTest.kt)
with the BLE address of your own pen.

---

## Which copy is the source of truth

The same files exist in two places. **`FocusPenProSDK/` is the source of truth**; the copies
inside `app/` exist only so the verification app can compile and run them, and are currently
byte-identical to the originals.

| Source of truth (`FocusPenProSDK/`) | Copy (under `app/src/main/…`) |
|---|---|
| `FocusPenSdk.kt` | `app/src/main/java/com/example/penkeylogger/FocusPenSdk.kt` |
| `PenSmokeTest.kt` | `app/src/main/java/com/example/penkeylogger/PenSmokeTest.kt` |
| `aidl/.../IPencilEngineCallback.aidl` | `app/src/main/aidl/.../IPencilEngineCallback.aidl` |

After editing the source of truth, propagate it with:

```bash
cd Xiaomi_Focus_Pen_Pro_SDK
cp FocusPenProSDK/FocusPenSdk.kt \
   app/src/main/java/com/example/penkeylogger/FocusPenSdk.kt
cp FocusPenProSDK/PenSmokeTest.kt \
   app/src/main/java/com/example/penkeylogger/PenSmokeTest.kt
cp FocusPenProSDK/aidl/com/xiaomi/touchservice/pencilengine/IPencilEngineCallback.aidl \
   app/src/main/aidl/com/xiaomi/touchservice/pencilengine/IPencilEngineCallback.aidl

# confirm there is no drift
diff FocusPenProSDK/FocusPenSdk.kt app/src/main/java/com/example/penkeylogger/FocusPenSdk.kt
```

---

## Quick start

```kotlin
class MyActivity : Activity() {
    private val pen = FocusPenSdk(this, object : FocusPenSdk.Listener {
        override fun onSqueeze(down: Boolean)  { /* press (independent of the HID path) */ }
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

    override fun onDestroy() { pen.disconnect(); super.onDestroy() }
}
```

A minimal runnable example ships as
[`FocusPenProSDK/PenSmokeTest.kt`](FocusPenProSDK/PenSmokeTest.kt)
(a harness consisting of ~20 lines of SDK calls only).

### Changing the `package` when porting

| File | What to do |
|---|---|
| `FocusPenSdk.kt` | Replace the leading `package com.example.penkeylogger` with **your app's package — that's the only edit needed**. The SDK is self-contained (references no other file in this repo) |
| `PenSmokeTest.kt` / `FocusPenService.kt` | Templates. If you keep them, put them in the **same package as each other** (they reference one another). Safe to delete otherwise |
| `aidl/…/IPencilEngineCallback.aidl` | **Never change its package or directory** (the Binder descriptor is part of the protocol) |

`package` and `applicationId` are independent — they do **not** have to match
(details in SDK_SPEC §2-4).

---

## API reference

### Connection

| API | Description |
|---|---|
| `connect(address: String)` | BLE connect (`autoConnect=true`, `TRANSPORT_LE`, requests MTU 517) |
| `disconnect()` | Disconnect + engineUnbind |
| `isBleConnected(): Boolean` | Connection state |
| `runInitSequence(onDone: ((ok, total) -> Unit)?)` | Replay the 20-command init (waits for every ACK) |
| `enableImuStream(on: Boolean): Boolean` | `5B0101` / `5B0100` (ACK is returned, but IMU data never arrives) |
| `vibrate(pattern: Byte = HAPTIC_CLICK): Boolean` | Haptics (`HAPTIC_CLICK` / `HAPTIC_MEDIUM`) |
| `sendRawCommand(bytes: ByteArray): Boolean` | Raw fe11 write (returns false when not connected/ready) |
| `missingPermissions(forScan: Boolean = false)` | Missing runtime permissions (`forScan = true` only if you use the BLE-scan fallback) |
| `close()` | Release the receiver / content observer / write thread / engine (call from `onDestroy`) |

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
| `FocusPenService.kt` (bundled) | Foreground-service template that keeps fe12 events (squeeze …) flowing while backgrounded (§10-2) |

★Calling the coroutine API requires `kotlinx-coroutines-android` on the caller side
(`lifecycleScope.launch { … }`); the SDK file itself stays a single file.

---

## Directory layout

```
.
├── FocusPenProSDK/                     ← SDK distribution
│   ├── FocusPenSdk.kt                  ← the SDK (single file)
│   ├── PenSmokeTest.kt                 ← minimal runnable example (smoke test)
│   ├── FocusPenService.kt              ← foreground-service template (background rx)
│   ├── AndroidManifest.example.xml     ← manifest snippet to copy
│   ├── SDK_SPEC.md                     ← specification (protocol, measured values)
│   └── aidl/com/xiaomi/touchservice/pencilengine/
│       └── IPencilEngineCallback.aidl
├── README.md
├── README_ja.md
├── LICENSE                            ← MIT
├── app/                                ← verification / debug app
│   ├── build.gradle
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── aidl/                       ← AIDL files
│       │   ├── com/xiaomi/touchservice/pencilengine/
│       │   │   ├── IPencilEngineCallback.aidl
│       │   │   └── IPencilUserServiceCallback.aidl
│       │   └── moe/shizuku/priv/api/
│       │       ├── IPencilUserService.aidl
│       │       └── IPencilUserServiceCallback.aidl
│       └── java/com/example/penkeylogger/
│           ├── FocusPenSdk.kt          ← copy of the source of truth (see above)
│           ├── PenSmokeTest.kt
│           ├── MainActivity.java       ← Java prototype
│           ├── PencilUserService.java
│           └── XiaomiFocusPenBridge.java
├── gradlew                             ← Gradle wrapper (Gradle 8.5)
├── gradle/wrapper/
│   ├── gradle-wrapper.jar
│   └── gradle-wrapper.properties
├── build.gradle
├── gradle.properties
├── settings.gradle
└── .gitignore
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

See [`FocusPenProSDK/SDK_SPEC.md`](FocusPenProSDK/SDK_SPEC.md) §9 for further verification logs.

---

## License

[MIT License](LICENSE) © 2026 milcloline

> This project is entirely AI-generated. Xiaomi Focus Pen Pro and HyperOS are Xiaomi products;
> this SDK is not an official Xiaomi offering. Use it at your own risk — the unofficial protocol
> may stop working after future OS updates.
