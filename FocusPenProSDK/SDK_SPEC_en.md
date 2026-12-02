# Xiaomi Focus Pen Pro SDK Specification

> 日本語版: [SDK_SPEC.md](SDK_SPEC.md)

**Target**: `:focuspen` library module (`FocusPenSdk.kt` / `PenGattLink.kt` / `GattTransport.kt`)
**Verification environment**: Xiaomi `piano_global` (25091RP04G) / Android 16 (API 36) / HyperOS
**Verification dates**: 2026-11-27〜28 (every value below is measured on hardware)

---

## 1. Overview

An SDK for driving the Xiaomi Focus Pen Pro without root, without the Miui SDK, without Mi Canvas.
It is split into the user-facing API (`FocusPenSdk`) and an Android-independent GATT link
(`PenGattLink`: connection state transitions, subscription order, write serialization, ACK matching),
and is distributed as the `:focuspen` library module (AAR).
BLE is accessed through the `GattTransport` boundary, so it can be tested on the JVM with a fake that
replays measured frames.
Functionality is organized into three paths.

```
┌────────────────────────────────────────────────────────────────┐
│                        FocusPenSdk                             │
├──────────────────┬──────────────────────┬──────────────────────┤
│ ① Direct BLE      │ ② PencilEngine        │ ③ Gesture receive     │
│   (GATT fe10/fe11 │   (raw Binder         │   (KeyEvent scan-code │
│    /fe12 + 180F)  │    transact           │    discrimination)    │
│                   │    IPencilEngine)     │                       │
├──────────────────┼──────────────────────┼──────────────────────┤
│ Receive:          │ Receive:              │ Receive:              │
│  - squeeze (pre-HID) │ - onChange(type,a,b) │ - press           │
│  - hover proximity│    (type=0 ColorPick) │ - swipe up/down   │
│  - battery        │                       │ - double tap      │
│  - IMU (not delivered) │ Send:             │                   │
│ Send:             │  - register listener  │ Requirements:     │
│  - haptics        │  - feature toggle     │ - bindEngine() done│
│  - init (20 cmds) │   (TouchFilm etc.)    │ - app has focus   │
└──────────────────┴──────────────────────┴──────────────────────┘
```

| Feature | Path | Condition |
|---|---|---|
| Press / swipe / double tap | ③ KeyEvent | TouchFilm enabled + focus |
| Hover proximity | ① fe12 `E2` | BLE connected only (always) |
| Squeeze detection (pre-HID) | ① fe12 `53` | BLE connected only. The default source is KeyEvent (§8 `squeezeSource`) |
| Battery | ① 2A19 | BLE connected only (always) |
| Haptics | ① fe11 `5E` | BLE connected only (always) |
| Pen setup initialization | ① fe11 init 20 commands | BLE connected only |
| ColorPick event | ② onChange | ColorPick enabled + listener registered |
| IMU (0x0032) | — | **Not obtainable from a normal app** (§7) |

---

## 2. Setup

### 2-1. Gradle

The SDK is distributed as the Android library module `:focuspen` (package
`io.github.milcloline.focuspen`). AIDL, the library Manifest, and consumer ProGuard rules are bundled
in the AAR.

**When using it from this repository**

```groovy
// settings.gradle
include ':focuspen'

// app/build.gradle
dependencies {
    implementation project(':focuspen')
}
```

**When using it as an AAR / from local Maven**

```bash
./gradlew :focuspen:publishToMavenLocal   # io.github.milcloline:focuspen:1.0.0
```

```groovy
repositories { mavenLocal() }
dependencies { implementation 'io.github.milcloline:focuspen:1.0.0' }
```

You can also place `focuspen/build/outputs/aar/focuspen-release.aar` in `libs/` and use
`implementation files('libs/focuspen-release.aar')`.

- The SDK has an **api** dependency on `kotlinx-coroutines-android` (compile scope in the POM,
  because `StateFlow` / `SharedFlow` are part of the public API). Hosts inherit the dependency
  automatically and can call the Coroutine API with `launch` / `runBlocking`
- R8/ProGuard rules for release builds (`consumer-rules.pro`) are bundled in the AAR and applied
  automatically to the consuming app's build

### 2-2. AndroidManifest.xml

The library Manifest merges the following into the consuming app via Manifest Merger.

```xml
<uses-permission android:name="android.permission.BLUETOOTH" android:maxSdkVersion="30"/>
<uses-permission android:name="android.permission.BLUETOOTH_ADMIN" android:maxSdkVersion="30"/>
<uses-permission android:name="android.permission.BLUETOOTH_CONNECT"/>
<queries>
    <package android:name="com.xiaomi.touchservice"/>
</queries>
```

- `BLUETOOTH_CONNECT` is a **runtime permission**. The host app must handle the request
  (e.g. `requestPermissions()`); the SDK does not request it internally
- Only when using BLE scanning (step ④ of `connectAuto()`), add the following on the host side:

