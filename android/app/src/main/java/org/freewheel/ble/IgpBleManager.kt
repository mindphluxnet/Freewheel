package org.freewheel.ble

import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.content.Context
import android.util.Log
import kotlinx.coroutines.channels.Channel as KChannel
import kotlinx.coroutines.flow.MutableSharedFlow
import no.nordicsemi.android.ble.BleManager
import no.nordicsemi.android.ble.callback.WriteProgressCallback
import no.nordicsemi.android.ble.ktx.suspend
import org.freewheel.protocol.Channel
import org.freewheel.protocol.Frame
import org.freewheel.protocol.Messages
import org.freewheel.protocol.FrameAssembler
import org.freewheel.protocol.Incoming
import org.freewheel.protocol.Svc
import org.freewheel.protocol.WeatherRequest
import java.util.TimeZone
import java.util.UUID

/** Low-level GATT access: four TX/RX channel pairs, frames in, bytes out. */
class IgpBleManager(context: Context) : BleManager(context) {
    private val tx = HashMap<Channel, BluetoothGattCharacteristic>()
    private val rx = HashMap<Channel, BluetoothGattCharacteristic>()
    private val assembler = FrameAssembler()

    /** Everything the device sends, already reassembled into frames / files. */
    val incoming = KChannel<Incoming>(KChannel.UNLIMITED)

    /** Cycling status pushed by the device: 0 idle, 1 riding, 2 paused. */
    val cyclingStatus = MutableSharedFlow<Int>(extraBufferCapacity = 8)

    /** Emits whenever the device asks for weather data. */
    val weatherRequests = MutableSharedFlow<WeatherRequest>(extraBufferCapacity = 1)

    override fun isRequiredServiceSupported(gatt: BluetoothGatt): Boolean {
        for (ch in Channel.entries) {
            val service = gatt.getService(UUID.fromString(ch.service)) ?: continue
            service.getCharacteristic(UUID.fromString(ch.tx))?.let { tx[ch] = it }
            service.getCharacteristic(UUID.fromString(ch.rx))?.let { rx[ch] = it }
        }
        return Channel.entries.all { tx.containsKey(it) && rx.containsKey(it) }
    }

    override fun initialize() {
        requestMtu(247).enqueue()
        for ((ch, c) in rx) {
            setNotificationCallback(c).with { _, data -> data.value?.let { onData(ch, it) } }
            enableNotifications(c).enqueue()
        }
    }

    override fun onServicesInvalidated() {
        tx.clear()
        rx.clear()
        synchronized(assembler) { assembler.reset() }
    }

    private fun onData(ch: Channel, value: ByteArray) {
        val events = synchronized(assembler) { assembler.feed(ch, value) }
        for (ev in events) {
            if (ev is Incoming.Packet && Messages.isTimeRequest(ev.header)) {
                answerTime()
                continue
            }
            if (ev is Incoming.Packet && Messages.isStatusPush(ev.header)) {
                cyclingStatus.tryEmit(ev.header.result)
                continue
            }
            if (ev is Incoming.Packet && Messages.isWeatherRequest(ev.header)) {
                val req = WeatherRequest.parse(value)
                Log.i(TAG, "weather request ${value.joinToString("") { "%02x".format(it) }} → $req")
                weatherRequests.tryEmit(req)
                continue
            }
            if (ev is Incoming.Packet && ev.header.kind == Frame.KIND_RESULT && ev.header.service == Svc.BACK) {
                Log.i(TAG, "BACK result sub ${ev.header.sub} status ${ev.header.result}")
            }
            if (ev is Incoming.Packet && ev.header.kind == Frame.KIND_REQUEST) continue // e.g. AGPS: not supported
            incoming.trySend(ev)
        }
    }

    /** The device asks for the time every few seconds until it gets an answer. */
    private fun answerTime() {
        val c = tx[Channel.FOURTH] ?: return
        val now = System.currentTimeMillis()
        val data = Messages.timeResponse(now, TimeZone.getDefault().getOffset(now))
        writeCharacteristic(c, data, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE).split().enqueue()
    }

    /** Writes [data] to the channel, split into MTU-sized chunks. */
    suspend fun send(ch: Channel, data: ByteArray, onProgress: ((sent: Int, total: Int) -> Unit)? = null) {
        val c = tx[ch] ?: throw IllegalStateException("not connected")
        val chunk = (mtu - 3).coerceAtLeast(20)
        val req = writeCharacteristic(c, data, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
        if (onProgress != null) {
            req.split(WriteProgressCallback { _, _, index -> onProgress(minOf((index + 1) * chunk, data.size), data.size) })
        } else {
            req.split()
        }
        req.suspend()
    }

    override fun log(priority: Int, message: String) {
        if (priority >= Log.INFO) Log.println(priority, TAG, message)
    }

    companion object {
        const val TAG = "Freewheel"
    }
}
