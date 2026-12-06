package org.freewheel.protocol

import org.freewheel.weather.OpenMeteo
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class WeatherTest {
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    /** Weather packet sent by the vendor app (captured in Gadgetbridge's IGPSportWeather). */
    @Test
    fun reproducesVendorPacket() {
        val expected = "010302ff02ffff00fe3601ffffffffffffffff04080310021802221508ac021012180b20002a0a323032342d30382d3330221508ac021015180a20002a0a323032342d30382d3331221408651019180c20002a0a323032342d30392d30312a20081310651812200b2a10323032342d30382d33302030333a34373201303a0132322108651011180d2210323032342d30382d33302030353a30302a0331353832023133322108651012180d2210323032342d30382d33302030363a30302a033136373202313332210865101018112210323032342d30382d33302030373a30302a0331373932023133322208ac02100f18332210323032342d30382d33302030383a30302a03323031320231333a0308e807"
        val w = WeatherReport(
            now = WeatherNow(19, 101, 18, 11, "2024-08-30 03:47", 0, 2),
            days = listOf(
                WeatherDay(300, 18, 11, 0, "2024-08-30"),
                WeatherDay(300, 21, 10, 0, "2024-08-31"),
                WeatherDay(101, 25, 12, 0, "2024-09-01"),
            ),
            hours = listOf(
                WeatherHour(101, 17, 13, "2024-08-30 05:00", 158, 13),
                WeatherHour(101, 18, 13, "2024-08-30 06:00", 167, 13),
                WeatherHour(101, 16, 17, "2024-08-30 07:00", 179, 13),
                WeatherHour(300, 15, 51, "2024-08-30 08:00", 201, 13),
            ),
            pressureHpa = 1000,
        )
        assertEquals(expected, hex(Messages.weather(w)))
    }

    @Test
    fun negativeTemperatures() {
        val w = WeatherReport(WeatherNow(-3, 400, 0, -5, "t", 0, 0), emptyList(), emptyList())
        val hex = hex(Messages.weather(w))
        // current temperature is uint32: -3 as 32-bit two's complement (5-byte varint)
        assertEquals(true, hex.contains("2a1f08fdffffff0f1090"))
        // day minimum is int32: -5 as 10-byte varint
        assertEquals(true, hex.contains("20fbffffffffffffffff01"))
    }

    @Test
    fun parsesOpenMeteo() {
        // 2026-12-05 12:30 UTC, Europe/Berlin (+1 h)
        val now = 1796473800L
        val json = JSONObject(
            """
            {"utc_offset_seconds":3600,
             "current":{"time":1796473800,"temperature_2m":-1.6,"relative_humidity_2m":86.4,"weather_code":71,"wind_speed_10m":12.4,"wind_direction_10m":250},
             "hourly":{"time":[1796468400,1796472000,1796475600,1796479200,1796482800,1796486400],
                       "temperature_2m":[-2,-1.6,-1.2,-0.4,0.1,0.3],
                       "weather_code":[3,71,73,3,2,0],
                       "precipitation_probability":[10,40,60,null,5,0],
                       "wind_speed_10m":[10,12.4,14,13,11,9],
                       "wind_direction_10m":[240,250,255,260,265,270]},
             "daily":{"time":[1796425200,1796511600,1796598000],
                      "weather_code":[73,3,61],
                      "temperature_2m_max":[1.4,3.6,6.2],
                      "temperature_2m_min":[-4.6,-2.1,0.8],
                      "precipitation_probability_max":[70,10,80]}}
            """.trimIndent()
        )
        val w = OpenMeteo.parse(json, now)
        assertEquals(WeatherNow(-2, 400, 1, -5, "2026-12-05 12:30", 250, 12, humidity = 86), w.now)
        assertEquals(1000, w.pressureHpa)
        assertEquals(listOf("2026-12-05", "2026-12-06", "2026-12-07"), w.days.map { it.date })
        assertEquals(WeatherDay(401, 1, -5, 70, "2026-12-05"), w.days[0])
        // next four full hours after "now", in UTC
        assertEquals(listOf("2026-12-05 13:00", "2026-12-05 14:00", "2026-12-05 15:00", "2026-12-05 16:00"), w.hours.map { it.time })
        assertEquals(WeatherHour(104, 0, 0, "2026-12-05 14:00", 260, 13), w.hours[1])
        assertEquals(listOf(401, 104, 103, 100), w.hours.map { it.code })
    }

    @Test
    fun defaultReportCarriesPressureAndHumidity() {
        val w = WeatherReport(WeatherNow(5, 100, 6, 1, "t", 0, 0, humidity = 80), emptyList(), emptyList())
        val hex = hex(Messages.weather(w))
        assertEquals(true, hex.endsWith("3a0308e807")) // field 7 {1: 1000}
        assertEquals(true, hex.contains("4850")) // current field 9 = 80
    }

    @Test
    fun parsesWeatherRequestAndLimits() {
        val raw = ByteArray(20) { 0xFF.toByte() }.also { it[0] = 3; it[1] = 3; it[2] = 2; it[8] = 5; it[9] = 0; it[10] = 12; it[11] = 0 }
        assertEquals(WeatherRequest(5, 12), WeatherRequest.parse(raw))
        assertEquals(WeatherRequest(null, null), WeatherRequest.parse(ByteArray(20) { 0xFF.toByte() }))

        val hours = (0 until 24).map { WeatherHour(100, it, 0, "h$it", 0, 0) }
        val days = (0 until 7).map { WeatherDay(100, it, 0, 0, "d$it") }
        val w = WeatherReport(WeatherNow(0, 100, 0, 0, "t", 0, 0), days, hours)
        assertEquals(3 to 4, w.limit(null).let { it.days.size to it.hours.size })
        assertEquals(5 to 12, w.limit(WeatherRequest(5, 12)).let { it.days.size to it.hours.size })
    }
}