```xml
<uses-permission android:name="android.permission.BLUETOOTH_SCAN"
    android:usesPermissionFlags="neverForLocation"/>
```

### 2-3. AIDL (bundled in the AAR)

`focuspen/src/main/aidl/com/xiaomi/touchservice/pencilengine/IPencilEngineCallback.aidl`:

```aidl
package com.xiaomi.touchservice.pencilengine;
interface IPencilEngineCallback {
    void onChange(int type, int a, int b);
}
```

The Binder descriptor of the generated `IPencilEngineCallback.Stub`
(`com.xiaomi.touchservice.pencilengine.IPencilEngineCallback`) matches the on-device server
implementation, so it can be registered as a callback as-is. The library enables
`buildFeatures { aidl true }`, so no AIDL configuration is needed on the consumer side.

**★The AIDL `package com.xiaomi.touchservice.pencilengine;` must never be changed**
(it is part of the protocol: the descriptor of the system-side interface).

### 2-4. Package name

- The SDK package is `io.github.milcloline.focuspen` (matches the AAR namespace)
- It is independent of `applicationId`; they do not need to match
- The sample in `FocusPenProSDK/` uses `com.example.penkeylogger`. When copying it into an app,
  add `import io.github.milcloline.focuspen.FocusPenSdk`
- Do not change the AIDL package (§2-3)

---

## 3. Quick start

```kotlin
class MyActivity : Activity() {
    private val pen = FocusPenSdk(this, object : FocusPenSdk.Listener {
        override fun onSqueeze(down: Boolean)  { /* squeeze (independent of the HID path) */ }
        override fun onHoverProximity()        { /* pen approaching */ }
        override fun onBattery(pct: Int)       { /* battery level */ }
        override fun onEngineEvent(t: Int, a: Int, b: Int) { /* ColorPick etc. */ }
    })

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        pen.connectAuto()                   // ★discover and connect automatically (no address needed)
        //  To specify explicitly: pen.connect("00:11:22:33:44:55")
        pen.bindEngine()                    // register + auto-enable TouchFilm/Posture
    }

    // Gesture receive (press / swipe / double tap)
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

---

## 4. BLE protocol specification (path ①)

### 4-0. Automatic pen discovery (`connectAuto()` / `resolvePenAddress()`)

No hard-coded address is required. Resolution uses the **first method that succeeds**:

| Order | Method | Required permission | Notes |
|---|---|---|---|
| ① | Cache (previous resolution result; SharedPreferences) | None | Cleared by `forgetPen()` |
| ①b | **`Settings.Secure.miui_bluetooth_store_pen_address`** | None | The system records the pen address (measured value `XX:XX:XX:XX:XX:XX`). The DFU address is in `miui_bluetooth_store_pen_dfu_address` |
| ② | Name match among bonded devices (contains "focus pen", case-insensitive) | BLUETOOTH_CONNECT | Normally resolved here |
| ③ | Connected devices (`getConnectedDevices(GATT / HID_DEVICE)`) | BLUETOOTH_CONNECT | The pen is always connected via the system's HOGP link |
| ④ | BLE scan (8 s; name match or advertising UUID `0xFE10`) | API31+: `BLUETOOTH_SCAN` (neverForLocation recommended) / up to API30: `ACCESS_FINE_LOCATION` | The pen usually does not advertise while connected to the system, so this is a last resort |

- Measured: **resolved immediately via ①b (Secure settings) or ② bonded** (`pen resolved: XX:XX:XX:XX:XX:XX via ...`)
- The result is returned to the main thread as `(BluetoothDevice?, how)`. `how` is one of
  `cache / secure-settings / bonded / connected / scan / scan-timeout / no-adapter`
- When using `④`, add `BLUETOOTH_SCAN` to the Manifest and request it at runtime on the host side:

```xml
<uses-permission android:name="android.permission.BLUETOOTH_SCAN"
    android:usesPermissionFlags="neverForLocation"/>
