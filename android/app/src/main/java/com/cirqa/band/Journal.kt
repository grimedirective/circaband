/*  Copyright (C) 2026 the Cirqa app authors.
    Licensed under the GNU Affero General Public License v3 or later. See LICENSE. */
package com.cirqa.band

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Something you logged. Either a moment ([time], Unix seconds) or all day from [startDate] to
 * [endDate] inclusive. [number] and [text] are optional values to chart.
 */
class Entry(
    val id: Long,
    var name: String,
    var allDay: Boolean,
    var time: Long,
    var startDate: LocalDate,
    var endDate: LocalDate,
    var number: Double?,
    var text: String?,
) {
    /** Dates this entry falls on. */
    fun days(zone: ZoneId): List<LocalDate> =
        if (!allDay) listOf(Instant.ofEpochSecond(time).atZone(zone).toLocalDate())
        else generateSequence(startDate) { it.plusDays(1) }.takeWhile { it <= endDate }.toList()

    fun covers(date: LocalDate, zone: ZoneId) =
        if (allDay) date in startDate..endDate else Instant.ofEpochSecond(time).atZone(zone).toLocalDate() == date
}

/**
 * One of your charts. [xs] and [ys] are series keys: "time", "m:<measurement>" or "e:<entry name>".
 * Each point is a day of the selected range, or with [hourly] an hour of one day. With [nextDay]
 * (by day only), each day's X values are paired with the following day's Y (for sleep, the night after).
 */
class CustomChart(val id: Long, var xs: List<String>, var ys: List<String>, var hourly: Boolean, var nextDay: Boolean)

/** Your log entries and charts, saved as JSON next to the band files. */
class Journal(private val dir: File) {
    val entries = ArrayList<Entry>()
    val charts = ArrayList<CustomChart>()
    private val entriesFile get() = File(dir, "journal.json")
    private val chartsFile get() = File(dir, "charts.json")

    fun load() {
        entries.clear()
        charts.clear()
        if (entriesFile.exists()) {
            val a = JSONArray(entriesFile.readText())
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                entries += Entry(
                    o.getLong("id"), o.getString("name"), o.getBoolean("allDay"), o.optLong("time"),
                    LocalDate.parse(o.getString("startDate")), LocalDate.parse(o.getString("endDate")),
                    if (o.has("number")) o.getDouble("number") else null,
                    if (o.has("text")) o.getString("text") else null,
                )
            }
        }
        if (chartsFile.exists()) {
            val a = JSONArray(chartsFile.readText())
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                fun list(k: String) = o.getJSONArray(k).let { arr -> (0 until arr.length()).map { arr.getString(it) } }
                charts += if (o.has("xs")) {
                    CustomChart(o.getLong("id"), list("xs"), list("ys"), o.optBoolean("hourly"), o.optBoolean("nextDay"))
                } else {
                    // Earlier format: one X of a given kind and one measurement Y.
                    val ref = o.getString("xRef")
                    val x = when (o.getString("xKind")) { "date" -> "time"; "metric" -> "m:$ref"; else -> "e:$ref" }
                    CustomChart(o.getLong("id"), listOf(x), listOf("m:" + o.getString("y")), false, o.optBoolean("nextDay"))
                }
            }
        }
    }

    fun save() {
        val e = JSONArray()
        for (x in entries) {
            e.put(JSONObject().apply {
                put("id", x.id)
                put("name", x.name)
                put("allDay", x.allDay)
                put("time", x.time)
                put("startDate", x.startDate.toString())
                put("endDate", x.endDate.toString())
                x.number?.let { put("number", it) }
                x.text?.let { put("text", it) }
            })
        }
        entriesFile.writeText(e.toString(1))
        val c = JSONArray()
        for (x in charts) {
            c.put(JSONObject().apply {
                put("id", x.id)
                put("xs", JSONArray(x.xs))
                put("ys", JSONArray(x.ys))
                put("hourly", x.hourly)
                put("nextDay", x.nextDay)
            })
        }
        chartsFile.writeText(c.toString(1))
    }

    /** Entry names, most recently used first. */
    fun names(): List<String> = entries.sortedByDescending { it.id }.map { it.name }.distinctBy { it.lowercase() }

    fun named(name: String) = entries.filter { it.name.equals(name, ignoreCase = true) }
}
