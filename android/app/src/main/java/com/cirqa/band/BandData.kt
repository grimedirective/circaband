/*  Copyright (C) 2026 the Cirqa app authors.
    Licensed under the GNU Affero General Public License v3 or later. See LICENSE. */
package com.cirqa.band

import com.garmin.fit.Decode
import com.garmin.fit.EventMesg
import com.garmin.fit.HrvStatusSummaryMesg
import com.garmin.fit.HrvValueMesg
import com.garmin.fit.Mesg
import com.garmin.fit.MesgListener
import com.garmin.fit.MesgNum
import com.garmin.fit.MonitoringHrDataMesg
import com.garmin.fit.MonitoringMesg
import com.garmin.fit.RecordMesg
import com.garmin.fit.RespirationRateMesg
import com.garmin.fit.SessionMesg
import com.garmin.fit.SkinTempOvernightMesg
import com.garmin.fit.SleepDisruptionOvernightSeverityMesg
import com.garmin.fit.SleepDisruptionSeverity
import com.garmin.fit.SleepDisruptionSeverityPeriodMesg
import com.garmin.fit.Spo2MeasurementType
import com.garmin.fit.SleepAssessmentMesg
import com.garmin.fit.SleepLevelMesg
import com.garmin.fit.Spo2DataMesg
import com.garmin.fit.StressLevelMesg
import com.garmin.fit.TimeInZoneMesg
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.TreeMap

/** One night, keyed by the date you woke up. Times are Unix seconds. */
class Night(val wakeDate: LocalDate) {
    var start = 0L
    var end = 0L
    /** Each stage starts at its key and lasts until the next key (or [end]). See [SLEEP_STAGES]. */
    val stages = TreeMap<Long, Int>()
    var score: Int? = null
    /** Garmin's 0-100 sleep subscores (higher is better) and awakenings count, from sleep_assessment. */
    var qualityScore: Int? = null
    var recoveryScore: Int? = null
    var durationScore: Int? = null
    var deepScore: Int? = null
    var lightScore: Int? = null
    var remScore: Int? = null
    var awakeTimeScore: Int? = null
    var awakeningsScore: Int? = null
    var interruptionsScore: Int? = null
    var restlessnessScore: Int? = null
    var awakenings: Int? = null
    var avgStress: Float? = null
    val hrv = TreeMap<Long, Float>()
    var hrvLastNight: Float? = null
    var hrvWeekly: Float? = null
    var hrvStatus: String? = null
    /** Your "balanced" HRV range (ms), from the band's baseline. */
    var hrvBaselineLow: Float? = null
    var hrvBaselineHigh: Float? = null
    /** Change from your usual overnight skin temperature, °C. */
    var skinTempDeviation: Float? = null
    /** 7-day average of [skinTempDeviation], °C. */
    var skinTemp7DayDeviation: Float? = null
    /** Overnight skin temperature, °C. */
    var skinTempNightly: Float? = null
    /** Garmin's overnight sleep disruption rating: none, low, medium or high. */
    var disruption: String? = null
    /** Sleep disruption periods: each rating is keyed by the time its period ends. */
    val disruptionPeriods = TreeMap<Long, String>()
    /** Your usual overnight skin temperature (nightly value minus deviation), °C. */
    val skinTempBaseline: Float?
        get() = skinTempNightly?.let { n -> skinTempDeviation?.let { n - it } }
}

/** A nap the band detected or you logged. Times are Unix seconds; [feedback] is Garmin's verdict. */
class Nap(val start: Long, val end: Long, val feedback: String?)

class Activity(val start: Long) {
    var name = ""
    var durationSec = 0f
    var distanceM = 0f
    var calories = 0
    var avgHr: Int? = null
    var maxHr: Int? = null
    /** Seconds in heart-rate zones 0-5. */
    var zoneSec: List<Float> = emptyList()
    val hr = TreeMap<Long, Float>()
}