```

### 4-1. GATT layout

| Service / Characteristic | UUID | Type |
|---|---|---|
| Firmware control | `0000fe10-aa6c-462a-964a-7f2ed5b3e512` | Service |
| ├ Command write | `0000fe11-…` | Write Without Response |
| └ Event receive | `0000fe12-…` | Notify |
| Battery | `0000180f-…` / `00002a19-…` | Standard / Read+Notify |
| CCCD | `00002902-…` | Descriptor |

MTU is requested as 517. Connection uses `connectGatt(autoConnect=true, TRANSPORT_LE)`.

### 4-2. ACK rule

**The first byte of an ACK returned on fe12 = the command's first byte | 0x80.**
(`52`→`D2`, `30`→`B0`, `31`→`B1`, `5B`→`DB`, `5E`→`DE` …)

### 4-3. init sequence (20 commands, waiting for every ACK)

| # | Command (hex) | Expected ACK | Meaning |
|---|---|---|---|
| 1 | `5200` | `D2-01-01` | Start initialization |
| 2 | `0000` | `80-01-FF` | State query |
| 3 | `0100` | `81-02-71-03` | Version query |
| 4 | `0200` | `82-02-00-00` | Query |
| 5 | `0300` | `83-03-01-01-00` | Query |
| 6 | `0400` | `84-01-00/FF` | Slot switch |
| 7 | `301EA4C3BE0DF9F00300A01E3E171A041A0300000D680000052800000D68F401` | `B0-00` | Config blob #1 (30B) |
| 8 | `3108**00**03[SessionID 4B]2800` | `B1-00` | Session registration slot=0 |
| 9 | `3203002800` | `B2-00` | Configuration |
| 10 | `0400` | `84-01-01/FF` | Slot switch |
| 11 | `301EA4C3BE0DF9F00301A01E3E171A041A0100000D680000052800000D68F401` | `B0-00` | Config blob #2 |
| 12 | `3108**01**03[SessionID 4B]2800` | `B1-00` | Session registration slot=1 |
| 13 | `3203012800` | `B2-00` | Configuration |
| 14 | `33046B07FCDA` | `B3-00` | Commit |
| 15 | `510101` | `D1-00` | Setting ON |
| 16 | `5F0101` | `DF-01-01` | Setting ON |
| 17 | `5A0103` | `DA-01-01` | Setting ON |
| 18 | `5C0401C2012C` | `DC-01-01` | Setting ON |
| 19 | `610101` | `E1-00` | Setting ON |
| 20 | `5B0101` | `DB-01-01` | **Enable IMU/gesture stream** |

- Use a session ID that does not collide with the system's (`9B6FEF43`); the default `ABCD1234` is recommended
- Measured: all 20 commands ACKed successfully (`onInitComplete(ok, 20)`)
- The 4 bytes of `33` may stay fixed; the session ID can be replaced (e.g. `AABBCCDD`)

### 4-4. Event codes (fe12 notifications)

| First byte | Format | Meaning | Listener |
|---|---|---|---|
| `53 01 01` / `53 01 00` | 2B | Squeeze down/up | `onSqueeze(down)` (only when `squeezeSource` is `BLE`/`BOTH`) |
| `E2 00` | 2B | Hover proximity (approaching the screen) | `onHoverProximity()` |
| `DE 00` | 2B | Gesture detection started | `onGestureEvent(0xDE, …)` |
| `D0 00` | 2B | Gesture performed (swipe committed) | `onGestureEvent(0xD0, …)` |
| `0x32…` | 20B | IMU frame (**normally not delivered** §7) | `onImuFrame(axes, raw)` |
| Anything else (b0&0x80==0) | — | Unknown frame | `onUnknownFrame(raw)` |
| b0&0x80!=0 | — | ACK (consumed while init waits) | — |

Note: a swipe is `DE-00` → about 100 ms later → `D0-00`. A double tap is `DE-00` only.

### 4-5. Outgoing commands

| Purpose | Command | API |
|---|---|---|
| Haptics (click) | `5E 02 03 80` | `vibrate(HAPTIC_CLICK)` — strong short click (confirmed by feel on device) |
| Haptics (MEDIUM_1) | `5E 02 04 80` | `vibrate(HAPTIC_MEDIUM_1)` — a "ton" downward buzz, weak and longer (confirmed by feel on device) |
| Haptics (MEDIUM_2) | `5E 02 05 80` | `vibrate(HAPTIC_MEDIUM_2)` — a "tan" upward buzz, weak and longer; similar strength to MEDIUM_1 but a different direction (confirmed by feel on device) |

`HAPTIC_MEDIUM` is the 1.1.x name and is kept as a `@Deprecated` alias of `HAPTIC_MEDIUM_1`
(`0x04`, `DeprecationLevel.WARNING`, `ReplaceWith("FocusPenSdk.HAPTIC_MEDIUM_1")`). New code should use
`HAPTIC_MEDIUM_1`. `HAPTIC_SOFT_LONG` (`0x05`) never shipped, so it has no alias.
| Other patterns | `5E 02 xx 80` | ACK is returned but no vibration (only 0x03/0x04/0x05 respond) |
| Stream ON | `5B 01 01` | `enableImuStream(true)` |
| Stream OFF | `5B 01 00` | `enableImuStream(false)` |

### 4-6. IMU frame (0x0032) format

- 20B / about 50 Hz / 2B header + int16 LE series
- At rest `az≈0x1000` (4096, 1G); during a gesture gy/gx swing by several thousand
- **Reception is impossible** (§7). Only the parser implementation is provided

### 4-7. Robustness (write queue / BT auto recovery / error notification)

- **Write serialization queue**: every fe11 write (vibrate / init / enableImuStream /
  sendRawCommand) goes through a single-threaded queue. GATT can drop back-to-back writes,
  so a 30 ms gap is inserted after each write
- **BT auto recovery** (`autoRecovery = true` by default):
  - Bluetooth OFF → `onPenDisconnected()`
  - Bluetooth ON → automatic reconnect after 1.2 s → once the bridge is ready, **replays init
    if it has already run** (restoring the stream/session. Measured: up to `81 02 71 03` (version ACK))
- **Error notification**: GATT disconnect with `status≠0` and write failures go to `onPenError(status, message)`
- **Version retrieval**: from the ACK `81-02-71-03` of init cmd#3 (`0100`), accessible via
  `penVersion()` (raw bytes in "71 03" form)

### 4-8. Raw frames / raw commands (for protocol observation)

| API | Description |
|---|---|
| `sendRawCommand(bytes: ByteArray)` | Send an arbitrary fe11 command |
| `Listener.onRawFe12Frame(raw)` | **All** fe12 frames (including ACKs, no throttling). Can be suppressed with `emitRawFrames = false` |

Frames other than known events also flow to `onUnknownFrame(raw)` (throttled to one per second).
When you discover a new command, observe it with these two, then promote it to a constant/API —
that is the extension flow.

---

## 5. PencilEngine specification (path ②)

### 5-1. Bind conditions

Manifest of the on-device `TouchService.apk` (checked with aapt2):

```
service com.xiaomi.touchservice.TouchService
    exported=false                                ← action "touchservice.intent.bind" resolves here
