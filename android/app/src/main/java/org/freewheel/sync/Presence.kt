package org.freewheel.sync

import android.bluetooth.le.ScanFilter
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothLeDeviceFilter
import android.companion.CompanionDeviceManager
import android.companion.CompanionDeviceService
import android.companion.DevicePresenceEvent
import android.companion.ObservingDevicePresenceRequest
import android.content.Context
import android.content.IntentSender
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import java.util.regex.Pattern

/**
 * Companion device association: Android wakes the app (via [PresenceService])
 * when the paired bike computer shows up nearby, without the app scanning itself.
 */
object Presence {
    private const val TAG = "Freewheel"

    private fun cdm(ctx: Context) = ctx.getSystemService(CompanionDeviceManager::class.java)

    fun association(ctx: Context): AssociationInfo? = cdm(ctx).myAssociations.firstOrNull()

    fun isEnabled(ctx: Context) = association(ctx) != null

    /** Starts the system pairing dialog; [onPending] must launch the IntentSender. */
    fun associate(
        ctx: Context,
        knownAddress: String?,
        onPending: (IntentSender) -> Unit,
        onCreated: (AssociationInfo) -> Unit,
        onFailure: (CharSequence?) -> Unit,
    ) {
        val filter = BluetoothLeDeviceFilter.Builder()
            .setNamePattern(Pattern.compile("^(BSC|iGS|BiNavi).*"))
            .apply { knownAddress?.let { setScanFilter(ScanFilter.Builder().setDeviceAddress(it).build()) } }
            .build()
        val request = AssociationRequest.Builder().addDeviceFilter(filter).setSingleDevice(true).build()
        cdm(ctx).associate(request, ctx.mainExecutor, object : CompanionDeviceManager.Callback() {
            override fun onAssociationPending(intentSender: IntentSender) = onPending(intentSender)
            override fun onAssociationCreated(associationInfo: AssociationInfo) {
                startObserving(ctx, associationInfo)
                onCreated(associationInfo)
            }

            override fun onFailure(error: CharSequence?) = onFailure(error)
        })
    }

    fun startObserving(ctx: Context, info: AssociationInfo) {
        if (Build.VERSION.SDK_INT >= 36) {
            cdm(ctx).startObservingDevicePresence(ObservingDevicePresenceRequest.Builder().setAssociationId(info.id).build())
        } else {
            @Suppress("DEPRECATION")
            info.deviceMacAddress?.let { cdm(ctx).startObservingDevicePresence(it.toString().uppercase()) }
        }
        Log.i(TAG, "observing presence of association ${info.id}")
    }

    fun disable(ctx: Context) {
        val info = association(ctx) ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= 36) {
                cdm(ctx).stopObservingDevicePresence(ObservingDevicePresenceRequest.Builder().setAssociationId(info.id).build())
            } else {
                @Suppress("DEPRECATION")
                info.deviceMacAddress?.let { cdm(ctx).stopObservingDevicePresence(it.toString().uppercase()) }
            }
        }
        cdm(ctx).disassociate(info.id)
    }
}

/** Bound by the system when the associated bike computer appears or disappears. */
class PresenceService : CompanionDeviceService() {
    @RequiresApi(36) // only called on Android 16+; older versions use onDeviceAppeared
    override fun onDevicePresenceEvent(event: DevicePresenceEvent) {
        Log.i("Freewheel", "presence event ${event.event}")
        if (event.event == DevicePresenceEvent.EVENT_BLE_APPEARED) SyncService.start(this)
    }

    @Deprecated("Android 13–15 path")
    override fun onDeviceAppeared(associationInfo: AssociationInfo) {
        Log.i("Freewheel", "device appeared")
        SyncService.start(this)
    }
}
