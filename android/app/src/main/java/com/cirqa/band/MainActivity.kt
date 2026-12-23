/*  Copyright (C) 2026 the Cirqa app authors.
    Licensed under the GNU Affero General Public License v3 or later. See LICENSE. */
package com.cirqa.band

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.CheckBox
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Spinner
import android.content.pm.PackageManager
import android.text.InputType
import android.widget.EditText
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
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.TreeMap
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Tabs: Day (steps, heart rate, stress, Body Battery, SpO₂, breathing, skin temperature), Sleep (stages, score,
 * HRV, skin temperature), Trends (7 or 30 days), Activities (list and detail) and Band
 * (battery, find my band, log). Connects and syncs on open.
 */
class MainActivity : Activity(), CirqaLink.Callback {

    private enum class Tab { DAY, SLEEP, TRENDS, ACTIVITIES, LOG, CHARTS, BAND }

    private lateinit var outDir: File
    private lateinit var link: CirqaLink
    private lateinit var journal: Journal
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
    /** Start (Unix s) of the high-stress stretch open in detail on the Day tab, or null. */
    private var openEpisode: Long? = null
    private val logLines = ArrayDeque<String>()
    /** Passive location fixes: Unix second to latitude, longitude, accuracy (m). Used to place stress. */
    private var locations = TreeMap<Long, DoubleArray>()
    /** Places you've named, saved as "lat,lon,name" lines. */
    private var namedPlaces: List<Place>
        get() = prefs.getString("places", "").orEmpty().lines().mapNotNull { line ->
            val p = line.split(",", limit = 3)
            if (p.size < 3) null else Place(p[0].toDoubleOrNull() ?: return@mapNotNull null, p[1].toDoubleOrNull() ?: return@mapNotNull null, p[2])
        }
        set(v) = prefs.edit().putString("places", v.joinToString("\n") { "${it.lat},${it.lon},${it.name}" }).apply()
    /** Trends range: one of [TREND_PRESETS] or "Custom" ([customFrom]..[customTo]). */
    private var trendPreset = "7d"
    private var customFrom: LocalDate = LocalDate.now().minusDays(29)
    private var customTo: LocalDate = LocalDate.now()
    /** The Log topic open on its own page, or null for the topic list. */
    private var openTopic: String? = null
    private val prefs by lazy { getSharedPreferences("cirqa", MODE_PRIVATE) }
    private var stepGoal: Int
        get() = prefs.getInt("stepGoal", 10000)
        set(v) = prefs.edit().putInt("stepGoal", v).apply()
    private var battery: String? = null
    private var finding = false
    /** True while the app is on screen; live heart rate streams only then. */
    private var onScreen = false
    private var liveHr: String? = null
    private var liveHrView: TextView? = null

    private val zone = ZoneId.systemDefault()
    private val dateFormat = DateTimeFormatter.ofPattern("EEE, MMM d", Locale.US)
    private val timeFormat = DateTimeFormatter.ofPattern("h:mm a", Locale.US).withZone(zone)
    private val pad by lazy { dp(16) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        outDir = File(getExternalFilesDir(null), "band").apply { mkdirs() }
        link = Band.link(this)
        Band.listener = this
        Band.lastBattery?.let { (level, status, hours) -> onBattery(level, status, hours) }
        journal = Journal(outDir.parentFile!!).apply { load() }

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
        statusView = TextView(this).apply { textSize = 13f; text = Band.lastStatus ?: "Not connected" }
        header.addView(statusView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(Button(this).apply { text = "Sync"; setOnClickListener { connectOrSync() } })
        root.addView(header)

        val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(8), 0, dp(8), 0) }
        val tabList = listOf(Tab.DAY to "Day", Tab.SLEEP to "Sleep", Tab.TRENDS to "Trends", Tab.ACTIVITIES to "Activity",
            Tab.LOG to "Log", Tab.CHARTS to "Charts", Tab.BAND to "Band")
        for ((t, label) in tabList) {
            val b = Button(this).apply {
                text = label
                isAllCaps = false
                textSize = 11f
                setPadding(0, paddingTop, 0, paddingBottom)
                setOnClickListener {
                    tab = t
                    openActivity = null
                    openEpisode = null
                    openTopic = null
                    render()
                    scroll.scrollTo(0, 0)
                }
            }
            tabButtons[t] = b
            tabs.addView(b, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, dp(8), pad, pad) }
        scroll = ScrollView(this).apply { addView(content) }
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(tabs) // tab bar along the bottom
        setContentView(root)