service com.xiaomi.touchservice.pencilengine.PencilEngineManagerService
    exported=true  permission=null  no intent-filter
sharedUserId="android.uid.system"
```

- **Always use an explicit ComponentName**. With `action + setPackage` it resolves to
  `.TouchService` (`exported=false`) and throws `SecurityException`
- UID 1000 / sharedUserId are **irrelevant** to whether binding succeeds (measured success from
  a normal app UID 10xxx)
- Shizuku is not needed either

```java
Intent i = new Intent("touchservice.intent.bind");
i.setComponent(new ComponentName("com.xiaomi.touchservice",
    "com.xiaomi.touchservice.pencilengine.PencilEngineManagerService"));
```

### 5-2. IPencilEngine transaction map (confirmed by measurement)

interface descriptor: `com.xiaomi.touchservice.pencilengine.IPencilEngine`

| txn | Method | Arguments (parcel order) | Return |
|---|---|---|---|
| 1 | `registerListener(IPencilEngineCallback)` | StrongBinder | void |
| 2 | `unregisterListener()` | **none** (no enforce, always succeeds) | void |
| 3 | `triggerFunction(int f, int v)` | Int, Int | **Int** (0=success, -1=not registered) |
| 4 | `registerListenerByPackageName(cb, String pkg)` | **StrongBinder → String** | void |

**Parcel order caveat**: the register variants write the **binder first and the String second**.
(In reverse order the server reads the string length field as a binder and the registration is invalidated.)

**Behavior usable for probing**: `Stub.onTransact` runs in the order "enforceInterface → read arguments →
`enforceNoDataAvail` → method body". If the arguments are stacked incorrectly, `enforceNoDataAvail`
rejects the call and **the method body never runs** (zero side effects). Only txn#2 has no arguments,
so it has no enforce and returns success no matter what cargo is loaded — meaning unregister always
fires. → When probing, **register last**.

### 5-3. Client management (server-side implementation, confirmed by disassembly)

- `SparseArray<ClientRecord>` **keyed by PID**
- Re-registering the same PID is rejected with `"Can't register repeat client"` (not overwritten)
- The `pkg` at registration is recorded as the app's own package name and used by
  `getPackageNameByPid(pid)` → system notification (identifying the target of TouchFilm/Posture)
- The callback binder is `linkToDeath`'d; process death releases it automatically

### 5-4. Feature toggle `triggerFunction(f, v)`

| f | Controller | Behavior |
|---|---|---|
| 0 | ColorPickController | **Ignores argument v**. Auto-ON if not enabled (a color picker, not `enableStylusTouchFilmForApp`). **Cannot be disabled** |
| 1 | PencilPostureController | ON/OFF via `v != 0` (IMU posture calculation; `PencilPostureService` runs in system_server) |
| 2 | **TouchFilmController** | ON/OFF via `v != 0`. **The switch that delivers gesture keys to the focused app** |

Internal path: `setEnabled(pid, on)` → `getPackageNameByPid(pid)` → Bundle{package_name, enable_status}
→ `miui.hardware.input.MiuiInputManager.enableStylusTouchFilmForApp(pkg, on)` (reflection)

### 5-5. onChange callback

interface descriptor: `com.xiaomi.touchservice.pencilengine.IPencilEngineCallback`

```
onChange(int type, int a, int b)
```

- **type=0 is ColorPick-only** (the only caller that issues
  `notifyClient(pid, 0, a, b)` is ColorPickController)
- Measured value: `(0, 7, 0xFFFAFAFA)` = (colorSpace=7, ARGB color). One shot per hover approach
- **IMU / gestures do not flow through the callback** (the §6 KeyEvent path is the correct one)
- Note that enabling ColorPick attaches a floating color picker (`PencilEngine_FloatPicker`)
  (it cannot be disabled; it disappears on unregister/restart)

### 5-6. System stylus settings (Settings.System)

Real keys confirmed with `settings list system` on device (readable from the SDK without permissions):

| Key | Measured value | Meaning |
|---|---|---|
| `stylus_double_click_status` | **1** | **Function ID assigned to double tap** (0 = none) |
| `stylus_pinch_status` | **3** | **Function ID assigned to press (pinch/squeeze)** (0 = none) |
| `stylus_hover_enable` | 1 | Hover |
| `stylus_brush_preview_enable` | 1 | Brush preview |
| `stylus_quick_note_screen_off` | 0 | Quick note when screen off |
| `stylus_hall_status` | 1 | Hall sensor (pen attached) |
| `stylus_handwriting_enable` | null | Handwriting |
| `stylus_pencil_engine_version` | "0.3.2" | PencilEngine version |
| `stylus_pinch_pressure_adjust` | 1 | Pinch pressure adjustment |

**Function ID table (confirmed by selecting every option in the settings UI on device)**:

| ID | Function | Notes |
|---|---|---|
| 0 | None | ⚠️ Writing it stops all pen input (measured) |
| 1 | Toggle brush ⇄ eraser | Default value for double_click |
| 2 | Switch to previous brush | |
| 3 | Show color wheel | Default value for pinch |
| 4 | Show brush settings | |
| 5 | Show shortcut panel | |

- **IDs are global numbers tied to the function, not to the gesture** (confirmed because
  `double_click=4` and `pinch=4` were the same function "show brush settings")
- The settings screen has only the options above (no extra entries — the table is complete)
- Measured that `observeStylusSettings()` captures every consecutive write from the settings UI

**★Important caveat (measured)**: writing `0` to `stylus_double_click_status` and
`stylus_pinch_status` not only stops gesture-key injection but
**stopped all pen input (including drawing/hover)**.
→ The SDK exposes these as **read-only** (`stylusSetting(key)` + `observeStylusSettings()`).
If you must write them back, restore the measured values (1 / 3).

Mi Canvas monitors `stylus_double_click_status` with a **ContentObserver**: if 0 it says
"Stylus double tap is disabled"; if non-zero it passes **that value as the function ID** to an
internal callback (confirmed by disassembly). In other words this value is the
"gesture → function" assignment setting, written by the settings UI (pen settings screen).

---

## 6. Gesture specification (path ③)

### 6-1. Data flow (confirmed by measurement)

```
Pen firmware (no buttons; converts gestures into HID keys itself)
  → Bluetooth HID (HOGP) → kernel uhid → event16/17/18
    → InputReader (the 3 devices are merged by UniqueId=BLE address,
      becoming a single InputDevice "Xiaomi Focus Pen Pro Mouse")
    → converted to KEYCODE_BUTTON_* by the vendor KL
    → KeyEvent to the focused app
