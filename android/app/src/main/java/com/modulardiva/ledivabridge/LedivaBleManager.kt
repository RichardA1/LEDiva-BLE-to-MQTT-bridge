package com.modulardiva.ledivabridge

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.content.Context
import android.util.Log
import no.nordicsemi.android.ble.BleManager

/**
 * One instance per board. Nordic's BleManager gives each board its own operation queue,
 * so a slow write to one board never blocks another.
 *
 * GATT in one sentence: the board offers a "service" (a folder) containing two
 * "characteristics" (values): RX, which we write commands to, and TX, which the board
 * pushes messages on ("notifications") once we subscribe.
 */
class LedivaBleManager(context: Context, private val boardId: String) : BleManager(context) {

    /** Called (on the main thread) with each text message the board sends on TX. */
    var onMessage: ((String) -> Unit)? = null

    private var rx: BluetoothGattCharacteristic? = null
    private var tx: BluetoothGattCharacteristic? = null

    override fun getMinLogPriority(): Int = Log.INFO

    override fun log(priority: Int, message: String) {
        Log.println(priority, "LEDiva-$boardId", message)
    }

    /** After connecting: does this device have the LEDiva service and both characteristics? */
    override fun isRequiredServiceSupported(gatt: BluetoothGatt): Boolean {
        val service = gatt.getService(Uuids.SERVICE) ?: return false
        rx = service.getCharacteristic(Uuids.RX)
        tx = service.getCharacteristic(Uuids.TX)
        return rx != null && tx != null
    }

    /** Runs once per connection, before the board counts as "ready". */
    override fun initialize() {
        // Bigger packets: default MTU fits only 20 bytes, our JSON is up to 200.
        requestMtu(Uuids.MTU).enqueue()

        setNotificationCallback(tx).with { _, data ->
            data.value?.let { bytes -> onMessage?.invoke(String(bytes, Charsets.UTF_8)) }
        }
        enableNotifications(tx).enqueue()
    }

    override fun onServicesInvalidated() {
        rx = null
        tx = null
    }

    /** Write a text command to the board's RX characteristic. */
    fun send(text: String, onResult: (Boolean) -> Unit) {
        val characteristic = rx
        if (characteristic == null) {
            onResult(false)
            return
        }
        writeCharacteristic(
            characteristic,
            text.toByteArray(Charsets.UTF_8),
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        )
            .done { onResult(true) }
            .fail { _, _ -> onResult(false) }
            .enqueue()
    }
}
