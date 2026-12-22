package org.freewheel.sync

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.net.toUri
import org.freewheel.R
import org.freewheel.data.Ride
import org.freewheel.data.UploadState
import org.freewheel.ui.MainActivity
import org.freewheel.upload.UploadTarget
import java.text.DateFormat
import java.util.Date
import java.util.Locale

class Notifier(private val ctx: Context) {
    private val nm = ctx.getSystemService(NotificationManager::class.java)

    init {
        nm.createNotificationChannel(
            NotificationChannel(CH_SERVICE, ctx.getString(R.string.ch_service), NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_UPLOADS, ctx.getString(R.string.ch_uploads), NotificationManager.IMPORTANCE_DEFAULT)
        )
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
    )

    fun service(text: String): Notification = Notification.Builder(ctx, CH_SERVICE)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle(ctx.getString(R.string.app_name))
        .setContentText(text)
        .setContentIntent(openApp())
        .setOngoing(true)
        .build()

    fun updateService(text: String) {
        if (allowed()) nm.notify(ID_SERVICE, service(text))
    }

    fun uploadResult(target: UploadTarget, ride: Ride, state: UploadState) {
        if (!allowed() || state.status == UploadState.Status.DUPLICATE) return
        val date = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(ride.unixStart * 1000))
        val dist = ride.distanceM?.let { String.format(Locale.getDefault(), " · %.1f km", it / 1000) } ?: ""
        val (title, intent) = when (state.status) {
            UploadState.Status.DONE -> {
                val url = state.remoteId?.let { target.activityUrl(it) }
                val i = url?.let {
                    PendingIntent.getActivity(ctx, ride.fitTimestamp.toInt(), Intent(Intent.ACTION_VIEW, it.toUri()), PendingIntent.FLAG_IMMUTABLE)
                } ?: openApp()
                ctx.getString(R.string.notif_uploaded, target.label) to i
            }
            else -> ctx.getString(R.string.notif_upload_failed, target.label) to openApp()
        }
        nm.notify(
            ride.fitTimestamp.toInt(),
            Notification.Builder(ctx, CH_UPLOADS)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setContentText("$date$dist" + (state.message?.let { " – $it" } ?: ""))
                .setContentIntent(intent)
                .setAutoCancel(true)
                .build(),
        )
    }

    /** A route came in from the computer while the phone may be locked. */
    fun routeReceived(name: String) {
        if (!allowed()) return
        nm.notify(
            ID_ROUTE,
            Notification.Builder(ctx, CH_UPLOADS)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(ctx.getString(R.string.notif_route_received))
                .setContentText(name)
                .setContentIntent(openApp())
                .setAutoCancel(true)
                .build(),
        )
    }

    fun cancelRouteReceived() = nm.cancel(ID_ROUTE)

    private fun allowed() =
        ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    companion object {
        const val ID_SERVICE = 1
        private const val ID_ROUTE = 2
        private const val CH_SERVICE = "service"
        private const val CH_UPLOADS = "uploads"
    }
}