/**
 * Everything read from the band's FIT files so far. Time series are keyed by Unix seconds.
 * [load] parses only files it hasn't seen before, so it can be called after every sync.
 */
class BandData {
    /**
     * "steps:<activity type>", "distance:<type>" (m), "calories:<type>": the band's running totals,
     * which restart at local midnight. A day can span several files.
     */
    private val cumulative = HashMap<String, TreeMap<Long, Float>>()
    val heartRate = TreeMap<Long, Float>()
    val stress = TreeMap<Long, Float>()
    /** Field 3 of stress_level, which Garmin's SDK doesn't name; it behaves like Body Battery. */
    val bodyBattery = TreeMap<Long, Float>()
    val respiration = TreeMap<Long, Float>()
    val spo2 = TreeMap<Long, Float>()
    /** Per-minute skin temperature change, °C (message 397; reference point not known). */
    val skinTemp = TreeMap<Long, Float>()
    val restingHr = TreeMap<LocalDate, Int>()
    val nights = TreeMap<LocalDate, Night>()
    val naps = TreeMap<Long, Nap>()
    val activities = TreeMap<Long, Activity>()

    private val loaded = HashSet<String>()
    private val zone = ZoneId.systemDefault()

    /** Parses new .fit files in [dir]; returns how many it read. Problems go to [log]. */
    @Synchronized
    fun load(dir: File, log: (String) -> Unit): Int {
        var count = 0
        for (f in dir.listFiles().orEmpty().sortedBy { it.name }) {
            if (!f.name.endsWith(".fit") || f.name in loaded) continue
            try {
                parse(f)
                count++
            } catch (e: Exception) {
                log("Couldn't read ${f.name}: $e")
            }
            loaded.add(f.name)
        }
        return count
    }

    fun localDate(unix: Long): LocalDate = Instant.ofEpochSecond(unix).atZone(zone).toLocalDate()

    fun dayStart(date: LocalDate): Long = date.atStartOfDay(zone).toEpochSecond()

    /**
     * The waking day [date] as Unix seconds [start, end): from waking up after the night that
     * ended on [date] until falling asleep the next night. Midnight stands in for a missing night.
     */
    fun dayWindow(date: LocalDate): Pair<Long, Long> {
        val start = nights[date]?.end?.takeIf { it > 0 } ?: dayStart(date)
        val end = nights[date.plusDays(1)]?.start?.takeIf { it > start } ?: dayStart(date.plusDays(1))
        return start to end
    }

    /** Amount of [kind] ("steps", "distance", "calories") in each monitoring interval ending in (from, to]. */
    fun deltas(kind: String, from: Long, to: Long): TreeMap<Long, Float> {
        val out = TreeMap<Long, Float>()
        for ((key, series) in cumulative) {
            if (!key.startsWith("$kind:")) continue
            var previous = 0f
            var previousDay: LocalDate? = null
            // A sample's time is the end of its interval, so a sample at midnight closes the previous day.
            for ((t, v) in series.subMap(dayStart(localDate(from - 1)), false, to, true)) {
                val day = localDate(t - 1)
                if (day != previousDay) previous = 0f // the band's totals restart at midnight
                previousDay = day
                val delta = if (v >= previous) v - previous else v
                previous = v
                if (delta > 0 && t > from) out.merge(t, delta, Float::plus)
            }
        }
        return out
    }

    private fun parse(f: File) {
        val mesgs = ArrayList<Mesg>()
        f.inputStream().buffered().use { Decode().read(it, MesgListener { m -> mesgs.add(m) }) }
        val fileType = mesgs.firstOrNull { it.num == MesgNum.FILE_ID }?.let { num(it.getFieldValue(0)) }
        when (fileType) {
            32 -> parseMonitoring(mesgs)
            49 -> parseSleep(mesgs)
            68 -> parseHrv(mesgs)
            73 -> parseSkinTemp(mesgs)
            79 -> parseDisruption(mesgs)
            72 -> parseNaps(mesgs)
            4 -> parseActivity(mesgs)
        }
    }

