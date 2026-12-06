package org.freewheel.ble

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import no.nordicsemi.android.ble.ktx.state.ConnectionState
import no.nordicsemi.android.ble.ktx.stateAsFlow
import no.nordicsemi.android.ble.ktx.suspend
import org.freewheel.R
import org.freewheel.protocol.Channel
import org.freewheel.protocol.CyclingOp
import org.freewheel.protocol.DeviceActivity
import org.freewheel.protocol.DeviceRoute
import org.freewheel.protocol.Frame
import org.freewheel.protocol.Incoming
import org.freewheel.protocol.Messages
import org.freewheel.protocol.OP_ADD
import org.freewheel.protocol.RouteOp
import org.freewheel.protocol.Svc
import org.freewheel.protocol.WeatherReport
import org.freewheel.protocol.WeatherRequest
import kotlin.random.Random

class DeviceException(message: String) : Exception(message)

/** High-level operations on an iGPSPORT bike computer. One operation at a time. */
class IgpDevice(private val context: Context) {
    private val ble = IgpBleManager(context)
    private val lock = Mutex()

    val state: Flow<ConnectionState> = ble.stateAsFlow()
    val isReady: Boolean get() = ble.isReady
    val cyclingStatus: Flow<Int> = ble.cyclingStatus
    val weatherRequests: Flow<WeatherRequest> = ble.weatherRequests

    /** Sends a weather report; the device does not need to be asked first. */
    suspend fun sendWeather(w: WeatherReport) = lock.withLock {
        ble.send(Channel.FOURTH, Messages.weather(w))
    }

    suspend fun connect(device: BluetoothDevice) {
        ble.connect(device).retry(3, 200).useAutoConnect(false).timeout(20_000).suspend()
    }

    suspend fun disconnect() {
        if (ble.isConnected) ble.disconnect().suspend()
    }

    fun close() = ble.close()

    suspend fun listActivities(): List<DeviceActivity> = lock.withLock {
        drain()
        ble.send(Channel.THIRD, Messages.activityListRequest())
        Messages.parseActivityList(awaitPacket(Svc.CYCLING_DATA, CyclingOp.LIST_SEND).payload)
    }

    /** Downloads one activity as FIT bytes. Times out if the stream stalls for 30 s. */
    suspend fun downloadActivity(a: DeviceActivity, onProgress: (Int, Int) -> Unit = { _, _ -> }): ByteArray =
        lock.withLock {
            drain()
            ble.send(Channel.THIRD, Messages.activityFileRequest(a.fitTimestamp))
            while (true) {
                when (val ev = withTimeout(30_000) { ble.incoming.receive() }) {
                    is Incoming.DownloadProgress -> onProgress(ev.received, ev.total)
                    is Incoming.FileDownloaded -> return@withLock ev.data
                    is Incoming.Packet -> logIgnored(ev)
                }
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }

    suspend fun listRoutes(): List<DeviceRoute> = lock.withLock { listRoutesLocked() }

    private suspend fun listRoutesLocked(): List<DeviceRoute> {
        drain()
        ble.send(Channel.FOURTH, Messages.routeCountRequest())
        val (total, page) = Messages.parseRouteCount(awaitPacket(Svc.ROUTE_PLAN, RouteOp.LIST_NUM_GET).payload)
        val routes = mutableListOf<DeviceRoute>()
        var start = 0
        while (start < total) {
            val end = minOf(total, start + page) - 1
            ble.send(Channel.FOURTH, Messages.routeListRequest(start, end))
            routes += Messages.parseRouteList(awaitPacket(Svc.ROUTE_PLAN, RouteOp.LIST_SEND).payload)
            start = end + 1
        }
        return routes
    }

    /** Uploads a CNX route; throws [DeviceException] if the device rejects it. */
    suspend fun uploadRoute(
        name: String, cnx: ByteArray, distanceM: Double, ascentM: Double,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
    ) = lock.withLock {
        drain()
        val fileId = Random.nextInt(1, Int.MAX_VALUE)
        ble.send(Channel.FOURTH, Messages.routeUpload(name, cnx, fileId, distanceM, ascentM), onProgress)
        val result = awaitResult(Svc.FILE_OPERATION, OP_ADD, 60_000)
        if (result != 0) throw DeviceException(context.getString(R.string.err_route_rejected, result))
    }

    suspend fun deleteRoute(r: DeviceRoute) = lock.withLock {
        drain()
        ble.send(Channel.FOURTH, Messages.routeDeleteRequest(r))
        val result = awaitResult(Svc.ROUTE_PLAN, RouteOp.FILE_DEL, 15_000)
        if (result != 0) throw DeviceException(context.getString(R.string.err_delete_failed, result))
    }

    private fun drain() {
        while (true) {
            val ev = ble.incoming.tryReceive().getOrNull() ?: return
            if (ev is Incoming.Packet) logIgnored(ev)
        }
    }

    private suspend fun awaitPacket(service: Int, op: Int, timeoutMs: Long = 15_000): Incoming.Packet =
        withTimeout(timeoutMs) {
            while (true) {
                val ev = ble.incoming.receive()
                if (ev is Incoming.Packet && ev.header.kind == Frame.KIND_DATA &&
                    ev.header.service == service && ev.header.op == op
                ) return@withTimeout ev
                if (ev is Incoming.Packet) logIgnored(ev)
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }

    private suspend fun awaitResult(service: Int, op: Int, timeoutMs: Long): Int = withTimeout(timeoutMs) {
        while (true) {
            val ev = ble.incoming.receive()
            if (ev is Incoming.Packet && ev.header.kind == Frame.KIND_RESULT &&
                ev.header.service == service && ev.header.op == op
            ) return@withTimeout ev.header.result
            if (ev is Incoming.Packet) logIgnored(ev)
        }
        @Suppress("UNREACHABLE_CODE")
        error("unreachable")
    }

    private fun logIgnored(p: Incoming.Packet) {
        Log.d(IgpBleManager.TAG, "ignored ${p.channel} kind=${p.header.kind} svc=${p.header.service} sub=${p.header.sub} op=${p.header.op}")
    }
}
