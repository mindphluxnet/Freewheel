package org.freewheel.weather

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.CancellationSignal
import android.util.Log
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.freewheel.data.Settings
import kotlin.coroutines.resume

/**
 * Approximate location for the weather forecast. Uses a fresh fix when allowed
 * (always in the foreground, in the background only with "allow all the time"),
 * otherwise the last location the app saw.
 */
class Locator(private val context: Context, private val settings: Settings) {
    private val lm = context.getSystemService(LocationManager::class.java)

    fun hasPermission() = granted(Manifest.permission.ACCESS_COARSE_LOCATION)
    fun hasBackgroundPermission() = granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION)

    private fun granted(p: String) = context.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    suspend fun locate(): Pair<Double, Double>? {
        fresh()?.let { loc ->
            settings.lastLocation = Triple(loc.latitude, loc.longitude, System.currentTimeMillis())
            return loc.latitude to loc.longitude
        }
        return settings.lastLocation?.let { it.first to it.second }
    }

    private suspend fun fresh(): Location? {
        if (!hasPermission()) return null
        return try {
            val provider = listOf(LocationManager.FUSED_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
                .firstOrNull { lm.hasProvider(it) && lm.isProviderEnabled(it) } ?: return null
            current(provider) ?: lastKnown()
        } catch (e: SecurityException) {
            // e.g. in the background without "allow all the time"
            Log.i("Freewheel", "location not available: ${e.message}")
            null
        }
    }

    @Suppress("MissingPermission")
    private suspend fun current(provider: String): Location? = withTimeoutOrNull(15_000) {
        suspendCancellableCoroutine { cont ->
            val cancel = CancellationSignal()
            cont.invokeOnCancellation { cancel.cancel() }
            lm.getCurrentLocation(provider, cancel, context.mainExecutor) { cont.resume(it) }
        }
    }

    @Suppress("MissingPermission")
    private fun lastKnown(): Location? = lm.getProviders(true)
        .mapNotNull { lm.getLastKnownLocation(it) }
        .maxByOrNull { it.time }
}