    /** Daily monitoring: steps, distance and calories are running totals per activity type. */
    private fun parseMonitoring(mesgs: List<Mesg>) {
        var lastFull = 0L
        fun total(key: String, t: Long, value: Float) {
            cumulative.getOrPut(key) { TreeMap() }[t] = value
        }
        for (m in mesgs) {
            when (m.num) {
                MesgNum.MONITORING -> {
                    val mon = MonitoringMesg(m)
                    val full = mon.timestamp?.timestamp
                    val t = if (full != null) {
                        lastFull = full
                        full
                    } else {
                        val t16 = mon.timestamp16 ?: continue
                        lastFull + ((t16 - (lastFull and 0xFFFF).toInt()) and 0xFFFF)
                    }
                    val unix = t + Gfdi.GARMIN_EPOCH
                    mon.heartRate?.toInt()?.takeIf { it > 0 }?.let { heartRate[unix] = it.toFloat() }
                    val type = mon.activityType?.value?.toInt()
                        ?: mon.currentActivityTypeIntensity?.let { it.toInt() and 0x1F }
                        ?: continue
                    val steps = mon.steps?.toFloat()
                        ?: mon.cycles?.takeIf { type == WALKING || type == RUNNING }?.let { it * 2 }
                    steps?.let { total("steps:$type", unix, it) }
                    mon.distance?.let { total("distance:$type", unix, it) }
                    mon.activeCalories?.let { total("calories:$type", unix, it.toFloat()) }
                }
                MesgNum.STRESS_LEVEL -> {
                    val s = StressLevelMesg(m)
                    val unix = (s.stressLevelTime?.timestamp ?: continue) + Gfdi.GARMIN_EPOCH
                    s.stressLevelValue?.toInt()?.takeIf { it in 0..100 }?.let { stress[unix] = it.toFloat() }
                    num(m.getFieldValue(3))?.takeIf { it in 0..100 }?.let { bodyBattery[unix] = it.toFloat() }
                }
                MesgNum.RESPIRATION_RATE -> {
                    val r = RespirationRateMesg(m)
                    val unix = (r.timestamp?.timestamp ?: continue) + Gfdi.GARMIN_EPOCH
                    r.respirationRate?.takeIf { it > 0 }?.let { respiration[unix] = it }
                }
                MesgNum.SPO2_DATA -> {
                    val s = Spo2DataMesg(m)
                    if (s.mode == Spo2MeasurementType.OFF_WRIST) continue
                    val unix = (s.timestamp?.timestamp ?: continue) + Gfdi.GARMIN_EPOCH
                    s.readingSpo2?.toInt()?.takeIf { it in 1..100 }?.let { spo2[unix] = it.toFloat() }
                }
                MesgNum.MONITORING_HR_DATA -> {
                    val h = MonitoringHrDataMesg(m)
                    val unix = (h.timestamp?.timestamp ?: continue) + Gfdi.GARMIN_EPOCH
                    // Written at midnight for the day that just ended.
                    h.currentDayRestingHeartRate?.toInt()?.takeIf { it > 0 }?.let { restingHr[localDate(unix - 1)] = it }
                }
            }
        }
    }

