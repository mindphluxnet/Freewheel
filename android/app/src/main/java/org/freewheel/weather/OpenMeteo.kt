package org.freewheel.weather

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.freewheel.protocol.WeatherCodes
import org.freewheel.protocol.WeatherDay
import org.freewheel.protocol.WeatherHour
import org.freewheel.protocol.WeatherNow
import org.freewheel.protocol.WeatherReport
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

/** Forecast from open-meteo.com: free, no account or API key. */
class OpenMeteo(private val http: OkHttpClient = OkHttpClient()) {

    suspend fun fetch(lat: Double, lon: Double): WeatherReport = withContext(Dispatchers.IO) {
        val url = String.format(
            Locale.ROOT,
            "https://api.open-meteo.com/v1/forecast?latitude=%.2f&longitude=%.2f" +
                "&current=temperature_2m,relative_humidity_2m,weather_code,wind_speed_10m,wind_direction_10m" +
                "&hourly=temperature_2m,weather_code,precipitation_probability,wind_speed_10m,wind_direction_10m" +
                "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max" +
                "&forecast_days=7&timezone=auto&timeformat=unixtime&wind_speed_unit=kmh",
            lat, lon,
        )
        http.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) throw IOException("Open-Meteo: HTTP ${r.code}")
            parse(JSONObject(r.body.string()), System.currentTimeMillis() / 1000)
        }
    }

    companion object {
        private val TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneOffset.UTC)
        private val DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC)

        /**
         * Converts an Open-Meteo response (timeformat=unixtime) into the device's format,
         * with up to 7 days and 24 hours; [WeatherReport.limit] trims it to the device's request.
         */
        fun parse(json: JSONObject, nowUnix: Long): WeatherReport {
            val offset = json.optLong("utc_offset_seconds", 0)
            val cur = json.getJSONObject("current")
            val daily = json.getJSONObject("daily")
            val hourly = json.getJSONObject("hourly")

            val dayTimes = daily.getJSONArray("time")
            val days = (0 until minOf(7, dayTimes.length())).map { i ->
                WeatherDay(
                    code = WeatherCodes.fromWmo(daily.getJSONArray("weather_code").optInt(i, -1)),
                    max = daily.getJSONArray("temperature_2m_max").int(i),
                    min = daily.getJSONArray("temperature_2m_min").int(i),
                    rainProb = daily.getJSONArray("precipitation_probability_max").int(i),
                    // daily times are local midnight; format them as local dates
                    date = DATE.format(Instant.ofEpochSecond(dayTimes.getLong(i) + offset)),
                )
            }

            val hourTimes = hourly.getJSONArray("time")
            val hours = (0 until hourTimes.length())
                .filter { hourTimes.getLong(it) > nowUnix }
                .take(24)
                .map { i ->
                    WeatherHour(
                        code = WeatherCodes.fromWmo(hourly.getJSONArray("weather_code").optInt(i, -1)),
                        temp = hourly.getJSONArray("temperature_2m").int(i),
                        rainProb = hourly.getJSONArray("precipitation_probability").int(i),
                        time = TIME.format(Instant.ofEpochSecond(hourTimes.getLong(i))),
                        windDeg = hourly.getJSONArray("wind_direction_10m").int(i),
                        windSpeed = hourly.getJSONArray("wind_speed_10m").int(i),
                    )
                }

            val now = WeatherNow(
                temp = cur.optDouble("temperature_2m", 0.0).roundToInt(),
                code = WeatherCodes.fromWmo(cur.optInt("weather_code", -1)),
                dayMax = days.firstOrNull()?.max ?: 0,
                dayMin = days.firstOrNull()?.min ?: 0,
                time = TIME.format(Instant.ofEpochSecond(cur.optLong("time", nowUnix))),
                windDeg = cur.optDouble("wind_direction_10m", 0.0).roundToInt(),
                windSpeed = cur.optDouble("wind_speed_10m", 0.0).roundToInt(),
                humidity = cur.optDouble("relative_humidity_2m").takeIf { !it.isNaN() }?.roundToInt(),
            )
            return WeatherReport(now, days, hours)
        }

        private fun JSONArray.int(i: Int): Int = optDouble(i, 0.0).let { if (it.isNaN()) 0 else it.roundToInt() }
    }
}
