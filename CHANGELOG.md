# Changelog

## Unreleased

## 1.2.1

### Changed
- 1.1.x の `HAPTIC_MEDIUM` を `HAPTIC_MEDIUM_1`（`0x04`）の `@Deprecated` エイリアスとして復活させた（`DeprecationLevel.WARNING` / `ReplaceWith` 付き）。1.2.0 の改名で 1.1.x からのソース互換が切れていたため。未リリースだった `HAPTIC_SOFT_LONG`（`0x05`）はエイリアスを残さない。
- `HAPTIC_MEDIUM` の `ReplaceWith` 式を `FocusPenSdk.HAPTIC_MEDIUM_1` に修飾した。素の `HAPTIC_MEDIUM_1` は `FocusPenSdk` の外では解決できず、IDE のクイックフィックスが未解決参照になっていた。

### Fixed
- Bluetooth OFF の通知（`STATE_OFF` / `STATE_TURNING_OFF`）で `link.markDisconnected()` と同時に `initOk` を false に戻すようにした。従来は `onDisconnected` 経由でしか戻らず、その通知が来ない BT OFF では BT ON 復旧後の `startUp()` が init をスキップしていた。

## 1.2.0

### Added
- 英語版仕様書 `FocusPenProSDK/SDK_SPEC_en.md` を追加。英語 README（`README.md`）の参照先を英語版へ差し替え、日本語 README（`README_ja.md`）は従来どおり `SDK_SPEC.md`（日本語）を参照する。両仕様書の先頭に相互リンクを追加。

### Changed
- 振動パターンを実機体感に合わせて整理：`HAPTIC_MEDIUM_1`（`0x04`、トンと下に振動）/ `HAPTIC_MEDIUM_2`（`0x05`、タンと上に振動）として再定義。実測では `5E 02 xx 80` の ACK は `0x00`〜`0x7F` で返るが、実際に振動するのは `0x03`（強い短いクリック）/ `0x04`（トンと下）/ `0x05`（タンと上）のみ。`HAPTIC_MEDIUM_1` と `HAPTIC_MEDIUM_2` は強度は同等だが振動の向きが異なる。KDoc・SDK_SPEC に体感の説明を記載。

### Fixed
- Bluetooth OFF の通知（`STATE_OFF` / `STATE_TURNING_OFF`）が `link.isReady` のときしかリンクを IDLE に戻さなかったため、CONNECTING / DISCOVERING / SUBSCRIBING 中に BT が切れると復旧できなくなっていた。`connect()` の再入ガード（`state != IDLE` で早期 return）と BT ON 復旧（IDLE のときだけ再接続）が噛み合い、`state` が非 IDLE のまま残ると再接続も `connect()` も走らない。READY 以外でも `markDisconnected()` で IDLE に戻し、`onPenDisconnected` は READY から落ちたときだけ通知するようにした。
- MTU 応答（`onMtuChanged`）がタイムアウト後に遅れて届くと `discoverServices` が二重に走り、READY に達した後でも DISCOVERING へ状態が後退していた。接続ごとの `discoverRequested` フラグで discover を 1 回に固定し（`requestMtu` が false のときと MTU タイムアウトも同じ経路）、`onMtuChanged` は DISCOVERING かつ未 discover のときだけ処理するようにした（`setState(DISCOVERING)` もしない）。
- `startUp()` が「一度でも init を走らせたか」（`initWasRun`）で init をスキップしていたため、途中で失敗しても再試行でやり直さなかった。init の成否を `initOk`（全コマンド ACK のときだけ true）で別管理し、失敗後の `startUp()` は init をやり直すようにした。BT 復帰時の自動 init も同じ判定で更新される。
- 切断（`PenGattLink.Delegate.onDisconnected` / 明示 `disconnect()`）で `initOk` を false に戻すようにした。従来は一度 init が全 ACK で完了すると、再接続後の `startUp()` が init をスキップしていた。
- `consumeAwaitedAck`（旧 `isAwaitedAck`）が期待 ACK と一致する最初のフレームを返した時点で ACK 窓を閉じるようにした。従来は窓を開けたままにしていたため、その後に来た同バイトの実イベント（`DE` = `EVT_GEST_START`）まで窓の残り時間（既定 1.2 秒）だけ typed イベントから落ちていた。

## 1.1.1

### Changed
- **Breaking-ish:** `startUp()` now requires **all** init commands to be ACKed
  (measured 20/20 on real hardware) instead of succeeding with a single ACK. Firmware
  that does not ACK every command would make `startUp()` always return `false`; in that
  case use `connect()` + `runInitSequence()` and judge `onInitComplete` yourself.
- `KeyEvent#getScanCode()` is a public framework API, so the SDK calls it directly instead
  of looking it up by reflection. No behaviour change on normal devices: unknown scan
  codes are ignored (never mapped through the vendor keyCode).
- Docs (KDoc / README / SDK_SPEC) aligned with the above changes and the actual `api`
  dependency on `kotlinx-coroutines-android` (hosts inherit it, no extra declaration).
