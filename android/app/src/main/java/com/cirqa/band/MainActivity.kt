/*  Copyright (C) 2026 the Cirqa app authors.
    Licensed under the GNU Affero General Public License v3 or later. See LICENSE. */
package com.cirqa.band

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.TreeMap
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * Tabs: Day (steps, heart rate, stress, Body Battery, SpO₂, breathing), Sleep (stages, score,
 * HRV, skin temperature), Trends (7 or 30 days), Activities (list and detail) and Band
 * (battery, find my band, log). Connects and syncs on open.
 */
class MainActivity : Activity(), CirqaLink.Callback {

    private enum class Tab { DAY, SLEEP, TRENDS, ACTIVITIES, BAND }

    private lateinit var outDir: File
    private lateinit var link: CirqaLink
    private val data = BandData()
    private val worker = Executors.newSingleThreadExecutor()

    private lateinit var statusView: TextView
    private lateinit var content: LinearLayout
    private lateinit var scroll: ScrollView
    private val tabButtons = HashMap<Tab, Button>()
    private var tab = Tab.DAY
    private var day: LocalDate = LocalDate.now()
    private var nightDate: LocalDate? = null
    private var openActivity: Long? = null
    private val logLines = ArrayDeque<String>()
    /** Passive location fixes: Unix second to latitude, longitude, accuracy (m). */
    private var locations = TreeMap<Long, DoubleArray>()
    private var trendDays = 7L
    private var battery: String? = null
    private var finding = false

