package com.aira.mobile

import android.media.AudioManager
import com.aira.mobile.automation.AsrJuristic
import com.aira.mobile.automation.AutomationEngine
import com.aira.mobile.automation.PrayerConfig
import com.aira.mobile.automation.PrayerConvention
import com.aira.mobile.automation.PrayerTimeCalculator
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class PrayerTimeAndAutomationTest {

    @Test
    fun `offline astronomical prayer calculator produces accurate Kerala Asia Kolkata schedule`() {
        val tz = TimeZone.getTimeZone("Asia/Kolkata")
        val keralaShafii = PrayerConfig(
            latitude = 10.8505,
            longitude = 76.2711,
            locationLabel = "Kerala, IN",
            convention = PrayerConvention.KARACHI,
            asrJuristic = AsrJuristic.SHAFII
        )
        val dec29 = PrayerTimeCalculator.computeForDate(2026, 12, 29, keralaShafii, tz)

        // In Kerala late December (IST UTC+5:30):
        // Fajr ~ 05:15..05:35 (315..335 min), Sunrise ~ 06:35..06:50 (395..410 min),
        // Dhuhr ~ 12:15..12:30 (735..750 min), Asr (Shafi'i) ~ 15:30..15:50 (930..950 min),
        // Maghrib ~ 18:00..18:15 (1080..1095 min), Isha ~ 19:15..19:35 (1155..1175 min)
        assertTrue("Fajr=${dec29.fajrMinOfDay}", dec29.fajrMinOfDay in 305..345)
        assertTrue("Sunrise=${dec29.sunriseMinOfDay}", dec29.sunriseMinOfDay in 385..415)
        assertTrue("Dhuhr=${dec29.dhuhrMinOfDay}", dec29.dhuhrMinOfDay in 725..755)
        assertTrue("Asr=${dec29.asrMinOfDay}", dec29.asrMinOfDay in 920..960)
        assertTrue("Maghrib=${dec29.maghribMinOfDay}", dec29.maghribMinOfDay in 1070..1105)
        assertTrue("Isha=${dec29.ishaMinOfDay}", dec29.ishaMinOfDay in 1145..1185)

        // Hanafi Asr (2x shadow) must always occur strictly later than Shafi'i Asr (1x shadow)
        val keralaHanafi = keralaShafii.copy(asrJuristic = AsrJuristic.HANAFI)
        val hanafiSchedule = PrayerTimeCalculator.computeForDate(2026, 12, 29, keralaHanafi, tz)
        assertTrue(hanafiSchedule.asrMinOfDay > dec29.asrMinOfDay + 30)
    }

    @Test
    fun `dynamic prayer next occurrence advances cleanly to tomorrow after today fajr passes`() {
        val tz = TimeZone.getTimeZone("Asia/Kolkata")
        val cfg = PrayerConfig()
        val noonToday = Calendar.getInstance(tz).apply {
            set(2026, Calendar.DECEMBER, 29, 12, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis

        val nextFajrMinus20 = PrayerTimeCalculator.resolveNextOccurrenceMs(
            nowMs = noonToday,
            prayerOrSolarName = "fajr",
            offsetMinutes = -20,
            config = cfg,
            timeZone = tz
        )
        assertTrue(nextFajrMinus20 > noonToday)
        val outCal = Calendar.getInstance(tz).apply { timeInMillis = nextFajrMinus20 }
        assertTrue(outCal.get(Calendar.DAY_OF_MONTH) == 30)
        assertTrue(outCal.get(Calendar.HOUR_OF_DAY) in 4..5)
    }

    @Test
    fun `temporary ringer restoration skips overwriting manual user override`() {
        // AYRA applied VIBRATE; if still VIBRATE when timer expires -> restore!
        assertTrue(
            AutomationEngine.shouldRestoreTemporaryRinger(
                currentRingerMode = AudioManager.RINGER_MODE_VIBRATE,
                expectedAyraAppliedMode = AudioManager.RINGER_MODE_VIBRATE
            )
        )
        // User manually switched to SILENT -> must NOT clobber user's manual choice!
        assertFalse(
            AutomationEngine.shouldRestoreTemporaryRinger(
                currentRingerMode = AudioManager.RINGER_MODE_SILENT,
                expectedAyraAppliedMode = AudioManager.RINGER_MODE_VIBRATE
            )
        )
    }
}