```

`event16`=Mouse / `event17`=Keyboard / `event18`=vendor (silent).
All have `bus=0x0005 / vendor=0x0022 / product=0x5081`.

### 6-2. Gesture ↔ key mapping (verified on device)

| Gesture | BLE/fe12 code | HID usage (MSC_SCAN) | Linux key (scan) | Android keycode |
|---|---|---|---|---|
| **Press (squeeze)** | — | `0x6E` | `KEY_F19` (189) | `KEYCODE_BUTTON_7` |
| **Double tap** | `DE` | `0x58` | `KEY_KPENTER` (96) | `KEYCODE_BUTTON_8` |
| **Swipe up** | `DE→D0` | `0x61` | `KEY_KP9` (73) | `KEYCODE_BUTTON_9` |
| **Swipe down** | `DE→D0` | `0x5B` | `KEY_KP3` (81) | `KEYCODE_BUTTON_10` |

> ⚠️ Older material claimed `0x58`=press / `0x6E`=double tap, but **on device it is the reverse**.
> App-side detection uses the **scan code (`KeyEvent.getScanCode()`, a public API)**.
> Do not rely on the conversion to `KEYCODE_BUTTON_*`, since it depends on the vendor KL.

### 6-3. Receive conditions (TouchFilm switch behavior, measured)

| Gesture | TouchFilm ON | TouchFilm OFF |
|---|---|---|
| Press (F19) | ✅ delivered | ❌ reaches the kernel but is dropped in the app |
| Swipe up/down (KP9/KP3) | ✅ delivered | ❌ same as above |
| Double tap (KPENTER) | ✅ delivered | ✅ delivered (managed by its own setting) |

- TouchFilm ON = `triggerFunction(2, 1)` = `enableStylusTouchFilmForApp(pkg, true)`
- Applies "**while the package of the enabled client holds focus**"
- When OFF, the pen keeps emitting HID reports, but the system consumes them

---

## 7. Limitations (things that cannot be done, confirmed by measurement)

### 7-1. IMU (0x0032) cannot be obtained from a normal app

| Test | Result |
|---|---|
| Full replay of the 20-command init from our own connection | **ACK 20/20**, but 0x0032 never arrives on our connection |
| Re-register `31` with a custom session ID (ABCD1234) | ACK returned but no stream |
| Send `5B0101` alone | Only ACK `DB-01-01` is returned |
| Subscribe to HID Report (0x2A4D) | Rejected with `BLUETOOTH_PRIVILEGED` |

→ The IMU stream is **privileged data that flows only on the system's HOGP link (HID connection)**.
It does not even reach nRF Connect (consistent with info.md §12-1).

### 7-2. Side rotation (roll around the pen axis) cannot be obtained

| Test | Result |
|---|---|
| Fix the pen tip completely and roll → `AXIS_TILT` / `AXIS_ORIENTATION` | **Unchanged across 13 consecutive samples** (tilt=0.304 / orient=-0.416) → both axes come from the NVT digitizer |
| fe12 events during a roll | No `DE`/`D0` etc. |
| event18 (vendor HID) | Silent |

→ The roll IMU data is consumed inside the system (`PencilPostureService`).
It cannot be obtained from an app. The tilt/orient axes can only be used as an approximation of
"the pen's tilt direction".

### 7-3. Other caveats

- `triggerFunction(0, …)` (ColorPick) shows a floating window and cannot be disabled.
  Do not turn it ON except for experiments
- Re-registration from the same PID is rejected, so re-running `bindEngine()` is effectively
  once per process (requires a process restart, or `engineUnregister()` → re-registration is
  impossible because the PID is the same)
- **`disconnect()` (engineUnbind) does not remove the client record** (measured 2026-11-30):
  unbind then `bindEngine()` again with the same PID returns
  `PencilEngine_TouchFilm: Client <pid> request touch film = true` (W: has been set enabled)
  without re-registration, and the toggle succeeds (0). Therefore **`disconnect()` intentionally
  does not call `engineUnregister()`** (calling it risks killing the engine via same-PID
  re-registration rejection). If the record is lost (e.g. server restart, toggle -1), the SDK
  re-registers exactly once
- Only double tap is delivered even with TouchFilm OFF (managed by the system's
  "stylus double tap" setting)

---

## 8. API reference (FocusPenSdk.kt)

### Connection

| API | Description |
|---|---|
| `connect(address: String)` | BLE connect (autoConnect=true, explicit address) |
| `connectAuto(onResult: ((BluetoothDevice?, String) -> Unit)?)` | **Discover automatically and connect** (§4-0) |
| `resolvePenAddress(onResult: (BluetoothDevice?, String) -> Unit)` | Discovery only (does not connect) |
| `forgetPen()` | Clear the resolved-address cache |
| `missingPermissions(forScan: Boolean = false): List<String>` | List of missing runtime permissions (include scan permissions when `forScan = true`) |
| `sendRawCommand(bytes: ByteArray): Boolean` | Send an arbitrary fe11 command (§4-8; false if not connected / not ready) |
| `penVersion(): String?` | Firmware version (obtained after init, §4-7) |
| `autoRecovery: Boolean` | Automatic reconnect on BT OFF→ON plus init replay (default true). **Does not reconnect after an explicit `disconnect()`** |
| `disconnect()` | Disconnect + engineUnbind (does not auto-reconnect on BT recovery after an explicit disconnect; resume with `connect()`) |
| `isBleConnected(): Boolean` | Connection state |
| `runInitSequence(onDone: ((ok, total) -> Unit)?)` | Replay the 20-command init |
| `enableImuStream(on: Boolean): Boolean` | `5B0101` / `5B0100` |
| `vibrate(pattern: Byte = HAPTIC_CLICK): Boolean` | Haptics (`HAPTIC_CLICK`=strong short click / `HAPTIC_MEDIUM_1`=downward "ton" / `HAPTIC_MEDIUM_2`=upward "tan") |
| `close()` | Release all resources (disconnect + receivers + pending waits + write thread). `AutoCloseable` |
| `connectionState: StateFlow<ConnectionState>` | GATT state (`DISCONNECTED`/`CONNECTING`/`DISCOVERING`/`SUBSCRIBING`/`READY`) |
| `events: SharedFlow<PenEvent>` | Typed events with the same content as the callbacks |
| `logLevel` | `NONE`/`ERROR`/`WARN`/`INFO`/`DEBUG` (default `WARN`) |
| `squeezeSource` | Source of press delivery. Default `KEY_EVENT` (KeyEvent only; BLE `53` is dropped) / `BLE` / `BOTH` |

With the default `squeezeSource = KEY_EVENT`, a press is delivered exactly once as
`Gesture.SQUEEZE` from `onKeyEvent()` (requires TouchFilm from `bindEngine()` and focus).
To receive it in the background, set `squeezeSource = SqueezeSource.BLE`; for the same
both-source delivery as 1.0.0, use `BOTH`.

### Gestures

| API | Description |
|---|---|
| `onKeyEvent(event: KeyEvent): Gesture?` | Call from dispatchKeyEvent. Discriminates by scan code |
| `Gesture.SQUEEZE / SWIPE_UP / SWIPE_DOWN / DOUBLE_TAP` | Each holds `hidUsage` / `linuxScan` / `androidKeycode` |

### PencilEngine

| API | Description |
|---|---|
| `bindEngine()` | Automatically bind → register → enable TouchFilm/Posture |
| `engineUnbind()` | Unbind |
| `engineRegister(cb, pkg): Boolean` | txn#4 (binder→String order) |
| `engineUnregister(): Boolean` | txn#2 |
| `engineSetFeature(feature, on): Int?` | txn#3. `FEATURE_COLORPICK/POSTURE/TOUCHFILM` |
| Constants: `TXN_REGISTER=1 / TXN_UNREGISTER=2 / TXN_TRIGGER=3 / TXN_REGISTER_PKG=4` | Transaction numbers |

### Stylus settings (§5-6)

| API | Description |
|---|---|
| `stylusSetting(key, def): Int` | Read from Settings.System (no permission needed) |
| `stylusSettingString(key, def): String?` / `engineVersion()` | Read a String setting (`stylus_pencil_engine_version` = measured "0.3.2") |
| `observeStylusSettings(keys, onChange)` / `unobserveStylusSettings()` | Observe setting changes (ContentObserver, main-thread callback) |
| `gestureAssignments(): Pair<Int, Int>` | Current assignments (function IDs of double_click, pinch) |
| `StylusKey.DOUBLE_CLICK / PINCH / HOVER_ENABLE / ...` | Real key constants |
| `StylusFunc.NONE / BRUSH_ERASER_TOGGLE / PREV_BRUSH / COLOR_WHEEL / BRUSH_SETTINGS / SHORTCUT_PANEL` | Function IDs (0–5, all options) |
| `canWriteStylusSettings()` / `openWriteSettingsScreen(activity)` | Whether writing is allowed / permission screen (WRITE_SETTINGS) |
| `setStylusSetting(key, value, allowUnsafe): Boolean` | Write + read-back verification. **ID=0 is rejected by a safety guard** |
| `restoreStylusDefaults(): Boolean` | Restore the measured defaults (double_click=1 / pinch=3) |

### Listener (all have default implementations; override only what you need)

`onPenConnected` / `onPenDisconnected` / `onHoverProximity` / `onSqueeze(down)` /
`onGestureEvent(code, payload)` / `onImuFrame(axes, raw)` / `onBattery(pct)` /
`onUnknownFrame(raw)` / `onInitComplete(ok, total)` (fired when `runInitSequence` completes) /
`onPenError(status, message)` / `onRawFe12Frame(raw)` / `onEngineEvent(type, a, b)` /
`onEngineBound()` / `onEngineDisconnected()`

### Coroutine API (suspend — details in §10)

★`kotlinx-coroutines` comes as an api dependency of the SDK (call it with `launch` / `runBlocking`.
The SDK uses `suspendCancellableCoroutine`, with timeouts implemented by a Handler).

| API | Description |
|---|---|
| `suspend resolvePen(timeoutMs): BluetoothDevice?` | suspend version of `connectAuto` |
| `suspend connectPen(timeoutMs): BluetoothDevice?` | Auto-discovery → connect → GATT established |
| `suspend awaitConnected(timeoutMs): Boolean` | Wait for the connection to be established (immediately true if already done) |
| `suspend runInit(timeoutMs): Pair<Int, Int>?` | Run init and wait for completion (ok, total) |
| `suspend awaitInit(timeoutMs): Pair<Int, Int>?` | Wait for the auto-replayed init to complete |
| `suspend awaitGesture(target, timeoutMs): Gesture?` | Wait for the next specified gesture |
| `suspend awaitSqueeze(timeoutMs): Boolean` | Wait for the next press (down) |
| `suspend awaitEngineBound(timeoutMs): Boolean` | Wait for PencilEngine binding to complete |
| `suspend awaitEngineEvent(type?, timeoutMs): Triple<Int, Int, Int>?` | Wait for an engine onChange |
| `suspend startUp(timeoutMs): Boolean` | **One-shot initialization** (discover→connect→init→engine bind) |

---

## 9. Verification logs (excerpt)

### 9-1. Portability check (PenSmokeTest — all paths through the Kotlin SDK alone)

We embedded `PenSmokeTest.kt` (a minimal harness with only 20 lines of SDK calls) in the debug app
and ran it with **FocusPenSdk.kt alone**, without relying on the Java prototype (on device, 2026-11-28):

```
② engine bound (register + TouchFilm + Posture done)      ← done with one bindEngine() call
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

