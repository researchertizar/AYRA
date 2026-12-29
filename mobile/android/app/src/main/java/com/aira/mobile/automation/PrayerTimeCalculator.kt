package com.aira.mobile.automation

import java.net.HttpURLConnection
import java.net.URL
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tan

enum class PrayerConvention(
    val fajrAngleDeg: Double,
    val ishaAngleDeg: Double,
    val ishaFixedIntervalMin: Int = 0
) {
    KARACHI(18.0, 18.0),
    MWL(18.0, 17.0),
    ISNA(15.0, 15.0),
    EGYPTIAN(19.5, 17.5),
    UMM_AL_QURA(18.5, 0.0, ishaFixedIntervalMin = 90);

    companion object {
        fun fromName(name: String): PrayerConvention =
            entries.firstOrNull { it.name.equals(name.trim(), ignoreCase = true) } ?: KARACHI
    }
}

enum class AsrJuristic(val shadowMultiplier: Double) {
    SHAFII(1.0),
    HANAFI(2.0);

    companion object {
        fun fromName(name: String): AsrJuristic =
            if (name.trim().equals("HANAFI", ignoreCase = true)) HANAFI else SHAFII
    }
}

data class PrayerConfig(
    val latitude: Double = 10.8505,
    val longitude: Double = 76.2711,
    val locationLabel: String = "Kerala, IN",
    val convention: PrayerConvention = PrayerConvention.KARACHI,
    val asrJuristic: AsrJuristic = AsrJuristic.SHAFII,
    val dhuhrMarginMinutes: Int = 1,
    val mosqueOffsetsMin: Map<String, Int> = emptyMap()
)

data class DailyPrayerSchedule(
    val fajrMinOfDay: Int,
    val sunriseMinOfDay: Int,
    val dhuhrMinOfDay: Int,
    val asrMinOfDay: Int,
    val maghribMinOfDay: Int,
    val ishaMinOfDay: Int,
    val provenance: String = "Offline Solar Calculation"
) {
    fun minuteOfDayFor(name: String): Int? = when (name.lowercase(Locale.US).trim()) {
        "fajr" -> fajrMinOfDay
        "sunrise" -> sunriseMinOfDay
        "dhuhr", "zuhr" -> dhuhrMinOfDay
        "asr" -> asrMinOfDay
        "maghrib", "sunset" -> maghribMinOfDay
        "isha" -> ishaMinOfDay
        else -> null
    }

    fun formatHm(minOfDay: Int): String {
        val wrapped = ((minOfDay % 1440) + 1440) % 1440
        val h24 = wrapped / 60
        val m = wrapped % 60
        val ampm = if (h24 >= 12) "PM" else "AM"
        val h12 = when {
            h24 == 0 -> 12
            h24 > 12 -> h24 - 12
            else -> h24
        }
        return String.format(Locale.US, "%d:%02d %s", h12, m, ampm)
    }

    fun toSpokenSummary(cityLabel: String, targetPrayer: String = "all"): String {
        val p = targetPrayer.lowercase(Locale.US).trim()
        if (p != "all" && p.isNotEmpty()) {
            val min = minuteOfDayFor(p)
            if (min != null) {
                val nice = p.replaceFirstChar { it.titlecase(Locale.US) }
                return "$nice time for $cityLabel is ${formatHm(min)}."
            }
        }
        return "Prayer times for $cityLabel: Fajr ${formatHm(fajrMinOfDay)}, Sunrise ${formatHm(sunriseMinOfDay)}, Dhuhr ${formatHm(dhuhrMinOfDay)}, Asr ${formatHm(asrMinOfDay)}, Maghrib ${formatHm(maghribMinOfDay)}, Isha ${formatHm(ishaMinOfDay)}."
    }
}

/**
 * Pure-Kotlin Offline Astronomical Solar & Prayer-Time Engine (Spec §8.3).
 *
 * Uses NOAA / Meeus Julian Day solar declination & equation-of-time equations so dynamic
 * Azaan / sunrise / sunset automations work 100% offline forever without any network dependency,
 * while optionally supporting AlAdhan HTTPS verification when online.
 */
object PrayerTimeCalculator {

