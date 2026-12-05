package org.freewheel.data

import android.content.Context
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

    // --- Strava ---------------------------------------------------------------
    var stravaClientId: String
        get() = p.getString("strava_client_id", null) ?: BuildConfig.STRAVA_CLIENT_ID
        set(v) = p.edit { putString("strava_client_id", v.trim()) }

    var stravaClientSecret: String
        get() = p.getString("strava_client_secret", null) ?: BuildConfig.STRAVA_CLIENT_SECRET
        set(v) = p.edit { putString("strava_client_secret", v.trim()) }

    var stravaAccessToken: String?
        get() = p.getString("strava_access", null)
        set(v) = p.edit { putString("strava_access", v) }

    var stravaRefreshToken: String?
        get() = p.getString("strava_refresh", null)
        set(v) = p.edit { putString("strava_refresh", v) }

    var stravaExpiresAt: Long
        get() = p.getLong("strava_expires", 0)
        set(v) = p.edit { putLong("strava_expires", v) }

    var stravaAthleteId: Long
        get() = p.getLong("strava_athlete", 0)
        set(v) = p.edit { putLong("strava_athlete", v) }

    var stravaAthleteName: String?
        get() = p.getString("strava_athlete_name", null)
        set(v) = p.edit { putString("strava_athlete_name", v) }

    fun clearStrava() = p.edit {
        remove("strava_access"); remove("strava_refresh"); remove("strava_expires")
        remove("strava_athlete"); remove("strava_athlete_name")
    }
}
