package org.freewheel.protocol

/**
 * Weather as the device expects it (BACK service, sub 2). Field types follow the vendor
 * schema: codes, rain probability, humidity and air pressure are uint32, as is the current
 * temperature; day and hour temperatures are int32. Condition codes are
 * QWeather icon codes; times are "yyyy-MM-dd HH:mm" in UTC, dates "yyyy-MM-dd".
 */
data class WeatherNow(
    val temp: Int,
    val code: Int,
    val dayMax: Int,
    val dayMin: Int,
    val time: String,
    val windDeg: Int,
    val windSpeed: Int,
    val humidity: Int? = null,
)

data class WeatherDay(val code: Int, val max: Int, val min: Int, val rainProb: Int, val date: String)

data class WeatherHour(
    val code: Int,
    val temp: Int,
    val rainProb: Int,
    val time: String,
    val windDeg: Int,
    val windSpeed: Int,
)

/**
 * [days]: today and the following days; [hours]: the next hours.
 * The vendor app always sends an air pressure of 1000 hPa, so that is the default.
 */
data class WeatherReport(
    val now: WeatherNow,
    val days: List<WeatherDay>,
    val hours: List<WeatherHour>,
    val pressureHpa: Int? = DEFAULT_PRESSURE,
) {
    /** Trims the forecast to what the device asked for (by default 3 days and 4 hours, like the vendor app). */
    fun limit(request: WeatherRequest?): WeatherReport =
        copy(days = days.take(request?.days ?: 3), hours = hours.take(request?.hours ?: 4))

    companion object {
        const val DEFAULT_PRESSURE = 1000
    }
}

/** The device's weather request: wanted number of days and hours (null = not given). */
data class WeatherRequest(val days: Int?, val hours: Int?) {
    companion object {
        /** Header bytes 8–9 and 10–11 (little endian, 0xFFFF = not given). */
        fun parse(raw: ByteArray): WeatherRequest {
            fun u16(i: Int): Int? = if (raw.size < i + 2) null
            else ((raw[i].toInt() and 0xFF) or ((raw[i + 1].toInt() and 0xFF) shl 8)).takeIf { it != 0xFFFF }
            return WeatherRequest(u16(8)?.coerceIn(1, 30), u16(10)?.coerceIn(1, 168))
        }
    }
}

object WeatherCodes {
    const val UNKNOWN = 999

    /** WMO weather interpretation code (as used by Open-Meteo) → QWeather icon code. */
    fun fromWmo(wmo: Int): Int = when (wmo) {
        0 -> 100 // clear
        1 -> 102 // mainly clear → few clouds
        2 -> 103 // partly cloudy
        3 -> 104 // overcast
        45, 48 -> 501 // fog
        51, 53, 55 -> 309 // drizzle
        56, 57, 66, 67 -> 313 // freezing drizzle / rain
        61 -> 305 // light rain
        63 -> 306 // moderate rain
        65 -> 307 // heavy rain
        71 -> 400 // light snow
        73 -> 401 // moderate snow
        75 -> 402 // heavy snow
        77 -> 499 // snow grains
        80, 81 -> 300 // rain showers
        82 -> 301 // heavy showers
        85, 86 -> 407 // snow showers
        95 -> 302 // thunderstorm
        96, 99 -> 304 // thunderstorm with hail
        else -> UNKNOWN
    }
}

internal fun PbWriter.weather(w: WeatherReport) {
    for (d in w.days) message(4) {
        int(1, d.code); int(2, d.max); int(3, d.min); int(4, d.rainProb); string(5, d.date)
    }
    message(5) {
        // the current temperature is uint32 in the vendor schema (unlike the int32 day/hour
        // temperatures); a 10-byte int32 varint for a negative value makes the device reject the packet
        uint32(1, w.now.temp); int(2, w.now.code); int(3, w.now.dayMax); int(4, w.now.dayMin)
        string(5, w.now.time); string(6, w.now.windDeg.toString()); string(7, w.now.windSpeed.toString())
        w.now.humidity?.let { int(9, it) }
    }
    for (h in w.hours) message(6) {
        int(1, h.code); int(2, h.temp); int(3, h.rainProb); string(4, h.time)
        string(5, h.windDeg.toString()); string(6, h.windSpeed.toString())
    }
    w.pressureHpa?.let { p -> message(7) { int(1, p) } }
}
