package io.github.milcloline.focuspen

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
