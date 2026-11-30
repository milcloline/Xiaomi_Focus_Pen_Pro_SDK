package io.github.milcloline.focuspen

import java.util.UUID

/**
 * ペンが使う GATT の UUID。
 * SDK 本体（自動発見）と [PenGattLink] の両方から参照する単一の定義。
 */
internal object PenUuids {
    /** アドバタイズに含まれる場合がある fe10（16bit UUID の標準ベース） */
    val FE10_ADVERTISED: UUID = UUID.fromString("0000fe10-0000-1000-8000-00805f9b34fb")

    // ---- GATT UUID ----
    val SVC_FE10: UUID = UUID.fromString("0000fe10-aa6c-462a-964a-7f2ed5b3e512")
    val CHR_FE11: UUID = UUID.fromString("0000fe11-aa6c-462a-964a-7f2ed5b3e512") // CMD (WNR)
    val CHR_FE12: UUID = UUID.fromString("0000fe12-aa6c-462a-964a-7f2ed5b3e512") // EVT (notify)
    val SVC_BAT: UUID = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
    val CHR_BAT: UUID = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
}

/** サービスディスカバリで見つかったペン用キャラクタリスティックの有無 */
internal data class PenGattServices(
    val hasCommand: Boolean,
    val hasEvents: Boolean,
    val hasBattery: Boolean,
)

/**
 * BLE GATT のプリミティブ操作だけを持つ境界。
 *
 * - [AndroidGattTransport] は `BluetoothGatt` を呼ぶだけで、状態遷移・購読順・ACK 判定は持たない。
 *   それらは [PenGattLink] にあり、JVM テストで検証する。
 * - テスト用の `FakeGattTransport` は実測フレームを再生して同じ境界を叩く。
 */
internal interface GattTransport {

    interface Callback {
        fun onConnected()
        fun onConnectFailed(status: Int)
        fun onDisconnected(status: Int)

        /** MTU 交渉の結果。status != 0（失敗）でもリンクはデフォルト MTU で続行する */
        fun onMtuChanged(mtu: Int, status: Int)
        fun onServicesDiscovered(status: Int, services: PenGattServices)
        fun onDescriptorWrite(uuid: UUID, status: Int)
        fun onCharacteristicChanged(uuid: UUID, value: ByteArray)
    }

    /** @return false = Bluetooth アダプタが無い。例外（不正アドレス・権限）は呼び出し側で扱う */
    fun connect(address: String, callback: Callback): Boolean

    /** @return false = 要求が受け付けられなかった（即座に discoverServices へ進めること） */
    fun requestMtu(mtu: Int): Boolean
    fun discoverServices()
    fun setNotification(uuid: UUID, enable: Boolean): Boolean

    /** CCCD 書き込みを開始する。記述子が無ければ false（購読をスキップする） */
    fun writeDescriptor(uuid: UUID, enable: Boolean): Boolean
    fun writeCharacteristic(uuid: UUID, value: ByteArray): Boolean
    fun disconnect()
    fun close()
}