        render()
        LocationLog.start(this)
        reload()
        connectOrSync()
    }

    override fun onResume() {
        super.onResume()
        onScreen = true
        link.liveHeartRate(true)
    }

    override fun onPause() {
        onScreen = false
        link.liveHeartRate(false)
        liveHr = null
        liveHrView?.text = liveHrText()
        super.onPause()
    }

    private fun liveHrText() = "Heart rate now: ${liveHr ?: "–"}"

    override fun onHeartRate(bpm: Int, resting: Int?) {
        liveHr = "$bpm bpm" + (resting?.let { " (resting $it)" } ?: "")
        liveHrView?.text = liveHrText()
    }

    override fun onDestroy() {
        if (Band.listener === this) Band.listener = null // BandService keeps the link open
        worker.shutdown()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ band link

    private fun connectOrSync() {
        val needed = arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        if (needed.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) {
            // An open link syncs now; otherwise onConnected() syncs once the service has connected.
            if (link.isReady) link.sync() else BandService.start(this)
        } else {
            // Notifications ride along for battery alerts; declining them doesn't block the band.
            requestPermissions(needed + Manifest.permission.POST_NOTIFICATIONS, REQUEST_PERMISSIONS)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }
        when (requestCode) {
            REQUEST_PERMISSIONS ->
                if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED &&
                    checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED) {
                    BandService.start(this)
                } else {
                    onStatus("Bluetooth permission is needed to talk to the band")
                }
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

    override fun onConnected() {
        if (onScreen) link.liveHeartRate(true)
        link.sync()
        if (!BandService.isAssociated(this)) BandService.associate(this, REQUEST_ASSOCIATE, ::onStatus)
    }

    @Deprecated("Activity result for the companion device dialog")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_ASSOCIATE) return
        if (resultCode == RESULT_OK) BandService.observePresence(this, ::onStatus)
        else onStatus("Band not set up as a companion device; background reconnects may be less reliable")
    }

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
        liveHrView = null
        synchronized(data) {
            when (tab) {
                Tab.DAY -> openEpisode?.let { renderEpisode(it) } ?: renderDay()
                Tab.SLEEP -> renderSleep()
                Tab.TRENDS -> renderTrends()
                Tab.ACTIVITIES -> openActivity?.let { renderActivity(it) } ?: renderActivities()
                Tab.LOG -> renderJournal()
                Tab.CHARTS -> renderCustomCharts()
                Tab.BAND -> renderBand()
            }
        }
    }

    private fun renderDay() {
        liveHrView = TextView(this).apply {
            text = liveHrText()
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(0xFFE57373.toInt())
            setPadding(0, 0, 0, dp(4))
        }.also { content.addView(it) }
        content.addView(navRow(day.format(dateFormat), { day = day.minusDays(1); render() },
            if (day < LocalDate.now()) ({ day = day.plusDays(1); render() }) else null,
            { pickDate(day) { day = it; render() } }))
        val (x0, x1) = data.dayWindow(day)
        fun TreeMap<Long, Float>.inDay() = subMap(x0, x1)

        val stepSeries = data.deltas("steps", x0, x1)
        val steps = stepSeries.values.sum()

        val dials = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun dial(fraction: Float?, value: String, label: String, color: Int, onTap: (() -> Unit)?) =
            dials.addView(DialView(this).apply {
                this.fraction = fraction
                this.value = value
                this.label = label
                this.color = color
                if (onTap != null) setOnClickListener { onTap() }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val sleepScore = data.nights[day]?.score
        dial(sleepScore?.let { it / 100f }, sleepScore?.toString() ?: "–", "Sleep", SCORE_COLOR) {
            tab = Tab.SLEEP
            nightDate = day
            render()
            scroll.scrollTo(0, 0)
        }
        val batteryHigh = data.bodyBattery.inDay().values.maxOrNull()
        dial(batteryHigh?.let { it / 100f }, batteryHigh?.roundToInt()?.toString() ?: "–", "Body Battery high", 0xFF4FC3F7.toInt(), null)
        dial(steps / stepGoal, "%,d".format(steps.roundToInt()), "Steps of ${"%,d".format(stepGoal)}", 0xFF81C784.toInt(), null)
        content.addView(dials)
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
        for (n in data.naps.subMap(data.dayStart(day), data.dayStart(day.plusDays(1))).values) {
            lines += "Nap: ${timeFormat.format(Instant.ofEpochSecond(n.start))}, ${hm(n.end - n.start)}" + (n.feedback?.let { " ($it)" } ?: "")
        }
        content.addView(body(lines.joinToString("\n")))

        val hourly = TreeMap<Long, Float>()
        // Each value ends at its time, so a value at 3:00 belongs to the 2:00 clock hour.
        for ((t, v) in stepSeries) {
            val offset = zone.rules.getOffset(Instant.ofEpochSecond(t)).totalSeconds
            hourly.merge(t - 1 - Math.floorMod(t - 1 + offset, 3600L), v, Float::plus)
        }
        val hr = data.heartRate.inDay().values
        addOrdered("day", listOf(
            chart("Steps per hour · ${"%,d".format(steps.roundToInt())} total", ChartView.Kind.BARS, hourly, x0, x1, 0xFF81C784.toInt(), yMin = 0f, unit = " steps"),
            chart("Heart rate (bpm)" + avgHigh(hr), ChartView.Kind.LINE, data.heartRate, x0, x1, 0xFFE57373.toInt(), unit = " bpm"),
            chart("Stress" + avgHigh(stress), ChartView.Kind.LINE, data.stress, x0, x1, 0xFFFFB74D.toInt(), 0f, 100f, gap = 600),
            chart("Body Battery" + (if (battery.isEmpty()) "" else " · high ${battery.max().roundToInt()}, low ${battery.min().roundToInt()}"),
                ChartView.Kind.LINE, data.bodyBattery, x0, x1, 0xFF4FC3F7.toInt(), 0f, 100f, gap = 600),
            chart("SpO₂ (%)" + (if (spo2.isEmpty()) "" else " · avg ${spo2.average().roundToInt()}, low ${spo2.min().roundToInt()}"),
                ChartView.Kind.LINE, data.spo2, x0, x1, 0xFFBA68C8.toInt(), gap = 600, unit = "%"),
            chart("Breathing (breaths/min)" + (if (breathing.isEmpty()) "" else " · avg ${"%.1f".format(breathing.average())}"),
                ChartView.Kind.LINE, data.respiration, x0, x1, 0xFF4DB6AC.toInt(), gap = 600, unit = " breaths/min"),
            skinTempChart(x0, x1),
        ))

        val (episodes, _) = StressPlaces.analyze(data.stress, locations, namedPlaces, x0, x1)
        content.addView(section("Stress map"))
        val map = StressMap.create(this, locations, data.stress, episodes, x0, x1) { e -> openStressDetail(e.start) }
        if (map == null) {
            content.addView(body("No location recorded this day"))
        } else {
            content.addView(map, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(320)))
            content.addView(TextView(this).apply {
                text = "Route color: blue rest · yellow low · orange medium · red high (76+) · gray no reading. Pins: high stress."
                textSize = 11f
                setTextColor(0xFF808080.toInt())
                setPadding(0, dp(4), 0, 0)
            })
        }
        content.addView(section("High stress (76+)"))
        if (episodes.isEmpty()) content.addView(body("None"))
        for (e in episodes) {
            content.addView(infoRow(timeFormat.format(Instant.ofEpochSecond(e.start)),
                "${stretchLength(e)}, average ${e.average.roundToInt()}, peak ${e.peak.roundToInt()}\n" +
                    (e.place?.label() ?: "location unknown")).apply { setOnClickListener { openStressDetail(e.start) } })
        }
        entriesSection("Log", day)
    }

    private fun stretchLength(e: StressEpisode) = if (e.end - e.start < 60) "one reading" else hm(e.end - e.start)

    private fun openStressDetail(start: Long) {
        openEpisode = start
        render()
        scroll.scrollTo(0, 0)
    }

    /** One high-stress stretch: where, how high, and every reading from an hour before to an hour after (stretch shaded). */
    private fun renderEpisode(start: Long) {
        val (x0, x1) = data.dayWindow(day)
        val e = StressPlaces.analyze(data.stress, locations, namedPlaces, x0, x1).first.firstOrNull { it.start == start }
        content.addView(Button(this).apply {
            text = "‹ ${day.format(dateFormat)}"
            isAllCaps = false
            setOnClickListener { openEpisode = null; render() }
        })
        if (e == null) {
            content.addView(body("This stretch is no longer in the data"))
            return
        }
        content.addView(body("High stress at ${timeFormat.format(Instant.ofEpochSecond(e.start))}" +
            (if (e.end > e.start) "–${timeFormat.format(Instant.ofEpochSecond(e.end))}" else "") +
            "\n${stretchLength(e)}, average ${e.average.roundToInt()}, peak ${e.peak.roundToInt()}"))
        val place = e.place
        if (place != null) {
            content.addView(infoRow("Place", place.label() + "\nTap to name it").apply { setOnClickListener { namePlace(place) } })
        } else {
            content.addView(infoRow("Place", "location unknown"))
        }
        val a = e.start - 3600
        val b = e.end + 3600
        val shade = listOf(e.start to maxOf(e.end, e.start + 60))
        val steps = TreeMap(data.deltas("steps", a, b))
        listOf(
            chart("Stress", ChartView.Kind.LINE, data.stress, a, b, 0xFFFFB74D.toInt(), 0f, 100f, gap = 600),
            chart("Heart rate (bpm)", ChartView.Kind.LINE, data.heartRate, a, b, 0xFFE57373.toInt(), unit = " bpm"),
            chart("Body Battery", ChartView.Kind.LINE, data.bodyBattery, a, b, 0xFF4FC3F7.toInt(), 0f, 100f, gap = 600),
            chart("Steps", ChartView.Kind.BARS, steps, a, b, 0xFF81C784.toInt(), yMin = 0f, unit = " steps").apply { barSec = 60 },
            chart("Breathing (breaths/min)", ChartView.Kind.LINE, data.respiration, a, b, 0xFF4DB6AC.toInt(), gap = 600, unit = " breaths/min"),
            chart("SpO₂ (%)", ChartView.Kind.LINE, data.spo2, a, b, 0xFFBA68C8.toInt(), gap = 600, unit = "%"),
        ).forEach {
            it.spans = shade
            content.addView(it)
        }
    }

    /** Lets you name (or rename) a place; the name is matched to fixes within [StressPlaces.RADIUS_M]. */
    private fun namePlace(place: Place) {
        val input = EditText(this).apply { setText(place.name.orEmpty()); hint = "e.g. Office" }
        AlertDialog.Builder(this)
            .setTitle("Name this place")
            .setMessage("%.4f, %.4f".format(place.lat, place.lon))
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val name = input.text.toString().replace("\n", " ").trim()
                val others = namedPlaces.filter { StressPlaces.distanceM(it.lat, it.lon, place.lat, place.lon) > 1.0 }
                namedPlaces = if (name.isEmpty()) others else others + Place(place.lat, place.lon, name)
                render()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun renderSleep() {
        // A night is keyed by the date you woke up; it's labelled by the evening before.
        val date = nightDate ?: LocalDate.now()
        val earlier = data.nights.lowerKey(date)
        val later = data.nights.higherKey(date)
        content.addView(navRow("Night of ${date.minusDays(1).format(dateFormat)}",
            earlier?.let { { nightDate = it; render() } }, later?.let { { nightDate = it; render() } },
            { pickDate(date.minusDays(1)) { nightDate = it.plusDays(1); render() } }))
        val night = data.nights[date]
        if (night == null) {
            content.addView(body("No sleep recorded this night"))
            return
        }

        val stageTotals = LongArray(5)
        val stages = night.stages.entries.toList()
        for ((i, e) in stages.withIndex()) {
            val end = stages.getOrNull(i + 1)?.key ?: night.end
            if (e.value in stageTotals.indices) stageTotals[e.value] += (end - e.key).coerceAtLeast(0)
        }
        val asleep = stageTotals[2] + stageTotals[3] + stageTotals[4]
        val restorative = stageTotals[3] + stageTotals[4]

        val dials = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun dial(fraction: Float?, value: String, label: String, detail: String, color: Int) =
            dials.addView(DialView(this).apply {
                this.fraction = fraction
                this.value = value
                this.label = label
                this.detail = detail
                this.color = color
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        dial(night.score?.let { it / 100f }, night.score?.toString() ?: "–", "Sleep",
            if (night.end > night.start) hm(night.end - night.start) else "", SCORE_COLOR)
        val batteryStart = batteryAt(night.start)
        val batteryEnd = batteryAt(night.end)
        dial(batteryEnd?.let { it / 100f },
            if (batteryStart != null && batteryEnd != null) "%+d".format((batteryEnd - batteryStart).roundToInt()) else "–",
            "Body Battery",
            if (batteryStart != null && batteryEnd != null) "${batteryStart.roundToInt()} → ${batteryEnd.roundToInt()}" else "",
            0xFF4FC3F7.toInt())
        val restorativeShare = if (asleep > 0) restorative.toFloat() / asleep else null
        dial(restorativeShare, restorativeShare?.let { "${(it * 100).roundToInt()}%" } ?: "–", "Restorative", "deep + REM", DEEP_COLOR)
        content.addView(dials)
        if (night.end > night.start) {
            content.addView(body("${timeFormat.format(Instant.ofEpochSecond(night.start))} – ${timeFormat.format(Instant.ofEpochSecond(night.end))}" +
                ", asleep ${hm(asleep)}").apply { gravity = Gravity.CENTER })
        }

        val stageMap = TreeMap<Long, Float>().apply { night.stages.forEach { (t, v) -> put(t, v.toFloat()) } }
        content.addView(chart("Sleep stages", ChartView.Kind.STAGES, stageMap, night.start, night.end.coerceAtLeast(night.start + 1), 0))
        content.addView(stageSplit(stageTotals))

        content.addView(section("Stages"))
        content.addView(scoreRow("Deep", hm(stageTotals[3]), night.deepScore, DEEP_COLOR))
        content.addView(scoreRow("Light", hm(stageTotals[2]), night.lightScore, ChartView.STAGE_COLORS[2]))
        content.addView(scoreRow("REM", hm(stageTotals[4]), night.remScore, ChartView.STAGE_COLORS[4]))
        content.addView(scoreRow("Awake", hm(stageTotals[1]), night.awakeTimeScore, ChartView.STAGE_COLORS[1]))

        content.addView(section("Scores"))
        content.addView(scoreRow("Quality", "", night.qualityScore, SCORE_COLOR))
        content.addView(scoreRow("Recovery", "", night.recoveryScore, SCORE_COLOR))
        content.addView(scoreRow("Duration", "", night.durationScore, SCORE_COLOR))
        content.addView(scoreRow("Awakenings", night.awakenings?.let { "$it time" + (if (it == 1) "" else "s") } ?: "", night.awakeningsScore, SCORE_COLOR))
        content.addView(scoreRow("Interruptions", "", night.interruptionsScore, SCORE_COLOR))
        content.addView(scoreRow("Restlessness", "", night.restlessnessScore, SCORE_COLOR))


        night.disruption?.let { d ->
            val rated = night.disruptionPeriods.filterValues { it != "none" }
                .map { (t, s) -> "$s until ${timeFormat.format(Instant.ofEpochSecond(t))}" }
            content.addView(section("Disruption"))
            content.addView(infoRow("Overnight", d + (if (rated.isEmpty()) "" else "\n" + rated.joinToString("\n"))))
        }

        val naps = data.naps.subMap(data.dayStart(date), data.dayStart(date.plusDays(1))).values
        if (naps.isNotEmpty()) {
            content.addView(section("Naps that day"))
            for (n in naps) {
                content.addView(infoRow("${timeFormat.format(Instant.ofEpochSecond(n.start))}",
                    "${hm(n.end - n.start)}" + (n.feedback?.let { ", $it" } ?: "")))
            }
        }

        entriesSection("Logged the day before", date.minusDays(1))

        val x0 = night.start
        val x1 = night.end.coerceAtLeast(x0 + 1)
        val charts = ArrayList<ChartView>()
        charts += chart("Body Battery", ChartView.Kind.LINE, data.bodyBattery, x0, x1, 0xFF4FC3F7.toInt(), 0f, 100f, gap = 600)
        val hrvStats = listOfNotNull(
            night.hrvLastNight?.let { "avg ${it.roundToInt()}" },
            night.hrvWeekly?.let { "7-day ${it.roundToInt()}" },
            night.hrvStatus,
            if (night.hrvBaselineLow != null && night.hrvBaselineHigh != null)
                "shaded: balanced ${night.hrvBaselineLow!!.roundToInt()}–${night.hrvBaselineHigh!!.roundToInt()}" else null,
        )
        charts += chart("HRV (ms, 5-minute values)" + (if (hrvStats.isEmpty()) "" else " · " + hrvStats.joinToString(", ")),
            ChartView.Kind.LINE, night.hrv, x0, x1, 0xFF4FC3F7.toInt(), gap = 900, unit = " ms").apply {
            if (night.hrvBaselineLow != null && night.hrvBaselineHigh != null) band = night.hrvBaselineLow!! to night.hrvBaselineHigh!!
        }
        charts += chart("Heart rate (bpm)" + avgHigh(data.heartRate.subMap(x0, x1).values, low = true),
            ChartView.Kind.LINE, data.heartRate, x0, x1, 0xFFE57373.toInt(), unit = " bpm")
        val o2 = overnightSpo2(night.start, night.end)
        charts += chart("SpO₂ (%)" + (o2?.let { (avg, low, below) -> " · avg ${avg.roundToInt()}, low ${low.roundToInt()}, below 90 for ${hm(below)}" } ?: ""),
            ChartView.Kind.LINE, data.spo2, x0, x1, 0xFFBA68C8.toInt(), gap = 600, unit = "%")
        val breathing = data.respiration.subMap(x0, x1).values
        charts += chart("Breathing (breaths/min)" + (if (breathing.isEmpty()) "" else " · avg ${"%.1f".format(breathing.average())}, low ${"%.1f".format(breathing.min())}"),
            ChartView.Kind.LINE, data.respiration, x0, x1, 0xFF4DB6AC.toInt(), gap = 600, unit = " breaths/min")
        val stress = data.stress.subMap(x0, x1).values
        charts += chart("Stress" + (night.avgStress?.let { " · avg ${it.roundToInt()}" + (if (stress.isEmpty()) "" else ", high ${stress.max().roundToInt()}") }
            ?: avgHigh(stress)), ChartView.Kind.LINE, data.stress, x0, x1, 0xFFFFB74D.toInt(), 0f, 100f, gap = 600)
        val skin = listOfNotNull(
            night.skinTempNightly?.let { "${"%.1f".format(toF(it))} °F" },
            night.skinTempDeviation?.let { "${"%+.1f".format(it * 1.8f)} vs usual" + (night.skinTempBaseline?.let { b -> " ${"%.1f".format(toF(b))}" } ?: "") },
            night.skinTemp7DayDeviation?.let { "7-day ${"%+.1f".format(it * 1.8f)}" },
        )
        charts += skinTempChart(x0, x1, if (skin.isEmpty()) "" else " · " + skin.joinToString(", "))
        addOrdered("sleep", charts)
    }

    /**
     * Adds [charts] in your saved order for [page] (charts not yet ordered keep their default place
     * after the ordered ones). Hold a chart, then drag it to a new place; the page scrolls when the
     * finger nears the top or bottom.
     */
    private fun addOrdered(page: String, charts: List<ChartView>) {
        fun key(c: ChartView) = c.title.substringBefore(" · ")
        val saved = prefs.getString("order.$page", "").orEmpty().lines().filter { it.isNotEmpty() }
        val sorted = charts.withIndex().sortedBy { (i, c) -> saved.indexOf(key(c)).let { if (it < 0) saved.size + i else it } }.map { it.value }
        content.addView(TextView(this).apply {
            text = "Hold a chart, then drag to move it"
            textSize = 11f
            setTextColor(0xFF808080.toInt())
            setPadding(0, dp(12), 0, 0)
        })
        for ((i, c) in sorted.withIndex()) {
            var startRawY = 0f
            var startScroll = 0
            var lastRawY = 0f
            var target = i
            var autoScroll = 0
            fun update(rawY: Float) {
                lastRawY = rawY
                val dy = rawY - startRawY + (scroll.scrollY - startScroll)
                c.translationY = dy
                val center = c.top + c.height / 2f + dy
                target = sorted.withIndex().count { (j, v) -> j != i && v.top + v.height / 2f < center }
                // Make room: charts between the old and new place shift by the dragged chart's height.
                for ((j, v) in sorted.withIndex()) {
                    if (j == i) continue
                    v.translationY = when {
                        j in (i + 1)..target -> -c.height.toFloat()
                        j in target until i -> c.height.toFloat()
                        else -> 0f
                    }
                }
            }
            val scroller = object : Runnable {
                override fun run() {
                    if (autoScroll == 0) return
                    scroll.scrollBy(0, autoScroll)
                    update(lastRawY)
                    scroll.postOnAnimation(this)
                }
            }
            c.onDragStart = { rawY ->
                startRawY = rawY
                startScroll = scroll.scrollY
                target = i
                c.elevation = dp(8).toFloat()
                c.setBackgroundColor(0xFF2A2F33.toInt())
            }
            c.onDragMove = { rawY ->
                update(rawY)
                val loc = IntArray(2).also { scroll.getLocationOnScreen(it) }
                val edge = dp(72)
                val wanted = when {
                    rawY < loc[1] + edge -> -dp(14)
                    rawY > loc[1] + scroll.height - edge -> dp(14)
                    else -> 0
                }
                if (wanted != 0 && autoScroll == 0) { autoScroll = wanted; scroll.postOnAnimation(scroller) } else autoScroll = wanted
            }
            c.onDragEnd = {
                autoScroll = 0
                val keys = sorted.map { key(it) }.toMutableList()
                keys.add(target, keys.removeAt(i))
                prefs.edit().putString("order.$page", keys.joinToString("\n")).apply()
                render()
            }
            content.addView(c)
        }
    }

    /** Per-minute skin temperature change in °F, as the band reports it; [stats] is appended to the title. */
    private fun skinTempChart(x0: Long, x1: Long, stats: String = ""): ChartView {
        val f = TreeMap<Long, Float>()
        data.skinTemp.subMap(x0, x1).forEach { (t, c) -> f[t] = c * 1.8f }
        return chart("Skin temperature change (°F)$stats", ChartView.Kind.LINE, f, x0, x1, 0xFFFF8A65.toInt(), gap = 600, unit = " °F")
    }

    private fun toF(c: Float) = c * 1.8f + 32f

    /** " · avg X, high Y" (or low instead of high) for a chart title; empty when there's no data. */
    private fun avgHigh(values: Collection<Float>, low: Boolean = false) = if (values.isEmpty()) "" else
        " · avg ${values.average().roundToInt()}, " + if (low) "low ${values.min().roundToInt()}" else "high ${values.max().roundToInt()}"

    /** Body Battery at [t]: the last reading in the 30 minutes before, else the first in the 30 minutes after. */
    private fun batteryAt(t: Long): Float? {
        data.bodyBattery.floorEntry(t)?.takeIf { t - it.key <= 1800 }?.let { return it.value }
        return data.bodyBattery.ceilingEntry(t)?.takeIf { it.key - t <= 1800 }?.value
    }

    /** One bar split by each stage's share of the night, with times and percentages underneath. */
    private fun stageSplit(totals: LongArray): View {
        val order = listOf(3 to DEEP_COLOR, 2 to ChartView.STAGE_COLORS[2], 4 to ChartView.STAGE_COLORS[4], 1 to ChartView.STAGE_COLORS[1])
        val sum = order.sumOf { totals[it.first] }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, dp(6), 0, dp(4)) }
        if (sum <= 0) return box
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((stage, color) in order) {
            if (totals[stage] <= 0) continue
            bar.addView(View(this).apply { setBackgroundColor(color) },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, totals[stage].toFloat()))
        }
        box.addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(14)))
        val legend = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(4), 0, 0) }
        for ((stage, color) in order) {
            legend.addView(TextView(this).apply {
                text = "${BandData.SLEEP_STAGES[stage]}\n${hm(totals[stage])} · ${(totals[stage] * 100f / sum).roundToInt()}%"
                textSize = 12f
                setTextColor(color)
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        box.addView(legend)
        return box
    }

    /** SpO₂ between [from] and [to]: average, lowest, and seconds below 90% (each reading counts until the next, up to 10 minutes). */
    private fun overnightSpo2(from: Long, to: Long): Triple<Double, Float, Long>? {
        val readings = data.spo2.subMap(from, to).entries.toList()
        if (readings.isEmpty()) return null
        var below = 0L
        for ((i, e) in readings.withIndex()) {
            if (e.value >= 90f) continue
            val next = readings.getOrNull(i + 1)?.key ?: continue
            below += minOf(next - e.key, 600L)
        }
        return Triple(readings.map { it.value }.average(), readings.minOf { it.value }, below)
    }

    private fun section(title: String) = TextView(this).apply {
        text = title.uppercase(Locale.US)
        textSize = 12f
        letterSpacing = 0.08f
        setTypeface(null, Typeface.BOLD)
        setTextColor(0xFF9E9E9E.toInt())
        setPadding(0, dp(14), 0, dp(4))
    }

    /** Label, detail text, then a 0-100 bar with the score; without a score, just label and detail. */
    private fun scoreRow(label: String, detail: String, score: Int?, color: Int, big: Boolean = false): View {
        val size = if (big) 18f else 15f
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(if (big) 8 else 4), 0, dp(if (big) 8 else 4))
        }
        fun cell(text: String, weight: Float, gravity: Int = Gravity.START) = row.addView(TextView(this).apply {
            this.text = text
            textSize = if (text == label) size else 13f
            this.gravity = gravity
            if (big && text == label) setTypeface(null, Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight))
        cell(label, 0.28f)
        cell(detail, 0.30f)
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val s = score?.coerceIn(0, 100)
        if (s != null) {
            bar.addView(View(this).apply { setBackgroundColor(color) }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, s.toFloat()))
            bar.addView(View(this).apply { setBackgroundColor(0xFF333333.toInt()) },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, (100 - s).toFloat()))
        }
        row.addView(bar, LinearLayout.LayoutParams(0, dp(if (big) 12 else 8), 0.32f))
        row.addView(TextView(this).apply {
            text = score?.toString() ?: ""
            textSize = size
            gravity = Gravity.END
            if (big) setTypeface(null, Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.10f))
        return row
    }

    /** Label on the left, value text filling the rest. */
    private fun infoRow(label: String, value: String): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(4), 0, dp(4)) }
        row.addView(TextView(this).apply { text = label; textSize = 15f }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.28f))
        row.addView(TextView(this).apply { text = value; textSize = 13f; setLineSpacing(0f, 1.15f) },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.72f))
        return row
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

    /** One Trends chart: daily values per date, plus optional extra lines on the same axes. */
    private class TrendChart(
        val title: String, val kind: ChartView.Kind, val color: Int, val daily: TreeMap<LocalDate, Float>,
        val yMin: Float? = null, val yMax: Float? = null, val unit: String = "", val name: String = "",
        val extra: List<Triple<String, TreeMap<LocalDate, Float>, Int>> = emptyList(), val band: Pair<Float, Float>? = null,
    )

    /** The selected Trends range, oldest day first. */
    private fun trendRange(): Pair<LocalDate, LocalDate> {
        val today = LocalDate.now()
        return when (trendPreset) {
            "7d" -> today.minusDays(6) to today
            "30d" -> today.minusDays(29) to today
            "90d" -> today.minusDays(89) to today
            "6m" -> today.minusMonths(6).plusDays(1) to today
            "1y" -> today.minusYears(1).plusDays(1) to today
            "All" -> (earliestData() ?: today.minusDays(6)) to today
            else -> customFrom to customTo
        }
    }

    private fun earliestData(): LocalDate? = listOfNotNull(
        data.nights.keys.firstOrNull(), data.restingHr.keys.firstOrNull(),
        data.heartRate.keys.firstOrNull()?.let { data.localDate(it) },
        data.activities.keys.firstOrNull()?.let { data.localDate(it) },
    ).minOrNull()

    /**
     * Every daily measurement over [days], by name (see [METRICS]). Overnight measurements are keyed
     * by the date you woke up.
     */
    private fun dailyMetrics(days: List<LocalDate>): Map<String, TreeMap<LocalDate, Float>> {
        val steps = TreeMap<LocalDate, Float>()
        val stress = TreeMap<LocalDate, Float>()
        val batteryHigh = TreeMap<LocalDate, Float>()
        val resting = TreeMap<LocalDate, Float>()
        val sleepScore = TreeMap<LocalDate, Float>()
        val sleepHours = TreeMap<LocalDate, Float>()
        val hrv = TreeMap<LocalDate, Float>()
        val deepScore = TreeMap<LocalDate, Float>()
        val lightScore = TreeMap<LocalDate, Float>()
        val remScore = TreeMap<LocalDate, Float>()
        val spo2Avg = TreeMap<LocalDate, Float>()
        val spo2Low = TreeMap<LocalDate, Float>()
        val breathingAvg = TreeMap<LocalDate, Float>()
        val skinNightly = TreeMap<LocalDate, Float>()
        val skinUsual = TreeMap<LocalDate, Float>()
        val skinDeviation = TreeMap<LocalDate, Float>()
        for (d in days) {
            val (from, to) = data.dayWindow(d)
            data.deltas("steps", from, to).values.sum().takeIf { it > 0 }?.let { steps[d] = it }
            data.stress.subMap(from, to).values.takeIf { it.isNotEmpty() }?.let { stress[d] = it.average().toFloat() }
            data.bodyBattery.subMap(from, to).values.maxOrNull()?.let { batteryHigh[d] = it }
            data.restingHr[d]?.let { resting[d] = it.toFloat() }
            data.nights[d]?.let { n ->
                n.score?.let { sleepScore[d] = it.toFloat() }
                if (n.end > n.start) sleepHours[d] = (n.end - n.start) / 3600f
                n.hrvLastNight?.let { hrv[d] = it }
                n.deepScore?.let { deepScore[d] = it.toFloat() }
                n.lightScore?.let { lightScore[d] = it.toFloat() }
                n.remScore?.let { remScore[d] = it.toFloat() }
                if (n.end > n.start) {
                    overnightSpo2(n.start, n.end)?.let { (a, low, _) -> spo2Avg[d] = a.toFloat(); spo2Low[d] = low }
                    data.respiration.subMap(n.start, n.end).values.takeIf { it.isNotEmpty() }?.let { breathingAvg[d] = it.average().toFloat() }
                }
                n.skinTempNightly?.let { skinNightly[d] = toF(it) }
                n.skinTempBaseline?.let { skinUsual[d] = toF(it) }
                n.skinTempDeviation?.let { skinDeviation[d] = it * 1.8f }
            }
        }
        return linkedMapOf(
            M_SLEEP_SCORE to sleepScore, M_SLEEP_HOURS to sleepHours, M_DEEP to deepScore, M_LIGHT to lightScore, M_REM to remScore,
            M_HRV to hrv, M_RESTING to resting, M_STRESS to stress, M_BATTERY to batteryHigh, M_STEPS to steps,
            M_SPO2 to spo2Avg, M_SPO2_LOW to spo2Low, M_BREATHING to breathingAvg,
            M_SKIN to skinNightly, M_SKIN_USUAL to skinUsual, M_SKIN_CHANGE to skinDeviation,
        )
    }

    /** Every Trends chart over [days]. */
    private fun trendCharts(days: List<LocalDate>): List<TrendChart> {
        val m = dailyMetrics(days)
        val steps = m.getValue(M_STEPS)
        val stress = m.getValue(M_STRESS)
        val batteryHigh = m.getValue(M_BATTERY)
        val resting = m.getValue(M_RESTING)
        val sleepScore = m.getValue(M_SLEEP_SCORE)
        val sleepHours = m.getValue(M_SLEEP_HOURS)
        val hrv = m.getValue(M_HRV)
        val deepScore = m.getValue(M_DEEP)
        val lightScore = m.getValue(M_LIGHT)
        val remScore = m.getValue(M_REM)
        val spo2Avg = m.getValue(M_SPO2)
        val spo2Low = m.getValue(M_SPO2_LOW)
        val breathingAvg = m.getValue(M_BREATHING)
        val skinNightly = m.getValue(M_SKIN)
        val skinUsual = m.getValue(M_SKIN_USUAL)
        val skinDeviation = m.getValue(M_SKIN_CHANGE)
        val stageColors = ChartView.STAGE_COLORS
        val latest = data.nights.values.lastOrNull { it.hrvBaselineLow != null && it.hrvBaselineHigh != null }
        val bars = ChartView.Kind.BARS
        val line = ChartView.Kind.LINE
        return listOf(
            TrendChart(TREND_STEPS, bars, 0xFF81C784.toInt(), steps, yMin = 0f, unit = " steps"),
            TrendChart("Sleep (hours)", bars, 0xFF64B5F6.toInt(), sleepHours, yMin = 0f, unit = " h"),
            TrendChart("Sleep score", bars, SCORE_COLOR, sleepScore, 0f, 100f),
            TrendChart("Stage scores: deep, light, REM", line, DEEP_COLOR, deepScore, 0f, 100f, name = "Deep",
                extra = listOf(Triple("Light", lightScore, stageColors[2]), Triple("REM", remScore, stageColors[4]))),
            TrendChart("HRV, nightly average (ms); shaded: your balanced range", line, 0xFF4FC3F7.toInt(), hrv, unit = " ms",
                band = latest?.let { it.hrvBaselineLow!! to it.hrvBaselineHigh!! }),
            TrendChart("Resting heart rate (bpm)", line, 0xFFE57373.toInt(), resting, unit = " bpm"),
            TrendChart("Average stress", bars, 0xFFFFB74D.toInt(), stress, 0f, 100f),
            TrendChart(TREND_BATTERY, line, 0xFF4FC3F7.toInt(), batteryHigh, 0f, 100f),
            TrendChart("SpO₂ while asleep: average, lowest (%)", line, 0xFFBA68C8.toInt(), spo2Avg, unit = "%", name = "Avg",
                extra = listOf(Triple("Low", spo2Low, 0xFFF48FB1.toInt()))),
            TrendChart("Breathing while asleep, average (breaths/min)", line, 0xFF4DB6AC.toInt(), breathingAvg),
            TrendChart("Skin temperature, nightly (°F)", line, 0xFFFF8A65.toInt(), skinNightly, unit = " °F"),
            TrendChart("Usual skin temperature (°F)", line, 0xFFFFAB91.toInt(), skinUsual, unit = " °F"),
            TrendChart("Skin temperature, change from usual (°F)", line, 0xFFFF8A65.toInt(), skinDeviation, unit = " °F"),
        )
    }

    /** Daily values as chart points, or weekly averages (weeks start Monday) when [weekly]. */
    private fun trendPoints(daily: TreeMap<LocalDate, Float>, kind: ChartView.Kind, weekly: Boolean): TreeMap<Long, Float> {
        val out = TreeMap<Long, Float>()
        if (!weekly) {
            for ((d, v) in daily) out[data.dayStart(d) + if (kind == ChartView.Kind.BARS) 0 else 12 * 3600] = v
            return out
        }
        for ((week, values) in daily.entries.groupBy { it.key.with(DayOfWeek.MONDAY) }) {
            out[data.dayStart(week) + if (kind == ChartView.Kind.BARS) 0 else 84 * 3600] = values.map { it.value }.average().toFloat()
        }
        return out
    }

    /** Range buttons, then every chart. */
    private fun renderTrends() {
        rangeControls()
        val (from, to) = trendRange()

        val days = generateSequence(from) { it.plusDays(1) }.takeWhile { it <= to }.toList()
        val weekly = days.size > 90
        val x0 = data.dayStart(from)
        val x1 = data.dayStart(to.plusDays(1))
        val charts = trendCharts(days)
        renderTrendCharts(charts, weekly, x0, x1)
    }

    /** Range preset buttons and the custom date button; shared by Trends and Charts. */
    private fun rangeControls() {
        val presets = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (p in TREND_PRESETS) {
            presets.addView(Button(this).apply {
                text = p
                isAllCaps = false
                textSize = 12f
                setPadding(0, paddingTop, 0, paddingBottom)
                setTypeface(null, if (trendPreset == p) Typeface.BOLD else Typeface.NORMAL)
                setOnClickListener { trendPreset = p; render() }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        content.addView(presets)
        val (from, to) = trendRange()
        val shortDate = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US)
        content.addView(Button(this).apply {
            text = (if (trendPreset == "Custom") "Custom: " else "Pick dates: ") + "${from.format(shortDate)} – ${to.format(shortDate)} ▾"
            isAllCaps = false
            setTypeface(null, if (trendPreset == "Custom") Typeface.BOLD else Typeface.NORMAL)
            setOnClickListener {
                pickDate(from) { start ->
                    pickDate(maxOf(to, start), min = start) { end ->
                        customFrom = start
                        customTo = end
                        trendPreset = "Custom"
                        render()
                    }
                }
            }
        })
    }

    private fun renderTrendCharts(charts: List<TrendChart>, weekly: Boolean, x0: Long, x1: Long) {
        val barSec = if (weekly) 7 * 86400L else 86400L
        if (weekly) content.addView(body("Over 90 days: charts show weekly averages; headings use daily values"))
        val views = ArrayList<ChartView>()
        for (c in charts) {
            val values = c.daily.values
            // Headings carry the averages.
            val stats = when {
                values.isEmpty() -> ""
                c.extra.isNotEmpty() -> " · " + (listOf(c.name to c.daily) + c.extra.map { it.first to it.second })
                    .filter { it.second.isNotEmpty() }.joinToString(", ") { (n, d) -> "$n avg ${fmt(d.values.average().toFloat())}" }
                else -> " · avg ${fmt(values.average().toFloat())}"
            }
            views += chart(c.title + stats, c.kind, trendPoints(c.daily, c.kind, weekly), x0, x1, c.color, c.yMin, c.yMax, gap = 2 * barSec, unit = c.unit).apply {
                this.barSec = barSec
                name = c.name
                extra = c.extra.map { (n, d, col) -> ChartView.Series(n, trendPoints(d, c.kind, weekly), col) }
                band = c.band
            }
        }
        addOrdered("trends", views)

        run {
            val (episodes, places) = StressPlaces.analyze(data.stress, locations, namedPlaces, x0, x1)
            content.addView(section("Stress by place"))
            val overall = data.stress.subMap(x0, x1).values.takeIf { it.isNotEmpty() }?.average()
            content.addView(body(if (episodes.isEmpty()) "No high-stress stretches in this period"
                else "${episodes.size} high-stress stretches" + (overall?.let { ", overall average stress ${it.roundToInt()}" } ?: "") +
                    (episodes.count { it.place == null }.takeIf { it > 0 }?.let { "\n$it with no location" } ?: "") +
                    "\nTap a place to name it."))
            for (p in places.take(10)) {
                content.addView(infoRow(p.label(),
                    "high stress ${hm(p.highStressSec)} in ${p.episodes} stretch" + (if (p.episodes == 1) "" else "es") +
                        (p.averageStress?.let { "\naverage stress here ${it.roundToInt()}" } ?: "")).apply { setOnClickListener { namePlace(p) } })
            }
        }
    }

    private fun fmt(v: Float) = if (abs(v) >= 100) "%,d".format(v.roundToInt()) else "%.1f".format(v)

    // ------------------------------------------------------------------ log entries

    /** When an entry happened, e.g. "8:30 AM", "All day" or "Dec 1 – Dec 7". */
    private fun entryWhen(e: Entry): String {
        val short = DateTimeFormatter.ofPattern("MMM d", Locale.US)
        return when {
            !e.allDay -> timeFormat.format(Instant.ofEpochSecond(e.time))
            e.startDate == e.endDate -> "All day"
            else -> "${e.startDate.format(short)} – ${e.endDate.format(short)}"
        }
    }

    private fun entryDetail(e: Entry) = listOfNotNull(entryWhen(e), e.number?.let { fmtNumber(it) }, e.text).joinToString(" · ")

    private fun fmtNumber(v: Double) = if (v == Math.floor(v) && abs(v) < 1e9) v.toLong().toString() else "%.2f".format(v).trimEnd('0').trimEnd('.')

    /** Entries that fall on [date], as tappable rows, with an add button. */
    private fun entriesSection(title: String, date: LocalDate) {
        content.addView(section(title))
        val list = journal.entries.filter { it.covers(date, zone) }.sortedBy { if (it.allDay) 0L else it.time }
        if (list.isEmpty()) content.addView(body("Nothing logged"))
        for (e in list) content.addView(infoRow(e.name, entryDetail(e)).apply { setOnClickListener { editEntry(e, date) } })
        content.addView(Button(this).apply {
            text = "+ Add entry"
            isAllCaps = false
            setOnClickListener { editEntry(null, date) }
        })
    }

    private fun entryDate(e: Entry) = if (e.allDay) e.startDate else data.localDate(e.time)

    /** Newest first. */
    private fun entryOrder(e: Entry) = if (e.allDay) data.dayStart(e.startDate) else e.time

    /** Topics, then recent entries; or one topic's entries when [openTopic] is set. */
    private fun renderJournal() {
        val topic = openTopic
        if (topic != null) {
            content.addView(Button(this).apply {
                text = "‹ All topics"
                isAllCaps = false
                setOnClickListener { openTopic = null; render() }
            })
            content.addView(TextView(this).apply { text = topic; textSize = 20f; setTypeface(null, Typeface.BOLD) })
            content.addView(Button(this).apply {
                text = "+ Add $topic entry"
                isAllCaps = false
                setOnClickListener { editEntry(null, LocalDate.now(), topic) }
            })
            val list = journal.named(topic).sortedByDescending { entryOrder(it) }
            if (list.isEmpty()) content.addView(body("No entries"))
            for (e in list) {
                content.addView(infoRow(entryDate(e).format(dateFormat), entryDetail(e)).apply { setOnClickListener { editEntry(e, entryDate(e)) } })
            }
            return
        }
        content.addView(Button(this).apply {
            text = "+ New entry"
            isAllCaps = false
            setOnClickListener { editEntry(null, LocalDate.now()) }
        })
        if (journal.entries.isEmpty()) {
            content.addView(body("Nothing logged yet. An entry has a topic (e.g. Coffee, Vitamin D, Period, Vacation), a moment or " +
                "whole days, and an optional number and words. Chart topics against your measurements on the Charts tab."))
            return
        }
        content.addView(section("Topics"))
        for (name in journal.names().sortedBy { it.lowercase() }) {
            val list = journal.named(name)
            val last = list.maxOf { entryDate(it) }
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            row.addView(infoRow(name, "${list.size} entr${if (list.size == 1) "y" else "ies"}, last ${last.format(dateFormat)}").apply {
                setOnClickListener { openTopic = name; render(); scroll.scrollTo(0, 0) }
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(Button(this).apply {
                text = "+"
                minWidth = 0
                minimumWidth = 0
                setOnClickListener { editEntry(null, LocalDate.now(), name) }
            })
            content.addView(row)
        }
        content.addView(section("Recent"))
        for (e in journal.entries.sortedByDescending { entryOrder(it) }.take(20)) {
            content.addView(infoRow(e.name, "${entryDate(e).format(dateFormat)} · ${entryDetail(e)}").apply { setOnClickListener { editEntry(e, entryDate(e)) } })
        }
    }

    /**
     * Add (when [existing] is null) or edit an entry; new entries start on [date] with topic [topic]
     * if given. Tapping the topic field lists every existing topic.
     */
    private fun editEntry(existing: Entry?, date: LocalDate, topic: String? = null) {
        var allDay = existing?.allDay ?: false
        var start = existing?.let { if (it.allDay) it.startDate else data.localDate(it.time) } ?: date
        var end = existing?.endDate ?: start
        var time = existing?.takeIf { !it.allDay }?.let { Instant.ofEpochSecond(it.time).atZone(zone).toLocalTime() }
            ?: java.time.LocalTime.now().withSecond(0).withNano(0)
        val shortDate = DateTimeFormatter.ofPattern("EEE, MMM d, yyyy", Locale.US)

        val form = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
        val topics = journal.names().sortedBy { it.lowercase() }
        val name = AutoCompleteTextView(this).apply {
            hint = if (topics.isEmpty()) "Topic (e.g. Coffee, Vitamin D, Period, Vacation)" else "Topic: tap to pick, or type a new one"
            setText(existing?.name ?: topic.orEmpty())
            threshold = 1
            setAdapter(ArrayAdapter(this@MainActivity, android.R.layout.simple_dropdown_item_1line, topics))
            // Show every topic on tap, not only after typing.
            setOnClickListener { if (topics.isNotEmpty()) showDropDown() }
            setOnFocusChangeListener { _, focused -> if (focused && topics.isNotEmpty() && text.isEmpty()) post { showDropDown() } }
        }
        form.addView(name)
        val kind = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val atTime = RadioButton(this).apply { text = "At a time"; id = View.generateViewId() }
        val wholeDay = RadioButton(this).apply { text = "All day"; id = View.generateViewId() }
        kind.addView(atTime)
        kind.addView(wholeDay)
        form.addView(kind)
        val startButton = Button(this).apply { isAllCaps = false }
        val timeButton = Button(this).apply { isAllCaps = false }
        val endButton = Button(this).apply { isAllCaps = false }
        fun refresh() {
            startButton.text = (if (allDay) "From " else "") + start.format(shortDate)
            timeButton.text = timeFormat.format(time.atDate(start).atZone(zone))
            endButton.text = "To " + end.format(shortDate)
            timeButton.visibility = if (allDay) View.GONE else View.VISIBLE
            endButton.visibility = if (allDay) View.VISIBLE else View.GONE
        }
        startButton.setOnClickListener { pickDate(start) { start = it; if (end < start) end = start; refresh() } }
        timeButton.setOnClickListener {
            TimePickerDialog(this, { _, h, m -> time = java.time.LocalTime.of(h, m); refresh() }, time.hour, time.minute, false).show()
        }
        endButton.setOnClickListener { pickDate(maxOf(end, start), min = start) { end = it; refresh() } }
        form.addView(startButton)
        form.addView(timeButton)
        form.addView(endButton)
        kind.check(if (allDay) wholeDay.id else atTime.id)
        kind.setOnCheckedChangeListener { _, checked -> allDay = checked == wholeDay.id; refresh() }
        val number = EditText(this).apply {
            hint = "Number (optional, e.g. 2 or 500)"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
            setText(existing?.number?.let { fmtNumber(it) }.orEmpty())
        }
        val words = EditText(this).apply {
            hint = "Words (optional, e.g. pasta, heavy, Denver)"
            setText(existing?.text.orEmpty())
        }
        form.addView(number)
        form.addView(words)
        refresh()

        val dialog = AlertDialog.Builder(this)
            .setTitle(if (existing == null) "Add entry" else "Edit entry")
            .setView(ScrollView(this).apply { addView(form) })
            .setPositiveButton("Save", null)
            .setNegativeButton("Cancel", null)
        if (existing != null) dialog.setNeutralButton("Delete") { _, _ ->
            AlertDialog.Builder(this)
                .setMessage("Delete \"${existing.name}\" (${entryDetail(existing)})?")
                .setPositiveButton("Delete") { _, _ -> journal.entries.remove(existing); journal.save(); render() }
                .setNegativeButton("Cancel", null)
                .show()
        }
        val shown = dialog.show()
        // Validates before closing, so a missing name doesn't lose what was typed.
        shown.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val n = name.text.toString().trim()
            if (n.isEmpty()) {
                name.error = "Needs a name"
                return@setOnClickListener
            }
            val num = number.text.toString().trim().takeIf { it.isNotEmpty() }?.toDoubleOrNull()
            if (number.text.isNotBlank() && num == null) {
                number.error = "Not a number"
                return@setOnClickListener
            }
            val txt = words.text.toString().trim().takeIf { it.isNotEmpty() }
            val t = time.atDate(start).atZone(zone).toEpochSecond()
            if (existing == null) {
                journal.entries += Entry(System.currentTimeMillis(), n, allDay, t, start, if (allDay) end else start, num, txt)
            } else {
                existing.name = n
                existing.allDay = allDay
                existing.time = t
                existing.startDate = start
                existing.endDate = if (allDay) end else start
                existing.number = num
                existing.text = txt
            }
            journal.save()
            shown.dismiss()
            render()
        }
    }

    // ------------------------------------------------------------------ your charts

    /** A series you can put on a chart axis: [key] is "time", "m:<name>" or "e:<entry name>". */
    private class SeriesDef(val key: String, val label: String, val hourly: Boolean, val daily: Boolean = true)

    /** Every series: time, measurements (per-minute ones can go hourly), then your entries. */
    private fun seriesCatalog(): List<SeriesDef> =
        listOf(SeriesDef("time", "Time", hourly = true)) +
            MINUTE_SERIES.map { SeriesDef("m:$it", it, hourly = true) } +
            METRICS.filter { it != M_STRESS && it != M_STEPS }.map { SeriesDef("m:$it", it, hourly = false) } +
            journal.names().map { SeriesDef("e:$it", "Log: $it", hourly = true) }

    private fun seriesLabel(key: String) = when {
        key == "time" -> "Time"
        key.startsWith("e:") -> key.removePrefix("e:")
        else -> key.removePrefix("m:")
    }

    /** A per-minute series as stored readings; skin temperature in °F change. */
    private fun minuteReadings(name: String): TreeMap<Long, Float>? = when (name) {
        S_HR -> data.heartRate
        S_STRESS -> data.stress
        S_BATTERY -> data.bodyBattery
        S_SPO2 -> data.spo2
        S_BREATHING -> data.respiration
        S_SKIN -> TreeMap<Long, Float>().apply { data.skinTemp.forEach { (t, c) -> put(t, c * 1.8f) } }
        else -> null
    }

    /** [name] over [from, to): average of readings, or total for steps; null without data. */
    private fun minuteValue(name: String, from: Long, to: Long, readings: TreeMap<Long, Float>?): Float? {
        if (name == S_STEPS) return data.deltas("steps", from, to).values.sum()
        val v = readings?.subMap(from, to)?.values ?: return null
        return if (v.isEmpty()) null else v.average().toFloat()
    }

    /** Your entry [name] on [date] (or within [from, to) when given): its numbers summed, else how many. 0 when none. */
    private fun entryValue(name: String, date: LocalDate, from: Long? = null, to: Long? = null): Float {
        val list = journal.named(name).filter { e ->
            if (from == null || to == null || e.allDay) e.covers(date, zone) else e.time in from until to
        }
        return if (list.any { it.number != null }) list.sumOf { it.number ?: 0.0 }.toFloat() else list.size.toFloat()
    }

    private fun renderCustomCharts() {
        rangeControls()
        content.addView(Button(this).apply {
            text = "+ Add chart"
            isAllCaps = false
            setOnClickListener { editChart(null) }
        })
        if (journal.charts.isEmpty()) {
            content.addView(body("Make your own charts: tick what goes on X and on Y. Tick several of each to overlay them; " +
                "each gets its own scale. Each point is a day of the range above, or an hour of one day."))
            return
        }
        val (from, to) = trendRange()
        val days = generateSequence(from) { it.plusDays(1) }.takeWhile { it <= to }.toList()
        val metrics = dailyMetrics(days + to.plusDays(1)) // one extra day for "the following day"
        for ((i, c) in journal.charts.withIndex()) {
            val header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(14), 0, 0) }
            header.addView(TextView(this).apply {
                text = c.ys.joinToString(", ") { seriesLabel(it) } + "  vs  " + c.xs.joinToString(", ") { seriesLabel(it) }
                textSize = 14f
                setTypeface(null, Typeface.BOLD)
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            fun small(label: String, onTap: () -> Unit) = header.addView(Button(this).apply {
                text = label
                isAllCaps = false
                textSize = 12f
                minWidth = 0
                minimumWidth = 0
                setOnClickListener { onTap() }
            })
            if (i > 0) small("▲") { journal.charts.add(i - 1, journal.charts.removeAt(i)); journal.save(); render() }
            small("Edit") { editChart(c) }
            small("✕") {
                AlertDialog.Builder(this).setMessage("Remove this chart?")
                    .setPositiveButton("Remove") { _, _ -> journal.charts.remove(c); journal.save(); render() }
                    .setNegativeButton("Cancel", null).show()
            }
            content.addView(header)
            renderCustomChart(c, days, metrics)
        }
    }

    /** Day shown by each hourly chart, by chart id; not saved. */
    private val chartDays = HashMap<Long, LocalDate>()

    private fun renderCustomChart(c: CustomChart, days: List<LocalDate>, metrics: Map<String, TreeMap<LocalDate, Float>>) {
        val rows = ArrayList<XYChartView.Obs>()
        val timeLabel: (Float) -> String
        if (c.hourly) {
            val day = chartDays[c.id] ?: LocalDate.now()
            content.addView(navRow(day.format(dateFormat), { chartDays[c.id] = day.minusDays(1); render() },
                if (day < LocalDate.now()) ({ chartDays[c.id] = day.plusDays(1); render() }) else null,
                { pickDate(day) { chartDays[c.id] = it; render() } }))
            val readings = (c.xs + c.ys).filter { it.startsWith("m:") }.associateWith { minuteReadings(it.removePrefix("m:")) }
            val start = data.dayStart(day)
            for (h in 0 until 24) {
                val from = start + h * 3600L
                val to = from + 3600
                fun value(key: String): Float? = when {
                    key == "time" -> h.toFloat()
                    key.startsWith("e:") -> entryValue(key.removePrefix("e:"), day, from, to)
                    else -> minuteValue(key.removePrefix("m:"), from, to, readings[key])
                }
                val xs = c.xs.map { value(it) }
                val ys = c.ys.map { value(it) }
                if (xs.any { it != null } && ys.any { it != null }) rows += XYChartView.Obs(timeFormat.format(Instant.ofEpochSecond(from)), xs, ys)
            }
            timeLabel = { h -> java.time.LocalTime.of(h.roundToInt().coerceIn(0, 23), 0).format(DateTimeFormatter.ofPattern("h a", Locale.US)).lowercase() }
        } else {
            val readings = (c.xs + c.ys).filter { it.startsWith("m:") }.associateWith { minuteReadings(it.removePrefix("m:")) }
            for (d in days) {
                fun value(key: String, date: LocalDate): Float? = when {
                    key == "time" -> date.toEpochDay().toFloat()
                    key.startsWith("e:") -> entryValue(key.removePrefix("e:"), date)
                    metrics.containsKey(key.removePrefix("m:")) -> metrics.getValue(key.removePrefix("m:"))[date]
                    else -> data.dayWindow(date).let { (f, t) -> minuteValue(key.removePrefix("m:"), f, t, readings[key]) }
                }
                val xs = c.xs.map { value(it, d) }
                val ys = c.ys.map { value(it, if (c.nextDay) d.plusDays(1) else d) }
                if (xs.any { it != null } && ys.any { it != null }) rows += XYChartView.Obs(d.format(dateFormat), xs, ys)
            }
            val md = DateTimeFormatter.ofPattern("M/d", Locale.US)
            timeLabel = { v -> LocalDate.ofEpochDay(v.roundToInt().toLong()).format(md) }
        }

        // Legend: each Y's color and range, each X's marker.
        val legend = android.text.SpannableStringBuilder()
        for ((j, key) in c.ys.withIndex()) {
            val values = rows.mapNotNull { it.y[j] }
            val start = legend.length
            legend.append("━ ")
            legend.setSpan(android.text.style.ForegroundColorSpan(XYChartView.COLORS[j % XYChartView.COLORS.size]), start, legend.length, 0)
            legend.append(seriesLabel(key) + (if (values.isEmpty()) " (no data)" else " ${fmt(values.min())}–${fmt(values.max())}") +
                (if (c.nextDay && !c.hourly) ", next day" else "") + "\n")
        }
        legend.append("X: " + c.xs.withIndex().joinToString("   ") { (i, k) -> "${XYChartView.SHAPES[i % 4]} ${seriesLabel(k)}" })
        content.addView(TextView(this).apply { text = legend; textSize = 12f; setPadding(0, dp(4), 0, dp(4)) })

        val readout = body("Touch a point to see its values")
        content.addView(XYChartView(this).apply {
            xNames = c.xs.map { seriesLabel(it) }
            xIsTime = c.xs.map { it == "time" }
            yNames = c.ys.map { seriesLabel(it) }
            this.rows = rows
            this.timeLabel = timeLabel
            onSelect = { o ->
                readout.text = o?.let {
                    it.label + "\n" + (c.xs.indices.mapNotNull { i -> if (c.xs[i] == "time") null else it.x[i]?.let { v -> "${seriesLabel(c.xs[i])} ${fmt(v)}" } } +
                        c.ys.indices.mapNotNull { j -> it.y[j]?.let { v -> "${seriesLabel(c.ys[j])} ${fmt(v)}" } }).joinToString(" · ")
                } ?: ""
            }
        })
        content.addView(readout)

        // How strongly each Y moves with each (non-time) X.
        val lines = ArrayList<String>()
        for ((i, xk) in c.xs.withIndex()) {
            if (xk == "time") continue
            for ((j, yk) in c.ys.withIndex()) {
                val pts = rows.mapNotNull { o -> val x = o.x[i] ?: return@mapNotNull null; val y = o.y[j] ?: return@mapNotNull null; x to y }
                val r = Stats.r(pts)
                lines += "${seriesLabel(yk)} vs ${seriesLabel(xk)}: " + (if (r == null) "not enough data" else
                    "r = ${"%.2f".format(r)} (" + when {
                        abs(r) < 0.1 -> "no link"
                        abs(r) < 0.3 -> "weak"
                        abs(r) < 0.5 -> "moderate"
                        else -> "strong"
                    } + (if (r >= 0.1) ", rise together" else if (r <= -0.1) ", one rises as the other falls" else "") + ")") +
                    ", ${pts.size} ${if (c.hourly) "hours" else "days"}" + if (pts.size in 1..9) " (few: treat as a hint)" else ""
            }
        }
        if (lines.isNotEmpty()) content.addView(body(lines.joinToString("\n")).apply { textSize = 12f })
    }

    /** Add (when [existing] is null) or edit one of your charts: tick X series and Y series. */
    private fun editChart(existing: CustomChart?) {
        val catalog = seriesCatalog()
        val form = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
        fun heading(t: String) = form.addView(TextView(this).apply { text = t; textSize = 15f; setTypeface(null, Typeface.BOLD); setPadding(0, dp(12), 0, dp(2)) })

        heading("Each point is")
        val mode = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        val byDay = RadioButton(this).apply { text = "A day (range)"; id = View.generateViewId() }
        val byHour = RadioButton(this).apply { text = "An hour of one day"; id = View.generateViewId() }
        mode.addView(byDay)
        mode.addView(byHour)
        form.addView(mode)

        val xSel = (existing?.xs ?: listOf("time")).toMutableList()
        val ySel = (existing?.ys ?: emptyList()).toMutableList()
        fun hourly() = mode.checkedRadioButtonId == byHour.id
        // Once-a-day measurements have no hourly values, so they're not offered by the hour.
        fun choices(includeTime: Boolean) = catalog.filter { (includeTime || it.key != "time") && (!hourly() || it.hourly) }

        /** A dropdown-style button; tapping opens the series list with checkboxes. */
        fun picker(title: String, selected: MutableList<String>, includeTime: Boolean): Button {
            val button = Button(this).apply { isAllCaps = false; gravity = Gravity.START or Gravity.CENTER_VERTICAL }
            fun label() {
                button.text = "$title: " + (if (selected.isEmpty()) "pick…" else selected.joinToString(", ") { seriesLabel(it) }) + "  ▾"
            }
            button.setOnClickListener {
                val list = choices(includeTime)
                val checked = BooleanArray(list.size) { list[it].key in selected }
                AlertDialog.Builder(this)
                    .setTitle("$title (tick one or more)")
                    .setMultiChoiceItems(list.map { it.label }.toTypedArray(), checked) { _, i, on -> checked[i] = on }
                    .setPositiveButton("Done") { _, _ ->
                        selected.clear()
                        list.forEachIndexed { i, s -> if (checked[i]) selected += s.key }
                        label()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            label()
            button.tag = Runnable { label() }
            return button
        }
        heading("Axes")
        val xButton = picker("X", xSel, includeTime = true)
        val yButton = picker("Y", ySel, includeTime = false)
        form.addView(xButton)
        form.addView(yButton)
        val nextDay = CheckBox(this).apply { text = "Pair each day's X with the next day's Y (for sleep: the night after)"; isChecked = existing?.nextDay ?: false }
        form.addView(nextDay)

        fun refresh() {
            // Drop picks that aren't available in this mode.
            val allowed = choices(true).map { it.key }.toSet()
            xSel.retainAll(allowed)
            ySel.retainAll(allowed)
            (xButton.tag as Runnable).run()
            (yButton.tag as Runnable).run()
            nextDay.visibility = if (hourly()) View.GONE else View.VISIBLE
        }
        mode.check(if (existing?.hourly == true) byHour.id else byDay.id)
        mode.setOnCheckedChangeListener { _, _ -> refresh() }
        refresh()

        val shown = AlertDialog.Builder(this)
            .setTitle(if (existing == null) "Add chart" else "Edit chart")
            .setView(ScrollView(this).apply { addView(form) })
            .setPositiveButton("Save", null)
            .setNegativeButton("Cancel", null)
            .show()
        shown.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val hourly = hourly()
            val xs = xSel.toList()
            val ys = ySel.toList()
            if (xs.isEmpty() || ys.isEmpty()) {
                android.widget.Toast.makeText(this, "Tick at least one X and one Y", android.widget.Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val next = !hourly && nextDay.isChecked
            if (existing == null) journal.charts += CustomChart(System.currentTimeMillis(), xs, ys, hourly, next)
            else {
                existing.xs = xs
                existing.ys = ys
                existing.hourly = hourly
                existing.nextDay = next
            }
            journal.save()
            shown.dismiss()
            render()
        }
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
        content.addView(section("This app's battery use (since last full charge)"))
        content.addView(body(AppUsage.summary(this).joinToString("\n")))
        content.addView(Button(this).apply {
            text = "Daily step goal: ${"%,d".format(stepGoal)}"
            isAllCaps = false
            setOnClickListener { editStepGoal() }
        })
        content.addView(body("Log").apply { setPadding(0, dp(16), 0, 0) })
        renderLog()
    }

    private fun editStepGoal() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(stepGoal.toString())
        }
        AlertDialog.Builder(this)
            .setTitle("Daily step goal")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                input.text.toString().toIntOrNull()?.takeIf { it > 0 }?.let { stepGoal = it }
                render()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun renderLog() {
        content.addView(TextView(this).apply {
            textSize = 11f
            setTextIsSelectable(true)
            text = logLines.reversed().joinToString("\n") // newest first, so it's visible under the buttons
        })
    }

    // -------------------------------------------------------------------- helpers

    /** ‹ label › with an optional calendar when the label is tapped. */
    private fun navRow(label: String, onPrevious: (() -> Unit)?, onNext: (() -> Unit)?, onPick: (() -> Unit)? = null): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        row.addView(Button(this).apply { text = "‹"; isEnabled = onPrevious != null; setOnClickListener { onPrevious?.invoke() } })
        row.addView(TextView(this).apply {
            text = if (onPick != null) "$label ▾" else label
            textSize = 17f
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(10))
            onPick?.let { p -> setOnClickListener { p() } }
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(Button(this).apply { text = "›"; isEnabled = onNext != null; setOnClickListener { onNext?.invoke() } })
        return row
    }

    /** Calendar dialog starting at [initial]; no dates after today. */
    private fun pickDate(initial: LocalDate, min: LocalDate? = null, onPicked: (LocalDate) -> Unit) {
        DatePickerDialog(this, { _, y, m, d -> onPicked(LocalDate.of(y, m + 1, d)) }, initial.year, initial.monthValue - 1, initial.dayOfMonth).apply {
            datePicker.maxDate = System.currentTimeMillis()
            min?.let { datePicker.minDate = data.dayStart(it) * 1000 }
        }.show()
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
        private const val REQUEST_ASSOCIATE = 4
        private const val MAX_LOG_LINES = 400
        private const val METERS_PER_MILE = 1609.344f
        private const val SCORE_COLOR = 0xFFB388FF.toInt()
        private const val TREND_STEPS = "Steps"
        private const val TREND_BATTERY = "Body Battery, daily high"
        private val TREND_PRESETS = listOf("7d", "30d", "90d", "6m", "1y", "All")
        private const val M_SLEEP_SCORE = "Sleep score"
        private const val M_SLEEP_HOURS = "Sleep hours"
        private const val M_DEEP = "Deep sleep score"
        private const val M_LIGHT = "Light sleep score"
        private const val M_REM = "REM sleep score"
        private const val M_HRV = "HRV, nightly (ms)"
        private const val M_RESTING = "Resting heart rate (bpm)"
        private const val M_STRESS = "Stress, daily average"
        private const val M_BATTERY = "Body Battery, daily high"
        private const val M_STEPS = "Steps"
        private const val M_SPO2 = "SpO₂ while asleep, average (%)"
        private const val M_SPO2_LOW = "SpO₂ while asleep, lowest (%)"
        private const val M_BREATHING = "Breathing while asleep (breaths/min)"
        private const val M_SKIN = "Skin temperature, nightly (°F)"
        private const val M_SKIN_USUAL = "Skin temperature, usual (°F)"
        private const val M_SKIN_CHANGE = "Skin temperature, change (°F)"
        /** Measurements you can chart, in menu order. */
        private val METRICS = listOf(M_SLEEP_SCORE, M_SLEEP_HOURS, M_DEEP, M_LIGHT, M_REM, M_HRV, M_RESTING, M_STRESS, M_BATTERY,
            M_STEPS, M_SPO2, M_SPO2_LOW, M_BREATHING, M_SKIN, M_SKIN_USUAL, M_SKIN_CHANGE)
        /** Measured overnight; for these, "the following day" means the night after. */
        private val NIGHT_METRICS = setOf(M_SLEEP_SCORE, M_SLEEP_HOURS, M_DEEP, M_LIGHT, M_REM, M_HRV, M_SPO2, M_SPO2_LOW,
            M_BREATHING, M_SKIN, M_SKIN_USUAL, M_SKIN_CHANGE)
        private const val S_HR = "Heart rate (bpm)"
        private const val S_STRESS = "Stress"
        private const val S_BATTERY = "Body Battery"
        private const val S_SPO2 = "SpO₂ (%)"
        private const val S_BREATHING = "Breathing (breaths/min)"
        private const val S_SKIN = "Skin temperature change (°F)"
        private const val S_STEPS = "Steps"
        /** Per-minute series: daily values are averages over the waking day (steps: totals), hourly the same per hour. */
        private val MINUTE_SERIES = listOf(S_HR, S_STRESS, S_BATTERY, S_SPO2, S_BREATHING, S_SKIN, S_STEPS)
        /** Lighter than the deep-sleep chart color so the bar shows on the dark background. */
        private const val DEEP_COLOR = 0xFF5C8DF0.toInt()
    }
}
