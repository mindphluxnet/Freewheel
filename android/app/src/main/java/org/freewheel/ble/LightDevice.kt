package org.freewheel.ble

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.content.Context
import android.util.Log
import kotlinx.coroutines.channels.Channel as KChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import no.nordicsemi.android.ble.BleManager
import no.nordicsemi.android.ble.data.Data
import no.nordicsemi.android.ble.ktx.state.ConnectionState
import no.nordicsemi.android.ble.ktx.stateAsFlow
import no.nordicsemi.android.ble.ktx.suspend
import org.freewheel.R
import org.freewheel.protocol.Channel
import org.freewheel.protocol.FrameAssembler
import org.freewheel.protocol.Incoming
import org.freewheel.protocol.Light
import org.freewheel.protocol.LightMode
import org.freewheel.protocol.SmartConfig
import java.util.UUID

/** GATT access to a bike light: the FIRST frame channel plus the standard battery service. */
private class LightBleManager(context: Context) : BleManager(context) {
    private var tx: BluetoothGattCharacteristic? = null
    private var rx: BluetoothGattCharacteristic? = null
    private var battery: BluetoothGattCharacteristic? = null
    private val assembler = FrameAssembler()

    val incoming = KChannel<Incoming.Packet>(KChannel.UNLIMITED)
    val modePushes = MutableSharedFlow<Int>(extraBufferCapacity = 8)
    val batteryLevels = MutableSharedFlow<Int>(replay = 1, extraBufferCapacity = 4)

    override fun isRequiredServiceSupported(gatt: BluetoothGatt): Boolean {
        gatt.getService(UUID.fromString(Channel.FIRST.service))?.let { s ->
            tx = s.getCharacteristic(UUID.fromString(Channel.FIRST.tx))
            rx = s.getCharacteristic(UUID.fromString(Channel.FIRST.rx))
        }
        battery = gatt.getService(BATTERY_SERVICE)?.getCharacteristic(BATTERY_LEVEL)
        return tx != null && rx != null
    }

    override fun initialize() {
        requestMtu(247).enqueue()
        rx?.let { c ->
            setNotificationCallback(c).with { _, data -> data.value?.let(::onData) }
            enableNotifications(c).enqueue()
        }
        battery?.let { c ->
            setNotificationCallback(c).with { _, data -> data.getIntValue(Data.FORMAT_UINT8, 0)?.let { batteryLevels.tryEmit(it) } }
            enableNotifications(c).enqueue()
            readCharacteristic(c).with { _, data -> data.getIntValue(Data.FORMAT_UINT8, 0)?.let { batteryLevels.tryEmit(it) } }.enqueue()
        }
    }

    override fun onServicesInvalidated() {
        tx = null; rx = null; battery = null
        synchronized(assembler) { assembler.reset() }
    }

    private fun onData(value: ByteArray) {
        val events = synchronized(assembler) { assembler.feed(Channel.FIRST, value) }
        for (ev in events) {
            if (ev !is Incoming.Packet) continue
            if (Light.isModePush(ev.header)) {
                modePushes.tryEmit(ev.header.result)
                continue
            }
            incoming.trySend(ev)
        }
    }

    suspend fun send(data: ByteArray) {
        val c = tx ?: throw IllegalStateException("not connected")
        writeCharacteristic(c, data, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE).split().suspend()
    }

    override fun log(priority: Int, message: String) {
        if (priority >= Log.INFO) Log.println(priority, TAG, message)
    }

    companion object {
        const val TAG = "Freewheel/Light"
        val BATTERY_SERVICE: UUID = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
        val BATTERY_LEVEL: UUID = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")
    }
}

/** High-level operations on one iGPSPORT bike light (service 106). One request at a time. */
class LightDevice(private val context: Context) {
    private val ble = LightBleManager(context)
    private val lock = Mutex()

    val state: Flow<ConnectionState> = ble.stateAsFlow()
    /** Mode changes reported by the light, also when its button is pressed. */
    val modeChanges: Flow<Int> = ble.modePushes
    /** Battery level in percent from the standard battery service. */
    val batteryLevel: Flow<Int> = ble.batteryLevels

    suspend fun connect(device: BluetoothDevice) {
        ble.connect(device).retry(2, 300).useAutoConnect(false).timeout(15_000).suspend()
    }

    suspend fun disconnect() {
        if (ble.isConnected) ble.disconnect().suspend()
    }

    fun close() = ble.close()

    suspend fun modes(): List<LightMode> = Light.parseModes(get(Light.SUB_MODES))

    suspend fun mode(): Int = Light.parseMode(get(Light.SUB_MODE))

    suspend fun smartConfigs(): List<SmartConfig> = Light.parseSmartConfigs(get(Light.SUB_SMART_CONFIG))

    suspend fun setMode(mode: Int) = set(Light.SUB_MODE, Light.setModeRequest(mode))

    suspend fun setSmartConfig(c: SmartConfig) = set(Light.SUB_SMART_CONFIG, Light.setSmartConfigRequest(c))

    private suspend fun get(sub: Int): ByteArray = lock.withLock {
        drain()
        ble.send(Light.getRequest(sub))
        withTimeout(TIMEOUT_MS) {
            while (true) {
                val p = ble.incoming.receive()
                if (Light.isAnswer(p.header, sub)) return@withTimeout p.payload
                logIgnored(p)
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }
    }

    private suspend fun set(sub: Int, request: ByteArray) = lock.withLock {
        drain()
        ble.send(request)
        val result = withTimeout(TIMEOUT_MS) {
            while (true) {
                val p = ble.incoming.receive()
                if (Light.isSetResult(p.header, sub)) return@withTimeout p.header.result
                logIgnored(p)
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }
        if (result != 0) throw DeviceException(context.getString(R.string.err_light_rejected, result))
    }

    private fun drain() {
        while (true) logIgnored(ble.incoming.tryReceive().getOrNull() ?: return)
    }

    private fun logIgnored(p: Incoming.Packet) {
        Log.d(LightBleManager.TAG, "ignored kind=${p.header.kind} svc=${p.header.service} sub=${p.header.sub} op=${p.header.op}")
    }

    companion object {
        private const val TIMEOUT_MS = 5_000L
    }
}