    private val zone = ZoneId.systemDefault()
    private val dateFormat = DateTimeFormatter.ofPattern("EEE, MMM d", Locale.US)
    private val timeFormat = DateTimeFormatter.ofPattern("h:mm a", Locale.US).withZone(zone)
    private val pad by lazy { dp(16) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        outDir = File(getExternalFilesDir(null), "band").apply { mkdirs() }
        link = CirqaLink(this, outDir, this)

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, dp(8), pad, 0)
        }
        statusView = TextView(this).apply { textSize = 13f; text = "Not connected" }
        header.addView(statusView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(Button(this).apply { text = "Sync"; setOnClickListener { connectOrSync() } })
        root.addView(header)

        val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(8), 0, dp(8), 0) }
        val tabList = listOf(Tab.DAY to "Day", Tab.SLEEP to "Sleep", Tab.TRENDS to "Trends", Tab.ACTIVITIES to "Activity", Tab.BAND to "Band")
        for ((t, label) in tabList) {
            val b = Button(this).apply {
                text = label
                isAllCaps = false
                textSize = 13f
                setPadding(0, paddingTop, 0, paddingBottom)
                setOnClickListener {
                    tab = t
                    openActivity = null
                    render()
                    scroll.scrollTo(0, 0)
                }
            }
            tabButtons[t] = b
            tabs.addView(b, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        root.addView(tabs)

        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, dp(8), pad, pad) }
        scroll = ScrollView(this).apply { addView(content) }
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)

        render()
        LocationLog.start(this)
        reload()
        connectOrSync()
    }

    override fun onDestroy() {
        link.stop()
        worker.shutdown()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ band link

    private fun connectOrSync() {
        val needed = arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        if (needed.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) {
            // start() syncs once connected; an open link syncs now.
            if (link.isReady) link.sync() else link.start()
        } else {
            requestPermissions(needed, REQUEST_PERMISSIONS)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }
        when (requestCode) {
            REQUEST_PERMISSIONS -> if (granted) link.start() else onStatus("Bluetooth permission is needed to talk to the band")
            REQUEST_LOCATION -> if (granted) enableLocation() else onStatus("Location permission was not granted")
            REQUEST_BACKGROUND_LOCATION -> if (granted) enableLocation() else onStatus("Location needs \"Allow all the time\" to record in the background")
        }
    }

    /** Asks for location, then "Allow all the time" (Android requires two steps), then starts the log. */
    private fun enableLocation() {
        when {
            checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED ->
                requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), REQUEST_LOCATION)
            checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED ->
                requestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), REQUEST_BACKGROUND_LOCATION)
            else -> {
                LocationLog.start(this)
                onStatus("Recording location (passive)")
                render()
            }
        }
    }

    override fun onStatus(text: String) {
        statusView.text = text
    }

    override fun onLog(line: String) {
        logLines.addLast(line)
        while (logLines.size > MAX_LOG_LINES) logLines.removeFirst()
        if (tab == Tab.BAND) render()
    }

    override fun onFileSaved(file: File) = Unit

    override fun onBattery(level: Int, status: String, hoursLeft: Int?) {
        battery = "$level% ($status)" + (hoursLeft?.let { ", about $it hours left" } ?: "")
        if (tab == Tab.BAND) render()
    }

    override fun onFindStopped(byBand: Boolean) {
        finding = false
        if (tab == Tab.BAND) render()
    }

    override fun onSyncDone() = reload()

    /** Parses new files off the main thread, then redraws. */
    private fun reload() {
        worker.execute {
            val n = data.load(outDir) { msg -> runOnUiThread { onLog(msg) } }
            val fixes = LocationLog.read(this)
            runOnUiThread {
                locations = fixes
                if (n > 0) onLog("Read $n new files")
                if (nightDate == null && data.nights.isNotEmpty()) nightDate = data.nights.lastKey()
                render()
            }
        }
    }

    // --------------------------------------------------------------------- render

    private fun render() {
        for ((t, b) in tabButtons) b.setTypeface(null, if (t == tab) Typeface.BOLD else Typeface.NORMAL)
        content.removeAllViews()
        synchronized(data) {
            when (tab) {
                Tab.DAY -> renderDay()
                Tab.SLEEP -> renderSleep()
                Tab.TRENDS -> renderTrends()
                Tab.ACTIVITIES -> openActivity?.let { renderActivity(it) } ?: renderActivities()
                Tab.BAND -> renderBand()
            }
        }
    }

    private fun renderDay() {
        content.addView(navRow(day.format(dateFormat), { day = day.minusDays(1); render() },
            if (day < LocalDate.now()) ({ day = day.plusDays(1); render() }) else null))
        val (x0, x1) = data.dayWindow(day)
        fun TreeMap<Long, Float>.inDay() = subMap(x0, x1)

        val stepSeries = data.deltas("steps", x0, x1)
        val steps = stepSeries.values.sum()
        val miles = data.deltas("distance", x0, x1).values.sum() / METERS_PER_MILE
        val calories = data.deltas("calories", x0, x1).values.sum()
        val stress = data.stress.inDay().values
        val battery = data.bodyBattery.inDay().values
        val spo2 = data.spo2.inDay().values
        val breathing = data.respiration.inDay().values
        val woke = if (data.nights[day] != null) "Woke" else "From"
        val slept = if (data.nights[day.plusDays(1)] != null) "asleep" else "to"
        val lines = mutableListOf(
            "$woke ${timeFormat.format(Instant.ofEpochSecond(x0))}, $slept ${timeFormat.format(Instant.ofEpochSecond(x1))}",
            "Steps: ${"%,d".format(steps.roundToInt())}   Distance: ${"%.2f".format(miles)} mi",
            "Active calories: ${calories.roundToInt()}   Resting HR: ${data.restingHr[day]?.let { "$it bpm" } ?: "–"}",
        )
        if (stress.isNotEmpty()) lines += "Stress: average ${stress.average().roundToInt()}, high ${stress.max().roundToInt()}"
        if (battery.isNotEmpty()) lines += "Body Battery: high ${battery.max().roundToInt()}, low ${battery.min().roundToInt()}"
        if (spo2.isNotEmpty()) lines += "SpO₂: average ${spo2.average().roundToInt()}%, low ${spo2.min().roundToInt()}%"
        if (breathing.isNotEmpty()) lines += "Breathing: average ${"%.1f".format(breathing.average())} breaths/min"
        content.addView(body(lines.joinToString("\n")))

        val hourly = TreeMap<Long, Float>()
        // Each value ends at its time, so a value at 3:00 belongs to the 2:00 clock hour.
        for ((t, v) in stepSeries) {
            val offset = zone.rules.getOffset(Instant.ofEpochSecond(t)).totalSeconds
            hourly.merge(t - 1 - Math.floorMod(t - 1 + offset, 3600L), v, Float::plus)
        }
        content.addView(chart("Steps per hour", ChartView.Kind.BARS, hourly, x0, x1, 0xFF81C784.toInt(), yMin = 0f, unit = " steps"))
        content.addView(chart("Heart rate (bpm)", ChartView.Kind.LINE, data.heartRate, x0, x1, 0xFFE57373.toInt(), unit = " bpm"))
        content.addView(chart("Stress", ChartView.Kind.LINE, data.stress, x0, x1, 0xFFFFB74D.toInt(), 0f, 100f, gap = 600))
        content.addView(chart("Body Battery", ChartView.Kind.LINE, data.bodyBattery, x0, x1, 0xFF4FC3F7.toInt(), 0f, 100f, gap = 600))
        content.addView(chart("SpO₂ (%)", ChartView.Kind.LINE, data.spo2, x0, x1, 0xFFBA68C8.toInt(), gap = 600, unit = "%"))
        content.addView(chart("Breathing (breaths/min)", ChartView.Kind.LINE, data.respiration, x0, x1, 0xFF4DB6AC.toInt(), gap = 600, unit = " breaths/min"))
        renderLocationCoverage(x0, x1)
    }

    /** How many passive location fixes arrived in each clock hour of the day. */
    private fun renderLocationCoverage(x0: Long, x1: Long) {
        if (!LocationLog.hasPermission(this)) {
            content.addView(Button(this).apply {
                text = "Record location (passive)"
                isAllCaps = false
                setOnClickListener { enableLocation() }
            })
            return
        }
        val fixes = locations.subMap(x0, x1)
        val perHour = TreeMap<Long, Float>()
        for (t in fixes.keys) {
            val offset = zone.rules.getOffset(Instant.ofEpochSecond(t)).totalSeconds
            perHour.merge(t - Math.floorMod(t + offset, 3600L), 1f, Float::plus)
        }
        val now = System.currentTimeMillis() / 1000
        val hours = ((minOf(x1, now) - x0 + 3599) / 3600).coerceAtLeast(0)
        content.addView(body("Location: ${fixes.size} fixes, ${perHour.size} of $hours hours have at least one"))
        content.addView(chart("Location fixes per hour", ChartView.Kind.BARS, perHour, x0, x1, 0xFF90A4AE.toInt(), yMin = 0f, unit = " fixes"))
    }

    private fun renderSleep() {
        val date = nightDate
        val night = date?.let { data.nights[it] }
        if (date == null || night == null) {
            content.addView(body("No sleep data yet"))
            return
        }
        val earlier = data.nights.lowerKey(date)
        val later = data.nights.higherKey(date)
        content.addView(navRow("Night of ${date.minusDays(1).format(dateFormat)}",
            earlier?.let { { nightDate = it; render() } }, later?.let { { nightDate = it; render() } }))

        val lines = mutableListOf<String>()
        if (night.end > night.start) {
            lines += "${timeFormat.format(Instant.ofEpochSecond(night.start))} – ${timeFormat.format(Instant.ofEpochSecond(night.end))}" +
                "   (${hm(night.end - night.start)})"
        }
        night.score?.let { lines += "Sleep score: $it" }
        val stageTotals = LongArray(5)
        val stages = night.stages.entries.toList()
        for ((i, e) in stages.withIndex()) {
            val end = stages.getOrNull(i + 1)?.key ?: night.end
            if (e.value in stageTotals.indices) stageTotals[e.value] += (end - e.key).coerceAtLeast(0)
        }
        lines += listOf(3, 2, 4, 1).joinToString("   ") { "${BandData.SLEEP_STAGES[it]} ${hm(stageTotals[it])}" }
        night.avgStress?.let { lines += "Average stress while asleep: ${it.roundToInt()}" }
        night.hrvLastNight?.let { avg ->
            lines += "HRV: ${avg.roundToInt()} ms last night, ${night.hrvWeekly?.roundToInt() ?: "–"} ms 7-day average" +
                (night.hrvStatus?.let { " ($it)" } ?: "") +
                (if (night.hrvBaselineLow != null && night.hrvBaselineHigh != null)
                    "\nHRV balanced range: ${night.hrvBaselineLow!!.roundToInt()}–${night.hrvBaselineHigh!!.roundToInt()} ms" else "")
        }
        night.skinTempDeviation?.let { lines += "Skin temperature: ${"%+.1f".format(it * 1.8f)} °F from your usual" }
        content.addView(body(lines.joinToString("\n")))

        val x0 = night.start
        val x1 = night.end.coerceAtLeast(x0 + 1)
        val stageMap = TreeMap<Long, Float>().apply { night.stages.forEach { (t, v) -> put(t, v.toFloat()) } }
        content.addView(chart("Sleep stages", ChartView.Kind.STAGES, stageMap, x0, x1, 0))
        content.addView(chart("HRV (ms, 5-minute values)", ChartView.Kind.LINE, night.hrv, x0, x1, 0xFF4FC3F7.toInt(), gap = 900, unit = " ms"))
        content.addView(chart("Heart rate (bpm)", ChartView.Kind.LINE, data.heartRate, x0, x1, 0xFFE57373.toInt(), unit = " bpm"))
        content.addView(chart("SpO₂ (%)", ChartView.Kind.LINE, data.spo2, x0, x1, 0xFFBA68C8.toInt(), gap = 600, unit = "%"))
        content.addView(chart("Breathing (breaths/min)", ChartView.Kind.LINE, data.respiration, x0, x1, 0xFF4DB6AC.toInt(), gap = 600, unit = " breaths/min"))
    }

    private fun renderActivities() {
        if (data.activities.isEmpty()) {
            content.addView(body("No activities yet"))
            return
        }
        for (a in data.activities.descendingMap().values) {
            val when_ = Instant.ofEpochSecond(a.start).atZone(zone)
            val text = "${when_.format(dateFormat)} ${timeFormat.format(when_)}\n" +
                "${a.name}   ${hm(a.durationSec.toLong())}" +
                (if (a.distanceM > 0) "   ${"%.2f".format(a.distanceM / METERS_PER_MILE)} mi" else "") +
                (a.avgHr?.let { "   avg $it bpm" } ?: "")
            content.addView(body(text).apply {
                setPadding(0, dp(10), 0, dp(10))
                setOnClickListener {
                    openActivity = a.start
                    render()
                }
            })
        }
    }

    private fun renderActivity(start: Long) {
        val a = data.activities[start] ?: return
        content.addView(Button(this).apply {
            text = "‹ All activities"
            isAllCaps = false
            setOnClickListener {
                openActivity = null
                render()
            }
        })
        val startTime = Instant.ofEpochSecond(a.start).atZone(zone)
        val lines = mutableListOf(
            "${a.name}",
            "${startTime.format(dateFormat)} ${timeFormat.format(startTime)}   ${hm(a.durationSec.toLong())}",
            "Distance: ${"%.2f".format(a.distanceM / METERS_PER_MILE)} mi   Calories: ${a.calories}",
            "Heart rate: average ${a.avgHr ?: "–"}, max ${a.maxHr ?: "–"} bpm",
        )
        if (a.zoneSec.isNotEmpty()) {
            lines += "Time in heart-rate zones:"
            a.zoneSec.forEachIndexed { i, s -> if (i > 0) lines += "  Zone $i: ${hm(s.toLong())}" }
        }
        content.addView(body(lines.joinToString("\n")))
        val end = a.start + a.durationSec.toLong().coerceAtLeast(60)
        content.addView(chart("Heart rate (bpm)", ChartView.Kind.LINE, a.hr, a.start, end + 1, 0xFFE57373.toInt(), gap = 60, unit = " bpm"))
    }

    /** Daily values over the last [trendDays] days, one point per day. */
    private fun renderTrends() {
        val today = LocalDate.now()
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((n, label) in listOf(7L to "7 days", 30L to "30 days")) {
            row.addView(Button(this).apply {
                text = label
                isAllCaps = false
                setTypeface(null, if (trendDays == n) Typeface.BOLD else Typeface.NORMAL)
                setOnClickListener { trendDays = n; render() }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        content.addView(row)

        val days = (trendDays - 1 downTo 0).map { today.minusDays(it) }
        val x0 = data.dayStart(days.first())
        val x1 = data.dayStart(today.plusDays(1))
        fun noon(d: LocalDate) = data.dayStart(d) + 12 * 3600
        val steps = TreeMap<Long, Float>()
        val stress = TreeMap<Long, Float>()
        val batteryHigh = TreeMap<Long, Float>()
        val resting = TreeMap<Long, Float>()
        val sleepScore = TreeMap<Long, Float>()
        val sleepHours = TreeMap<Long, Float>()
        val hrv = TreeMap<Long, Float>()
        for (d in days) {
            val (from, to) = data.dayWindow(d)
            data.deltas("steps", from, to).values.sum().takeIf { it > 0 }?.let { steps[data.dayStart(d)] = it }
            data.stress.subMap(from, to).values.takeIf { it.isNotEmpty() }?.let { stress[data.dayStart(d)] = it.average().toFloat() }
            data.bodyBattery.subMap(from, to).values.maxOrNull()?.let { batteryHigh[noon(d)] = it }
            data.restingHr[d]?.let { resting[noon(d)] = it.toFloat() }
            data.nights[d]?.let { n ->
                n.score?.let { sleepScore[data.dayStart(d)] = it.toFloat() }
                if (n.end > n.start) sleepHours[data.dayStart(d)] = (n.end - n.start) / 3600f
                n.hrvLastNight?.let { hrv[noon(d)] = it }
            }
        }

        fun avg(m: TreeMap<Long, Float>) = if (m.isEmpty()) null else m.values.average()
        val lines = mutableListOf<String>()
        avg(steps)?.let { lines += "Steps: ${"%,d".format(it.roundToInt())} a day" }
        avg(sleepHours)?.let { lines += "Sleep: ${hm((it * 3600).toLong())} a night, score ${avg(sleepScore)?.roundToInt() ?: "–"}" }
        avg(resting)?.let { lines += "Resting HR: ${it.roundToInt()} bpm" }
        avg(hrv)?.let { lines += "HRV: ${it.roundToInt()} ms" }
        avg(stress)?.let { lines += "Stress: ${it.roundToInt()} average" }
        content.addView(body(if (lines.isEmpty()) "No data in this period yet" else "Averages\n" + lines.joinToString("\n")))

        val day = 86400L
        val gap = 2 * day
        content.addView(chart("Steps", ChartView.Kind.BARS, steps, x0, x1, 0xFF81C784.toInt(), yMin = 0f, unit = " steps").apply { barSec = day })
        content.addView(chart("Sleep (hours)", ChartView.Kind.BARS, sleepHours, x0, x1, 0xFF64B5F6.toInt(), yMin = 0f, unit = " h").apply { barSec = day })
        content.addView(chart("Sleep score", ChartView.Kind.BARS, sleepScore, x0, x1, 0xFFB388FF.toInt(), 0f, 100f).apply { barSec = day })
        val latest = data.nights.values.lastOrNull { it.hrvBaselineLow != null && it.hrvBaselineHigh != null }
        content.addView(chart("HRV, nightly average (ms); shaded: your balanced range", ChartView.Kind.LINE, hrv, x0, x1,
            0xFF4FC3F7.toInt(), gap = gap, unit = " ms").apply {
            band = latest?.let { it.hrvBaselineLow!! to it.hrvBaselineHigh!! }
        })
        content.addView(chart("Resting heart rate (bpm)", ChartView.Kind.LINE, resting, x0, x1, 0xFFE57373.toInt(), gap = gap, unit = " bpm"))
        content.addView(chart("Average stress", ChartView.Kind.BARS, stress, x0, x1, 0xFFFFB74D.toInt(), 0f, 100f).apply { barSec = day })
        content.addView(chart("Body Battery, daily high", ChartView.Kind.LINE, batteryHigh, x0, x1, 0xFF4FC3F7.toInt(), 0f, 100f, gap = gap))
    }

    private fun renderBand() {
        val lines = mutableListOf(link.bandInfo ?: "Band: not connected yet")
        lines += "Battery: ${battery ?: "–"}"
        content.addView(body(lines.joinToString("\n")))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(Button(this).apply {
            text = "Refresh battery"
            isAllCaps = false
            setOnClickListener { link.requestBattery() }
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(Button(this).apply {
            text = if (finding) "Stop vibrating" else "Find my band"
            isAllCaps = false
            setOnClickListener {
                finding = !finding
                link.findBand(finding)
                render()
            }
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        content.addView(row)
        content.addView(body("Log").apply { setPadding(0, dp(16), 0, 0) })
        renderLog()
    }

    private fun renderLog() {
        content.addView(TextView(this).apply {
            textSize = 11f
            setTextIsSelectable(true)
            text = logLines.reversed().joinToString("\n") // newest first, so it's visible under the buttons
        })
    }

    // -------------------------------------------------------------------- helpers

    private fun navRow(label: String, onPrevious: (() -> Unit)?, onNext: (() -> Unit)?): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        row.addView(Button(this).apply { text = "‹"; isEnabled = onPrevious != null; setOnClickListener { onPrevious?.invoke() } })
        row.addView(TextView(this).apply { text = label; textSize = 17f; gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(Button(this).apply { text = "›"; isEnabled = onNext != null; setOnClickListener { onNext?.invoke() } })
        return row
    }

    private fun body(text: String) = TextView(this).apply {
        this.text = text
        textSize = 15f
        setLineSpacing(0f, 1.2f)
        setPadding(0, dp(4), 0, dp(8))
    }

    private fun chart(
        title: String, kind: ChartView.Kind, points: TreeMap<Long, Float>, x0: Long, x1: Long, color: Int,
        yMin: Float? = null, yMax: Float? = null, gap: Long = 1800, unit: String = "",
    ) = ChartView(this).apply {
        this.unit = unit
        this.title = title
        this.kind = kind
        this.points = points
        this.x0 = x0
        this.x1 = x1
        this.color = color
        this.yMin = yMin
        this.yMax = yMax
        this.maxGapSec = gap
        setPadding(0, dp(8), 0, 0)
    }

    private fun hm(seconds: Long): String {
        val m = (seconds + 30) / 60
        return if (m >= 60) "${m / 60}h ${m % 60}m" else "${m}m"
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val REQUEST_PERMISSIONS = 1
        private const val REQUEST_LOCATION = 2
        private const val REQUEST_BACKGROUND_LOCATION = 3
        private const val MAX_LOG_LINES = 400
        private const val METERS_PER_MILE = 1609.344f
    }
}
