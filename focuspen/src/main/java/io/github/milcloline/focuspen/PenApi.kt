package io.github.milcloline.focuspen

/**
 * 押し込み（squeeze）をどちらの経路から配信するか。
 *
 * - [KEY_EVENT]（既定）: KeyEvent（TouchFilm + フォーカス）のみ。BLE の fe12 `53` は捨てる。
 * - [BLE]: fe12 のみ。KeyEvent の SQUEEZE は返さない。
 * - [BOTH]: 両方（1.1.0 までの挙動）。
 *
 * KeyEvent はフォアグラウンドのみ、BLE はバックグラウンドでも届く。
 */
enum class SqueezeSource { KEY_EVENT, BLE, BOTH }

/** GATT の接続状態。購読完了で [READY]（= 書き込み可能）。 */
enum class ConnectionState {
    DISCONNECTED,
    CONNECTING,
    DISCOVERING,
    SUBSCRIBING,
    READY,
}

/**
 * コールバックと同じ内容を Flow で受け取るためのイベント型。
 * `FocusPenSdk.events` から購読する。
 */
sealed class PenEvent {
    object Connected : PenEvent()
    object Disconnected : PenEvent()
    object HoverProximity : PenEvent()
    data class Battery(val levelPercent: Int) : PenEvent()
    data class Squeeze(val down: Boolean) : PenEvent()
    data class GestureReceived(val gesture: FocusPenSdk.Gesture) : PenEvent()
    data class InitComplete(val okCount: Int, val total: Int) : PenEvent()
    object EngineBound : PenEvent()
    data class EngineEvent(val type: Int, val a: Int, val b: Int) : PenEvent()
    data class Error(val status: Int, val message: String) : PenEvent()
}