    private fun parseSleep(mesgs: List<Mesg>) {
        val events = mesgs.filter { it.num == MesgNum.EVENT }
            .mapNotNull { EventMesg(it).timestamp?.timestamp?.plus(Gfdi.GARMIN_EPOCH) }
        val levels = mesgs.filter { it.num == MesgNum.SLEEP_LEVEL }.map { SleepLevelMesg(it) }
        if (events.isEmpty() && levels.isEmpty()) return
        val start = events.minOrNull() ?: (levels.first().timestamp.timestamp + Gfdi.GARMIN_EPOCH)
        val end = events.maxOrNull() ?: (levels.last().timestamp.timestamp + Gfdi.GARMIN_EPOCH)
        val night = night(localDate(end))
        night.start = start
        night.end = end
        for (l in levels) {
            val t = (l.timestamp?.timestamp ?: continue) + Gfdi.GARMIN_EPOCH
            night.stages[t] = l.sleepLevel?.value?.toInt() ?: continue
        }
        mesgs.firstOrNull { it.num == MesgNum.SLEEP_ASSESSMENT }?.let {
            val a = SleepAssessmentMesg(it)
            night.score = a.overallSleepScore?.toInt()
            night.qualityScore = a.sleepQualityScore?.toInt()
            night.recoveryScore = a.sleepRecoveryScore?.toInt()
            night.durationScore = a.sleepDurationScore?.toInt()
            night.deepScore = a.deepSleepScore?.toInt()
            night.lightScore = a.lightSleepScore?.toInt()
            night.remScore = a.remSleepScore?.toInt()
            night.awakeTimeScore = a.awakeTimeScore?.toInt()
            night.awakeningsScore = a.awakeningsCountScore?.toInt()
            night.interruptionsScore = a.interruptionsScore?.toInt()
            night.restlessnessScore = a.sleepRestlessnessScore?.toInt()
            night.awakenings = a.awakeningsCount?.toInt()
            night.avgStress = a.averageStressDuringSleep
        }
    }

    private fun parseHrv(mesgs: List<Mesg>) {
        val summary = mesgs.firstOrNull { it.num == MesgNum.HRV_STATUS_SUMMARY }?.let { HrvStatusSummaryMesg(it) } ?: return
        val night = night(localDate((summary.timestamp?.timestamp ?: return) + Gfdi.GARMIN_EPOCH))
        night.hrvLastNight = summary.lastNightAverage
        night.hrvWeekly = summary.weeklyAverage
        night.hrvStatus = summary.status?.name?.lowercase()
        night.hrvBaselineLow = summary.baselineBalancedLower
        night.hrvBaselineHigh = summary.baselineBalancedUpper
        for (m in mesgs) {
            if (m.num != MesgNum.HRV_VALUE) continue
            val v = HrvValueMesg(m)
            val t = (v.timestamp?.timestamp ?: continue) + Gfdi.GARMIN_EPOCH
            night.hrv[t] = v.value ?: continue
        }
    }

    private fun parseSkinTemp(mesgs: List<Mesg>) {
        for (m in mesgs) {
            if (m.num != SKIN_TEMP_SAMPLE) continue
            val t = (m.getFieldLongValue(253) ?: continue) + Gfdi.GARMIN_EPOCH
            skinTemp[t] = m.getFieldFloatValue(1) ?: continue // consecutive files overlap; same key dedupes
        }
        val s = mesgs.firstOrNull { it.num == MesgNum.SKIN_TEMP_OVERNIGHT }?.let { SkinTempOvernightMesg(it) } ?: return
        val t = (s.timestamp?.timestamp ?: return) + Gfdi.GARMIN_EPOCH
        val night = night(localDate(t))
        night.skinTempDeviation = s.averageDeviation
        night.skinTemp7DayDeviation = s.average7DayDeviation
        night.skinTempNightly = s.nightlyValue
    }

    private fun parseDisruption(mesgs: List<Mesg>) {
        val o = mesgs.firstOrNull { it.num == MesgNum.SLEEP_DISRUPTION_OVERNIGHT_SEVERITY }?.let { SleepDisruptionOvernightSeverityMesg(it) } ?: return
        val night = night(localDate((o.timestamp?.timestamp ?: return) + Gfdi.GARMIN_EPOCH))
        night.disruption = o.severity?.takeIf { it != SleepDisruptionSeverity.INVALID }?.name?.lowercase()
        for (m in mesgs) {
            if (m.num != MesgNum.SLEEP_DISRUPTION_SEVERITY_PERIOD) continue
            val p = SleepDisruptionSeverityPeriodMesg(m)
            val t = (p.timestamp?.timestamp ?: continue) + Gfdi.GARMIN_EPOCH
            // The first period message has no rating; it appears to mark when sleep began.
            night.disruptionPeriods[t] = p.severity?.takeIf { it != SleepDisruptionSeverity.INVALID }?.name?.lowercase() ?: continue
        }
    }