→ This proves that **following the steps in §2–§6 of this specification works in an external app**.
`PenSmokeTest.kt` is bundled as the minimal harness (implementation example).

### 9-2. Logs from the initial investigation (transaction identification / simultaneous gesture matching)

```
# Bind (from a normal app UID 10423)
bindService(direct) → true
✅ PencilEngine BOUND: com.xiaomi.touchservice.pencilengine.PencilEngineManagerService

# Register + feature toggles (server-side log, UID 1000)
PencilEngine_Service:  Add client record, client pid = 20751, client records count = 2
PencilEngine_TouchFilm: Client 20751 request touch film = true
PencilEngine_Posture:   Client 20751 request pencil posture = true

# Gesture receive (simultaneous getevent / KeyEvent matching, kernel 14 = app 14)
[KEY] KEYCODE_BUTTON_8  scan=0x60 (96)  ← HID 0x58 KPENTER  = double tap
[KEY] KEYCODE_BUTTON_7  scan=0xBD (189) ← HID 0x6E F19       = press
[KEY] KEYCODE_BUTTON_9  scan=0x49 (73)  ← HID 0x61 KP9       = swipe up
[KEY] KEYCODE_BUTTON_10 scan=0x51 (81)  ← HID 0x5B KP3       = swipe down

# init replay (from our own app connection)
init[20/20] 5B0101 → ACK=true
init done: 20/20 ACKed session=ABCD1234
```

