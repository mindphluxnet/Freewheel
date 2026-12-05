package org.freewheel.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import org.freewheel.R
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/** Finds iGPSPORT bike computers by their advertised name. */
class DeviceScanner(private val context: Context) {

    @SuppressLint("MissingPermission")
    suspend fun find(preferredAddress: String?, timeoutMs: Long = 15_000): BluetoothDevice? {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
            ?: throw DeviceException(context.getString(R.string.err_no_bluetooth))
        if (!adapter.isEnabled) throw DeviceException(context.getString(R.string.err_bt_off))
        val scanner = adapter.bluetoothLeScanner ?: throw DeviceException(context.getString(R.string.err_no_scanner))

        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val cb = object : ScanCallback() {
                    override fun onScanResult(callbackType: Int, result: ScanResult) {
                        val name = result.scanRecord?.deviceName ?: result.device.name ?: return
                        // once a device is known, never pick up someone else's computer (group rides)
                        val matches = if (preferredAddress != null) {
                            result.device.address == preferredAddress
                        } else NAME.matches(name)
                        if (matches && cont.isActive) {
                            scanner.stopScan(this)
                            cont.resume(result.device)
                        }
                    }

                    override fun onScanFailed(errorCode: Int) {
                        if (cont.isActive) cont.resume(null)
                    }
                }
                val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
                scanner.startScan(null, settings, cb)
                cont.invokeOnCancellation { runCatching { scanner.stopScan(cb) } }
            }
        }
    }

    companion object {
        /** Known iGPSPORT model names (BSC100/200/300/300T/500, iGS630/800, BiNavi). */
        val NAME = Regex("^(BSC|iGS|BiNavi).*", RegexOption.IGNORE_CASE)
    }
}
