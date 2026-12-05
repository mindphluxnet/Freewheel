package org.freewheel.sync

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import no.nordicsemi.android.ble.ktx.state.ConnectionState
import org.freewheel.FreewheelApp

/**
 * Foreground service started when the bike computer appears: syncs new rides,
 * then stays connected (time sync, ride-end detection) until the device goes away.
 */
class SyncService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val engine get() = (application as FreewheelApp).engine
    private lateinit var notifier: Notifier

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notifier = Notifier(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(
            Notifier.ID_SERVICE, notifier.service("Verbinde mit dem Radcomputer …"),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
        )
        if (running) return START_NOT_STICKY
        running = true
        scope.launch {
            Log.i(TAG, "background session started")
            if (!engine.backgroundSync()) {
                Log.i(TAG, "background sync failed, stopping")
                stopSelf()
                return@launch
            }
            notifier.updateService("Verbunden mit ${engine.settings.deviceName ?: "Radcomputer"}")
            engine.connectionState.first { it is ConnectionState.Disconnected }
            Log.i(TAG, "device disconnected, stopping")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "Freewheel"

        @Volatile
        var running = false
            private set

        fun start(ctx: Context) {
            if (running) return
            ctx.startForegroundService(Intent(ctx, SyncService::class.java))
        }
    }
}
