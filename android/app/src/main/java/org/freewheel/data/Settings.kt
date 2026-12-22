package org.freewheel.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import org.freewheel.BuildConfig

/** App settings and tokens, stored in app-private SharedPreferences. */
class Settings(context: Context) {
    private val p = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var deviceAddress: String?
        get() = p.getString("device_address", null)
        set(v) = p.edit { putString("device_address", v) }

    var deviceName: String?
        get() = p.getString("device_name", null)
        set(v) = p.edit { putString("device_name", v) }

    /** Activities recorded before this time (unix s) are not downloaded automatically. */
    var autoImportAfter: Long
        get() = p.getLong("auto_import_after", 0L)
        set(v) = p.edit { putLong("auto_import_after", v) }

    var autoUpload: Boolean
        get() = p.getBoolean("auto_upload", true)
        set(v) = p.edit { putBoolean("auto_upload", v) }

    // --- weather --------------------------------------------------------------
    var weatherEnabled: Boolean
        get() = p.getBoolean("weather_enabled", false)
        set(v) = p.edit { putBoolean("weather_enabled", v) }

    /** Last known approximate location (lat, lon, unix ms), for when no fresh fix is available. */
    var lastLocation: Triple<Double, Double, Long>?
        get() = if (!p.contains("loc_lat")) null else Triple(
            p.getFloat("loc_lat", 0f).toDouble(), p.getFloat("loc_lon", 0f).toDouble(), p.getLong("loc_time", 0L),
        )
        set(v) = p.edit {
            if (v == null) { remove("loc_lat"); remove("loc_lon"); remove("loc_time") }
            else { putFloat("loc_lat", v.first.toFloat()); putFloat("loc_lon", v.second.toFloat()); putLong("loc_time", v.third) }
        }

    /** Bike lights added by the user, in the order they were added. */
    var lights: List<SavedLight>
        get() = p.getString("lights", "").orEmpty().lines().filter { it.isNotBlank() }.mapNotNull { line ->
            val (address, name) = line.split('|', limit = 2).takeIf { it.size == 2 } ?: return@mapNotNull null
            SavedLight(address, name)
        }
        set(v) = p.edit { putString("lights", v.joinToString("\n") { "${it.address}|${it.name}" }) }

    /** Secret path segment of the GPX receiver URL; kept so the browser bookmark stays valid. */
    val receiverToken: String
        get() = p.getString("receiver_token", null)
            ?: org.freewheel.transfer.GpxReceiver.newToken().also { t -> p.edit { putString("receiver_token", t) } }

    // --- upload services ------------------------------------------------------
    /** Strava, with the user's own API application. */
    val strava = ApiAccount(p, "strava", BuildConfig.STRAVA_CLIENT_ID, BuildConfig.STRAVA_CLIENT_SECRET)

    /** A self-hosted Rydr (github.com/mindphluxnet/Rydr), which speaks Strava's API. */
    val rydr = ApiAccount(p, "rydr")

    /** Address of the Rydr server, e.g. https://rydr.example.org (no trailing slash). */
    var rydrUrl: String
        get() = p.getString("rydr_url", "") ?: ""
        set(v) = p.edit { putString("rydr_url", v.trim().trimEnd('/')) }
}

data class SavedLight(val address: String, val name: String)

/**
 * OAuth client details and tokens of one Strava-compatible service, stored
 * under "<prefix>_…" (the Strava keys are those of earlier versions).
 */
class ApiAccount(
    private val p: SharedPreferences,
    private val prefix: String,
    private val defaultClientId: String = "",
    private val defaultClientSecret: String = "",
) {
    var clientId: String
        get() = p.getString("${prefix}_client_id", null) ?: defaultClientId
        set(v) = p.edit { putString("${prefix}_client_id", v.trim()) }

    var clientSecret: String
        get() = p.getString("${prefix}_client_secret", null) ?: defaultClientSecret
        set(v) = p.edit { putString("${prefix}_client_secret", v.trim()) }

    var accessToken: String?
        get() = p.getString("${prefix}_access", null)
        set(v) = p.edit { putString("${prefix}_access", v) }

    var refreshToken: String?
        get() = p.getString("${prefix}_refresh", null)
        set(v) = p.edit { putString("${prefix}_refresh", v) }

    var expiresAt: Long
        get() = p.getLong("${prefix}_expires", 0)
        set(v) = p.edit { putLong("${prefix}_expires", v) }

    var athleteId: Long
        get() = p.getLong("${prefix}_athlete", 0)
        set(v) = p.edit { putLong("${prefix}_athlete", v) }

    var athleteName: String?
        get() = p.getString("${prefix}_athlete_name", null)
        set(v) = p.edit { putString("${prefix}_athlete_name", v) }

    fun clear() = p.edit {
        remove("${prefix}_access"); remove("${prefix}_refresh"); remove("${prefix}_expires")
        remove("${prefix}_athlete"); remove("${prefix}_athlete_name")
    }
}