    fun computeForDate(
        year: Int,
        month1Based: Int,
        dayOfMonth: Int,
        config: PrayerConfig,
        timeZone: TimeZone = TimeZone.getDefault()
    ): DailyPrayerSchedule {
        val cal = Calendar.getInstance(timeZone).apply {
            set(Calendar.YEAR, year)
            set(Calendar.MONTH, month1Based - 1)
            set(Calendar.DAY_OF_MONTH, dayOfMonth)
            set(Calendar.HOUR_OF_DAY, 12)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val tzHours = timeZone.getOffset(cal.timeInMillis) / 3_600_000.0
        val jd = julianDay(year, month1Based, dayOfMonth) - config.longitude / (15.0 * 24.0)
        val (declDeg, eqtHours) = sunPosition(jd + 0.5) // local solar noon

        val transitHours = 12.0 + tzHours - (config.longitude / 15.0) - eqtHours

        val sunriseOffset = hourAngleForAltitude(-0.833, config.latitude, declDeg)
        val fajrOffset = hourAngleForAltitude(-config.convention.fajrAngleDeg, config.latitude, declDeg)
        val asrAltDeg = radToDeg(
            atan(
                1.0 / (config.asrJuristic.shadowMultiplier + tan(degToRad(abs(config.latitude - declDeg))))
            )
        )
        val asrOffset = hourAngleForAltitude(asrAltDeg, config.latitude, declDeg)

        val fajrH = transitHours - fajrOffset
        val sunriseH = transitHours - sunriseOffset
        val dhuhrH = transitHours + (config.dhuhrMarginMinutes / 60.0)
        val asrH = transitHours + asrOffset
        val maghribH = transitHours + sunriseOffset
        val ishaH = if (config.convention.ishaFixedIntervalMin > 0) {
            maghribH + (config.convention.ishaFixedIntervalMin / 60.0)
        } else {
            transitHours + hourAngleForAltitude(-config.convention.ishaAngleDeg, config.latitude, declDeg)
        }

        fun toMin(hours: Double, key: String): Int {
            val base = (hours * 60.0).roundToInt().coerceIn(0, 1439)
            val adj = config.mosqueOffsetsMin[key] ?: 0
            return (base + adj).coerceIn(0, 1439)
        }

        return DailyPrayerSchedule(
            fajrMinOfDay = toMin(fajrH, "fajr"),
            sunriseMinOfDay = toMin(sunriseH, "sunrise"),
            dhuhrMinOfDay = toMin(dhuhrH, "dhuhr"),
            asrMinOfDay = toMin(asrH, "asr"),
            maghribMinOfDay = toMin(maghribH, "maghrib"),
            ishaMinOfDay = toMin(ishaH, "isha")
        )
    }

    /**
     * Resolves the exact next future UTC epoch millisecond (`> nowMs + 5_000L`) for a dynamic
     * prayer or solar event + `offsetMinutes` (correctly handling negative offsets across midnight).
     */
    fun resolveNextOccurrenceMs(
        nowMs: Long,
        prayerOrSolarName: String,
        offsetMinutes: Int,
        config: PrayerConfig,
        timeZone: TimeZone = TimeZone.getDefault()
    ): Long {
        for (dayDelta in 0..2) {
            val dayCal = Calendar.getInstance(timeZone).apply {
                timeInMillis = nowMs
                add(Calendar.DAY_OF_YEAR, dayDelta)
            }
            val y = dayCal.get(Calendar.YEAR)
            val m = dayCal.get(Calendar.MONTH) + 1
            val d = dayCal.get(Calendar.DAY_OF_MONTH)
            val schedule = computeForDate(y, m, d, config, timeZone)
            val minOfDay = schedule.minuteOfDayFor(prayerOrSolarName) ?: schedule.fajrMinOfDay

            val eventCal = Calendar.getInstance(timeZone).apply {
                set(Calendar.YEAR, y)
                set(Calendar.MONTH, m - 1)
                set(Calendar.DAY_OF_MONTH, d)
                set(Calendar.HOUR_OF_DAY, minOfDay / 60)
                set(Calendar.MINUTE, minOfDay % 60)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
                add(Calendar.MINUTE, offsetMinutes)
            }
            if (eventCal.timeInMillis > nowMs + 5_000L) {
                return eventCal.timeInMillis
            }
        }
        return nowMs + 24L * 3600_000L
    }

    /**
     * Optional AlAdhan HTTPS verification fetch (used only when online & requested; zero mandatory network).
     */
    fun fetchAlAdhanHttpsOrNull(config: PrayerConfig, timestampSec: Long = System.currentTimeMillis() / 1000L): DailyPrayerSchedule? {
        val methodId = when (config.convention) {
            PrayerConvention.KARACHI -> 1
            PrayerConvention.ISNA -> 2
            PrayerConvention.MWL -> 3
            PrayerConvention.UMM_AL_QURA -> 4
            PrayerConvention.EGYPTIAN -> 5
        }
        val school = if (config.asrJuristic == AsrJuristic.HANAFI) 1 else 0
        val url = URL("https://api.aladhan.com/v1/timings/$timestampSec?latitude=${config.latitude}&longitude=${config.longitude}&method=$methodId&school=$school")
        if (!url.protocol.equals("https", ignoreCase = true)) return null
        return try {
            val conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 8_000
                readTimeout = 8_000
                setRequestProperty("User-Agent", "AYRA-Mobile/5.0")
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                conn.disconnect()
                return null
            }
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            conn.disconnect()
            fun extractHm(key: String): Int? {
                val m = Regex("\"$key\"\\s*:\\s*\"(\\d{2}):(\\d{2})").find(body) ?: return null
                return m.groupValues[1].toInt() * 60 + m.groupValues[2].toInt()
            }
            DailyPrayerSchedule(
                fajrMinOfDay = extractHm("Fajr") ?: return null,
                sunriseMinOfDay = extractHm("Sunrise") ?: return null,
                dhuhrMinOfDay = extractHm("Dhuhr") ?: return null,
                asrMinOfDay = extractHm("Asr") ?: return null,
                maghribMinOfDay = extractHm("Maghrib") ?: return null,
                ishaMinOfDay = extractHm("Isha") ?: return null,
                provenance = "AlAdhan API (${config.convention.name})"
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun julianDay(year: Int, month: Int, day: Int): Double {
        var y = year
        var m = month
        if (m <= 2) {
            y -= 1
            m += 12
        }
        val a = floor(y / 100.0)
        val b = 2.0 - a + floor(a / 4.0)
        return floor(365.25 * (y + 4716)) + floor(30.6001 * (m + 1)) + day + b - 1524.5
    }

    private fun sunPosition(jd: Double): Pair<Double, Double> {
        val d = jd - 2451545.0
        val g = fixAngle(357.529 + 0.98560028 * d)
        val q = fixAngle(280.459 + 0.98564736 * d)
        val l = fixAngle(q + 1.915 * sin(degToRad(g)) + 0.020 * sin(degToRad(2.0 * g)))
        val e = 23.439 - 0.00000036 * d
        val raHours = radToDeg(atan2(cos(degToRad(e)) * sin(degToRad(l)), cos(degToRad(l)))) / 15.0
        val normalizedRa = ((raHours % 24.0) + 24.0) % 24.0
        val declDeg = radToDeg(asin(sin(degToRad(e)) * sin(degToRad(l))))
        var eqt = q / 15.0 - normalizedRa
        if (eqt > 12.0) eqt -= 24.0
        if (eqt < -12.0) eqt += 24.0
        return declDeg to eqt
    }

    private fun hourAngleForAltitude(altDeg: Double, latDeg: Double, declDeg: Double): Double {
        val num = sin(degToRad(altDeg)) - sin(degToRad(latDeg)) * sin(degToRad(declDeg))
        val den = cos(degToRad(latDeg)) * cos(degToRad(declDeg))
        val ratio = (num / den).coerceIn(-0.9999, 0.9999)
        return radToDeg(acos(ratio)) / 15.0
    }

    private fun fixAngle(deg: Double): Double {
        val r = deg % 360.0
        return if (r < 0) r + 360.0 else r
    }

    private fun degToRad(d: Double): Double = d * PI / 180.0
    private fun radToDeg(r: Double): Double = r * 180.0 / PI
}