---

## 10. Coroutine API and foreground service

### 10-1. Coroutine API (suspend)

The suspend functions in `FocusPenSdk.kt` are implemented with `suspendCancellableCoroutine`
(kotlinx.coroutines). `kotlinx-coroutines-android` is an **api** dependency of the SDK (compile
scope in the POM), so the host does not need to declare it separately (in a normal Android app you
can call it directly from `lifecycleScope.launch` etc.):

```gradle
implementation 'org.jetbrains.kotlinx:kotlinx-coroutines-android:1.6.4'  // or later
```

```kotlin
lifecycleScope.launch {
    if (!sdk.startUp()) return@launch      // discover→connect→init→engine bind in one shot

    // After that, just wait with suspend
    sdk.awaitGesture(FocusPenSdk.Gesture.DOUBLE_TAP, 60_000)?.let { g ->
        Log.i(TAG, "gesture: ${g.label}")
    }
    val (ok, total) = sdk.runInit() ?: (0 to 0)
    val ev = sdk.awaitEngineEvent(type = 0)   // wait for a ColorPick onChange
}
```

- Every function takes `timeoutMs` (default 10–45 s). On timeout the return value is
  `false` / `null` (`runInit`/`awaitInit` return `null`)
- If the coroutine is cancelled, pending waits are cleaned up automatically
- All of them resume from main-thread-delivered events

