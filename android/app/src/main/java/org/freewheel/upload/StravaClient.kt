package org.freewheel.upload

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.Response
import org.freewheel.R
import org.freewheel.data.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

class StravaException(message: String) : IOException(message)

/**
 * Strava API v3 with the user's own API application (client id/secret).
 * OAuth via the mobile authorize page and a freewheel://localhost redirect.
 */
class StravaClient(private val context: Context, private val settings: Settings) : UploadTarget, RouteSource {
    private val http = OkHttpClient()

    override val id = "strava"
    override val label = "Strava"

    override fun isConfigured() = settings.stravaRefreshToken != null
    fun hasCredentials() = settings.stravaClientId.isNotBlank() && settings.stravaClientSecret.isNotBlank()

    fun authorizeUri(): Uri = Uri.parse("https://www.strava.com/oauth/mobile/authorize").buildUpon()
        .appendQueryParameter("client_id", settings.stravaClientId)
        .appendQueryParameter("redirect_uri", REDIRECT_URI)
        .appendQueryParameter("response_type", "code")
        .appendQueryParameter("approval_prompt", "auto")
        .appendQueryParameter("scope", "read,read_all,activity:write")
        .build()

    /** Completes OAuth with the code from the redirect. */
    suspend fun finishAuthorization(code: String) {
        val json = tokenRequest(FormBody.Builder().add("code", code).add("grant_type", "authorization_code"))
        json.optJSONObject("athlete")?.let {
            settings.stravaAthleteId = it.optLong("id")
            settings.stravaAthleteName = listOf(it.optString("firstname"), it.optString("lastname"))
                .filter { s -> s.isNotBlank() }.joinToString(" ")
        }
    }

    fun disconnect() = settings.clearStrava()

    private suspend fun tokenRequest(form: FormBody.Builder): JSONObject {
        val body = form.add("client_id", settings.stravaClientId)
            .add("client_secret", settings.stravaClientSecret).build()
        val json = call(Request.Builder().url("https://www.strava.com/oauth/token").post(body).build()) {
            JSONObject(it)
        }
        settings.stravaAccessToken = json.getString("access_token")
        settings.stravaRefreshToken = json.getString("refresh_token")
        settings.stravaExpiresAt = json.getLong("expires_at")
        return json
    }

    private suspend fun accessToken(): String {
        val refresh = settings.stravaRefreshToken ?: throw StravaException(context.getString(R.string.err_strava_not_connected))
        if (settings.stravaAccessToken == null || settings.stravaExpiresAt < System.currentTimeMillis() / 1000 + 300) {
            tokenRequest(FormBody.Builder().add("grant_type", "refresh_token").add("refresh_token", refresh))
        }
        return settings.stravaAccessToken!!
    }

    private suspend fun api(path: String): Request.Builder =
        Request.Builder().url("https://www.strava.com/api/v3$path")
            .header("Authorization", "Bearer ${accessToken()}")

    // --- uploads --------------------------------------------------------------
    override suspend fun upload(fit: File, externalId: String): UploadResult {
        val body: RequestBody = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("data_type", "fit")
            .addFormDataPart("external_id", externalId)
            .addFormDataPart("file", fit.name, fit.asRequestBody("application/octet-stream".toMediaType()))
            .build()
        var status = call(api("/uploads").post(body).build()) { JSONObject(it) }
        repeat(30) {
            interpret(status)?.let { return it }
            delay(2000)
            status = call(api("/uploads/${status.getLong("id")}").get().build()) { JSONObject(it) }
        }
        return UploadResult.Failure(context.getString(R.string.err_strava_timeout))
    }

    private fun interpret(s: JSONObject): UploadResult? {
        val error = s.optString("error").takeIf { it.isNotBlank() && it != "null" }
        val activityId = s.optLong("activity_id", 0L).takeIf { it != 0L }
        return when {
            activityId != null -> UploadResult.Success(activityId.toString())
            error != null && error.contains("duplicate", ignoreCase = true) ->
                UploadResult.Duplicate(Regex("activities/(\\d+)").find(error)?.groupValues?.get(1))
            error != null -> UploadResult.Failure(error)
            else -> null // still processing
        }
    }

    override fun activityUrl(remoteId: String) = "https://www.strava.com/activities/$remoteId"

    // --- routes ---------------------------------------------------------------
    override suspend fun listRoutes(): List<RemoteRoute> {
        val athlete = settings.stravaAthleteId
        val out = mutableListOf<RemoteRoute>()
        var page = 1
        while (true) {
            val arr = call(api("/athletes/$athlete/routes?page=$page&per_page=100").get().build()) { JSONArray(it) }
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out += RemoteRoute(
                    id = o.optString("id_str").ifEmpty { o.get("id").toString() },
                    name = o.optString("name"),
                    distanceM = o.optDouble("distance", 0.0),
                    ascentM = o.optDouble("elevation_gain", 0.0),
                )
            }
            if (arr.length() < 100) return out
            page++
        }
    }

    override suspend fun downloadGpx(route: RemoteRoute): ByteArray =
        callBytes(api("/routes/${route.id}/export_gpx").get().build())

    // --- http -----------------------------------------------------------------
    private suspend fun <T> call(req: Request, parse: (String) -> T): T =
        withContext(Dispatchers.IO) { http.newCall(req).execute().use { parse(checked(it).body.string()) } }

    private suspend fun callBytes(req: Request): ByteArray =
        withContext(Dispatchers.IO) { http.newCall(req).execute().use { checked(it).body.bytes() } }

    private fun checked(r: Response): Response {
        if (r.isSuccessful) return r
        val msg = runCatching { JSONObject(r.body.string()).optString("message") }.getOrNull()
        throw StravaException("Strava: HTTP ${r.code}${msg?.let { " – $it" } ?: ""}")
    }

    companion object {
        const val REDIRECT_URI = "freewheel://localhost/strava"
    }
}