- `bindEngine()` warns when `stylus_pencil_engine_version` differs from the measured
  `0.3.2` — the transaction numbers / feature IDs are reverse-engineered from that
  version and may break on a system update. README now notes that GitHub Packages
  needs a token to resolve even for public repos and that JitPack / Maven Central are
  alternatives.
- The measured pen MAC address is redacted from docs, KDoc and samples: prose/log
  excerpts use `XX:XX:XX:XX:XX:XX`, code and tests use the valid dummy
  `00:11:22:33:44:55` (git history is untouched).

### Fixed
- `vibrate()` mis-fired `onGestureEvent(0xDE)` on every haptic: the expected ACK for the
  `5E` command is `DE`, the same byte as `EVT_GEST_START` (confirmed on device, ACK arrives
  22–125 ms after the write). Frames matching the just-written command's expected ACK
  within a short window are no longer delivered as typed events; raw frames
  (`onRawFe12Frame`) still see everything.
- `disconnect()` no longer reconnects automatically when Bluetooth is toggled OFF→ON.
  Reconnection requires an explicit `connect()` call (this also covers `close()`).
- Gesture events from the BLE fe12 `DE`/`D0` frames no longer pretend to match a
  `Gesture` (they never could — the vendor codes are not scan/HID codes). `awaitGesture`
  and the `GestureReceived` event are now resolved by the `onKeyEvent` path only.
- A rejected fe12 CCCD write (`writeDescriptor` returning false, e.g. the descriptor is
  missing) now reports an error and stays in SUBSCRIBING instead of pretending to be
  READY. The battery subscription is still optional and skipped.
- A failed or unanswered MTU negotiation no longer stalls the link in DISCOVERING:
  `requestMtu` returning false falls through to `discoverServices` immediately, and a
  missing `onMtuChanged` response falls through after a 2 s timeout. MTU stays
  best-effort (writes work at the default MTU).
- `connectPen()` (and therefore `startUp()`) now tears the BLE link down when the
  connection attempt times out, so a pending `autoConnect=true` connection is not left
  dangling with nobody waiting for it. Plain `connect()` behaviour is unchanged.
- `connect()` no longer restarts the link while a connection attempt is already in
  progress (`CONNECTING`/`DISCOVERING`/`SUBSCRIBING` with the same address), and the
  Bluetooth ON recovery path uses the same guard — the two no longer race each other
  into a double `disconnect()`/`connect()`.
- PencilEngine rebinding: if the feature toggles return `-1` (unregistered — e.g. the
  server restarted and dropped the client record), the SDK now re-registers once and
  toggles again instead of failing the bind.
- The bundled `FocusPenService` template checks `BLUETOOTH_CONNECT` before
  `startForeground` and stops itself on a `SecurityException` (Android 14 requires the
  runtime permission to be granted for the `connectedDevice` type); documented in
  README / SDK_SPEC §10-2.
- Thread visibility: `initWasRun`, the GATT subscription queue/index and the
  `AndroidGattTransport` fields are now `@Volatile` (written/read across the GATT binder
  thread and the caller thread). A full ACK queue now drops the oldest frame instead of
  losing the newest one, and `awaitConnected()` re-checks `isReady` after registering its
  waiter so a concurrent READY cannot be missed until timeout.

## 1.1.0

### Added
- `ConnectionState` / `StateFlow` (`connectionState`) and a typed `PenEvent`
  `SharedFlow` (`events`) alongside the existing callbacks.
- `logLevel` (`NONE`/`ERROR`/`WARN`/`INFO`/`DEBUG`, default `WARN`) so host apps can
  silence MAC addresses and raw frames.
- `squeezeSource` (`KEY_EVENT` default / `BLE` / `BOTH`): squeeze is delivered from KeyEvent
  only by default and the BLE `53` frame is ignored, so one press produces one event.
- `ListenerAdapter` for Java callers, `AutoCloseable` on `FocusPenSdk`, and
  `@JvmOverloads` on APIs with default arguments.
- JVM tests for the GATT link, squeeze dedupe, init retries, protocol constants.
- `:sample` module with a Shizuku-free minimal example.
- API validation (`apiDump`/`apiCheck`), Dokka HTML, POM metadata, optional GPG signing
  and a tag-triggered GitHub Packages release workflow.
- Minified (`minifyEnabled true`) release build in CI to exercise the consumer rules.

### Changed
- **Breaking:** squeeze is no longer delivered from BLE by default. Background squeeze
  (foreground service) needs `squeezeSource = SqueezeSource.BLE`; `BOTH` restores 1.0.0.
- `kotlinx-coroutines-android` is now an `api` dependency because `StateFlow`/`SharedFlow`
  appear in the public API.
- `init` retries a command once when its ACK is missing (success path unchanged).

### Fixed
- GATT writes are serialised with the same 30 ms gap, subscription order and ACK rule as
  before, now covered by tests that replay recorded frames.

## 1.0.0

- Initial AAR release: BLE control, gestures, PencilEngine, stylus settings.