**On-device verification (2026-11-28)**:

```
⑤[suspend] resolvePen = XX:XX:XX:XX:XX:XX
⑤[suspend] awaitConnected = true
⑤[suspend] runInit = 20/20
⑤[suspend] awaitGesture(SQUEEZE) = press    ← wait for a pen press with suspend → captured
⑤[suspend] coroutine API done
```

### 10-2. Foreground service (background-receive template)

The bundled `FocusPenService.kt` is a template for continuing to receive fe12-based events
(squeeze / hover / battery) and PencilEngine callbacks while the app is in the background.
Porting steps for the host:

```xml
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE" />
<!-- API 33+: if you show a notification, you also need the POST_NOTIFICATIONS runtime grant
     (without it startForeground still succeeds and the service runs, but no notification is shown) -->

<service android:name=".FocusPenService"
         android:exported="false"
         android:foregroundServiceType="connectedDevice" />
```

```kotlin
context.startForegroundService(Intent(context, FocusPenService::class.java))
// Stop: context.stopService(Intent(context, FocusPenService::class.java))
```

- `startForeground()` must be called **within 5 seconds** of `startForegroundService()`
  (the template does it at the top of `onStartCommand`, with a type on API 29+)
- ★**On Android 14+ (API 34), startForeground with the `connectedDevice` type requires that the
  `BLUETOOTH_CONNECT` runtime permission has already been granted** (a Manifest declaration alone
  is not enough). Calling it without the grant throws SecurityException, so the template checks
  the permission state in `onStartCommand` and calls `stopSelf()` on exception. The host should
  finish requesting `missingPermissions()` before starting the service
- **Keep exactly one SDK instance per app** (two instances contend for the GATT connection).
  The template reuses the existing singleton
- ★Limitation (as measured in §7): **gestures (KeyEvent path) require focus, so they are not
  delivered in the background**. Only fe12-based and engine-based events reliably arrive in the background

**On-device verification (2026-11-28, with the app sent to HOME and the pen pressed)**:

```
isForeground=true types=0x00000010 (connectedDevice)
21:07:53  ① fe12 squeeze down=true   ← received in the background
21:07:59  ① fe12 squeeze down=true
21:08:05  ① fe12 squeeze down=true
(③ Gesture via KeyEvent does not fire in the background = as specified)
```
