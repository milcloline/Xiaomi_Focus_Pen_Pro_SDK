package io.github.milcloline.focuspen

import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * [GattTransport] のテスト用フェイク。実機の GATT コールバックをテストから明示的に再生し、
 * SDK 側が発行した操作を記録する。
 */
internal class FakeGattTransport : GattTransport {

    val calls = CopyOnWriteArrayList<String>()
    val writes = CopyOnWriteArrayList<ByteArray>()

    var callback: GattTransport.Callback? = null
    var connectResult = true
    var services = PenGattServices(hasCommand = true, hasEvents = true, hasBattery = true)
    var writeResult = true
    var writeThrows = false
    var descriptorAvailable = true
    /** writeDescriptor に false を返す UUID（CCCD 記述子が見つからないケースの再現用） */
    val descriptorRejected = mutableSetOf<UUID>()
    /** requestMtu の戻り値（false = 要求が受け付けられない端末の再現用） */
    var mtuResult = true

    override fun connect(address: String, callback: GattTransport.Callback): Boolean {
        this.callback = callback
        calls += "connect:$address"
        return connectResult
    }

    override fun requestMtu(mtu: Int): Boolean {
        calls += "mtu:$mtu"
        return mtuResult
    }

    override fun discoverServices() {
        calls += "discover"
    }

    override fun setNotification(uuid: UUID, enable: Boolean): Boolean {
        calls += "notify:$uuid:$enable"
        return true
    }

    override fun writeDescriptor(uuid: UUID, enable: Boolean): Boolean {
        calls += "descriptor:$uuid"
        return descriptorAvailable && uuid !in descriptorRejected
    }

    override fun writeCharacteristic(uuid: UUID, value: ByteArray): Boolean {
        calls += "write:$uuid"
        writes += value
        if (writeThrows) throw SecurityException("denied")
        return writeResult
    }

    override fun disconnect() {
        calls += "disconnect"
    }

    override fun close() {
        calls += "close"
    }

    // ---- 実機コールバックの再生 ----

    fun connected() {
        requireNotNull(callback).onConnected()
    }

    fun mtuChanged(mtu: Int = 517, status: Int = 0) {
        requireNotNull(callback).onMtuChanged(mtu, status)
    }

    fun discovered(status: Int = 0) {
        requireNotNull(callback).onServicesDiscovered(status, services)
    }

    fun descriptorWritten(uuid: UUID = PenUuids.CHR_FE12, status: Int = 0) {
        requireNotNull(callback).onDescriptorWrite(uuid, status)
    }

    fun notification(uuid: UUID, vararg bytes: Int) {
        requireNotNull(callback).onCharacteristicChanged(
            uuid,
            ByteArray(bytes.size) { bytes[it].toByte() },
        )
    }

    fun disconnected(status: Int = 0) {
        requireNotNull(callback).onDisconnected(status)
    }

    fun connectFailed(status: Int) {
        requireNotNull(callback).onConnectFailed(status)
    }
}