    /** nap_event (message 412) isn't in this Java SDK version, so its fields are read by number. */
    private fun parseNaps(mesgs: List<Mesg>) {
        for (m in mesgs) {
            if (m.num != NAP_EVENT) continue
            if ((m.getFieldShortValue(5) ?: 0).toInt() != 0) continue // is_deleted
            val start = (m.getFieldLongValue(0) ?: continue) + Gfdi.GARMIN_EPOCH
            val end = (m.getFieldLongValue(2) ?: continue) + Gfdi.GARMIN_EPOCH
            val feedback = m.getFieldShortValue(4)?.toInt()?.let { NAP_FEEDBACK.getOrNull(it) }
            naps[start] = Nap(start, end, feedback)
        }
    }

    private fun parseActivity(mesgs: List<Mesg>) {
        val session = mesgs.firstOrNull { it.num == MesgNum.SESSION }?.let { SessionMesg(it) } ?: return
        val start = (session.startTime?.timestamp ?: return) + Gfdi.GARMIN_EPOCH
        val a = Activity(start)
        a.name = session.sportProfileName ?: session.sport?.name?.lowercase()?.replace('_', ' ') ?: "Activity"
        a.durationSec = session.totalTimerTime ?: 0f
        a.distanceM = session.totalDistance ?: 0f
        a.calories = session.totalCalories ?: 0
        a.avgHr = session.avgHeartRate?.toInt()
        a.maxHr = session.maxHeartRate?.toInt()
        mesgs.filter { it.num == MesgNum.TIME_IN_ZONE }.map { TimeInZoneMesg(it) }
            .firstOrNull { it.referenceMesg == MesgNum.SESSION }
            ?.let { z -> a.zoneSec = z.timeInHrZone.map { it ?: 0f } }
        for (m in mesgs) {
            if (m.num != MesgNum.RECORD) continue
            val r = RecordMesg(m)
            val t = (r.timestamp?.timestamp ?: continue) + Gfdi.GARMIN_EPOCH
            r.heartRate?.toInt()?.takeIf { it > 0 }?.let { a.hr[t] = it.toFloat() }
        }
        activities[start] = a
    }

    private fun night(wakeDate: LocalDate) = nights.getOrPut(wakeDate) { Night(wakeDate) }

    private fun num(v: Any?): Int? = (v as? Number)?.toInt()

    companion object {
        private const val RUNNING = 1
        private const val WALKING = 6
        /** Unnamed message in skin temperature files: field 253 timestamp, field 1 change in °C. */
        private const val SKIN_TEMP_SAMPLE = 397
        private const val NAP_EVENT = 412
        /** nap_period_feedback values 0-17 (FIT profile 21.221). */
        private val NAP_FEEDBACK = listOf(
            null, "multiple naps during the day",
            "jet lag: ideal timing, ideal length", "jet lag: ideal timing, long", "jet lag: late, ideal length", "jet lag: late, long",
            "ideal timing and length, low need", "ideal timing and length, high need",
            "ideal timing, long, low need", "ideal timing, long, high need",
            "late, ideal length, low need", "late, ideal length, high need",
            "late, long, low need", "late, long, high need",
            "ideal length, low need", "ideal length, high need", "long, low need", "long, high need",
        )
        /** sleep_level values: 0 unmeasurable, 1 awake, 2 light, 3 deep, 4 REM. */
        val SLEEP_STAGES = listOf("Unmeasurable", "Awake", "Light", "Deep", "REM")
    }
}
