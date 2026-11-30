# Changelog

## 1.1.0

### Added
- `ConnectionState` / `StateFlow` (`connectionState`) and a typed `PenEvent`
  `SharedFlow` (`events`) alongside the existing callbacks.
- `logLevel` (`NONE`/`ERROR`/`WARN`/`INFO`/`DEBUG`, default `WARN`) so host apps can
  silence MAC addresses and raw frames.
- Opt-in `dedupeSqueeze` (150 ms window, `squeezeDedupeWindowMs`) for pens that deliver
  the same squeeze through both the BLE and KeyEvent paths.
- `ListenerAdapter` for Java callers, `AutoCloseable` on `FocusPenSdk`, and
  `@JvmOverloads` on APIs with default arguments.
- JVM tests for the GATT link, squeeze dedupe, init retries, protocol constants.
- `:sample` module with a Shizuku-free minimal example.
- API validation (`apiDump`/`apiCheck`), Dokka HTML, POM metadata, optional GPG signing
  and a tag-triggered GitHub Packages release workflow.
- Minified (`minifyEnabled true`) release build in CI to exercise the consumer rules.

### Changed
- `kotlinx-coroutines-android` is now an `api` dependency because `StateFlow`/`SharedFlow`
  appear in the public API.
- `init` retries a command once when its ACK is missing (success path unchanged).

### Fixed
- GATT writes are serialised with the same 30 ms gap, subscription order and ACK rule as
  before, now covered by tests that replay recorded frames.

## 1.0.0

- Initial AAR release: BLE control, gestures, PencilEngine, stylus settings.
