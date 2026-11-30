@file:Suppress("DEPRECATION")

package io.github.milcloline.focuspen

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import androidx.annotation.RequiresPermission
import java.util.UUID

/**
 * [GattTransport] の Android 実装。
 *
 * `BluetoothGatt` の呼び出しだけを行い、状態遷移・購読順・ACK 判定は [PenGattLink] に任せる。
 * これにより [PenGattLink] は Android なしで JVM テストできる。
 */
internal class AndroidGattTransport(private val context: Context) : GattTransport {

    // connectGatt のコールバック（binder スレッド）と呼び出し側スレッドの
    // 両方から触られるため @Volatile
    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var callback: GattTransport.Callback? = null
    @Volatile private var command: BluetoothGattCharacteristic? = null
    @Volatile private var events: BluetoothGattCharacteristic? = null
    @Volatile private var battery: BluetoothGattCharacteristic? = null

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    override fun connect(address: String, callback: GattTransport.Callback): Boolean {
        this.callback = callback
        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = manager?.adapter ?: return false
        gatt = adapter.getRemoteDevice(address)
            .connectGatt(context, true, gattCallback, BluetoothDevice.TRANSPORT_LE)
        return true
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    override fun requestMtu(mtu: Int): Boolean {
        return try {
            gatt?.requestMtu(mtu) ?: false
        } catch (_: SecurityException) {
            false
        }
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    override fun discoverServices() {
        gatt?.discoverServices()
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    override fun setNotification(uuid: UUID, enable: Boolean): Boolean {
        val ch = characteristic(uuid) ?: return false
        return gatt?.setCharacteristicNotification(ch, enable) ?: false
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    override fun writeDescriptor(uuid: UUID, enable: Boolean): Boolean {
        val ch = characteristic(uuid) ?: return false
        val descriptor = ch.getDescriptor(PenUuids.CCCD) ?: return false
        descriptor.value = if (enable) {
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        } else {
            BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
        }
        return gatt?.writeDescriptor(descriptor) ?: false
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    override fun writeCharacteristic(uuid: UUID, value: ByteArray): Boolean {
        val g = gatt ?: return false
        val ch = characteristic(uuid) ?: return false
        ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        ch.value = value
        return g.writeCharacteristic(ch)
    }

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    override fun disconnect() = closeGatt()

    @RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
    override fun close() = closeGatt()

    @SuppressLint("MissingPermission")   // 呼び出し元の connect()/close() が権限を要求済み
    private fun closeGatt() {
        val g = gatt ?: return
        try { g.disconnect() } catch (_: Exception) {}
        try { g.close() } catch (_: Exception) {}
        if (gatt === g) {
            gatt = null
            command = null
            events = null
            battery = null
        }
    }

    private fun characteristic(uuid: UUID): BluetoothGattCharacteristic? = when (uuid) {
        PenUuids.CHR_FE11 -> command
        PenUuids.CHR_FE12 -> events
        PenUuids.CHR_BAT -> battery
        else -> null
    }

    private val gattCallback = object : BluetoothGattCallback() {

        @SuppressLint("MissingPermission")   // GATT 接続確立後の close は接続権限の範囲内
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        // エラー状態の GATT クライアントは close しないと枠（端末あたり最大 32）を
                        // 解放しない。要求を続けても notify は来ないため即座に諦める。
                        try { g.close() } catch (_: Exception) {}
                        if (gatt === g) {
                            gatt = null
                            command = null
                            events = null
                            battery = null
                        }
                        callback?.onConnectFailed(status)
                        return
                    }
                    callback?.onConnected()
                }
                BluetoothProfile.STATE_DISCONNECTED -> callback?.onDisconnected(status)
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) {
            callback?.onMtuChanged(mtu, status)
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                command = null
                events = null
                battery = null
                g.getService(PenUuids.SVC_FE10)?.let { svc ->
                    command = svc.getCharacteristic(PenUuids.CHR_FE11)
                    events = svc.getCharacteristic(PenUuids.CHR_FE12)
                }
                battery = g.getService(PenUuids.SVC_BAT)?.getCharacteristic(PenUuids.CHR_BAT)
            }
            callback?.onServicesDiscovered(
                status,
                PenGattServices(command != null, events != null, battery != null),
            )
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            callback?.onDescriptorWrite(d.uuid, status)
        }

        // フレームワーク側は API 33 から 3 引数版へ移行したが、minSdk 26 のため
        // 2 引数版で受け取る（API 33+ はフレームワークが 2 引数版へフォールバックする）
        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            val v = ch.value ?: return
            if (v.isEmpty()) return
            callback?.onCharacteristicChanged(ch.uuid, v.copyOf())
        }
    }
}
