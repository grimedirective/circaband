/*  Copyright (C) 2026 the Cirqa app authors.
    Licensed under the GNU Affero General Public License v3 or later. See LICENSE. */
package com.cirqa.band

import java.util.TreeMap
import kotlin.math.cos
import kotlin.math.sqrt

/** A stretch of high stress: Unix seconds [start, end], average and peak stress, and where it happened. */
class StressEpisode(val start: Long, val end: Long, val average: Float, val peak: Float, val place: Place?)

/** A spot you spent time at; [name] is yours, or null until you name it. */
class Place(var lat: Double, var lon: Double, var name: String?) {
    var highStressSec = 0L
    var episodes = 0
    var stressSum = 0.0
    var stressCount = 0
    val averageStress get() = if (stressCount == 0) null else stressSum / stressCount
    fun label() = name ?: "%.4f, %.4f".format(lat, lon)
}

/**
 * Finds high-stress stretches (consecutive readings at or above [HIGH], any length) and matches them to
 * passive location fixes. Fixes within [RADIUS_M] of each other count as one place; [named] places
 * (your labels) are matched first.
 */
object StressPlaces {
    /** Garmin's "high" stress range starts at 76. */
    const val HIGH = 76f
    /** About 500 ft. */
    const val RADIUS_M = 150.0
    /** Readings further apart than this end a stretch. */
    private const val MAX_GAP_SEC = 300L
    /** A fix counts for a moment if it's within this many seconds of it. */
    private const val FIX_WINDOW_SEC = 900L

    fun episodes(stress: TreeMap<Long, Float>, from: Long, to: Long): List<Triple<Long, Long, List<Float>>> {
        val out = ArrayList<Triple<Long, Long, List<Float>>>()
        var start = -1L
        var last = -1L
        val values = ArrayList<Float>()
        fun close() {
            if (start >= 0) out += Triple(start, last, values.toList())
            start = -1L
            values.clear()
        }
        for ((t, v) in stress.subMap(from, to)) {
            if (v >= HIGH) {
                if (start >= 0 && t - last > MAX_GAP_SEC) close()
                if (start < 0) start = t
                last = t
                values += v
            } else {
                close()
            }
        }
        close()
        return out
    }

    /** The fix closest in time to [t], if one is within [FIX_WINDOW_SEC]. */
    fun locationAt(fixes: TreeMap<Long, DoubleArray>, t: Long): DoubleArray? {
        val before = fixes.floorEntry(t)
        val after = fixes.ceilingEntry(t)
        val best = listOfNotNull(before, after).minByOrNull { kotlin.math.abs(it.key - t) } ?: return null
        return if (kotlin.math.abs(best.key - t) <= FIX_WINDOW_SEC) best.value else null
    }

    fun distanceM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dy = (lat2 - lat1) * 111_320.0
        val dx = (lon2 - lon1) * 111_320.0 * cos(Math.toRadians((lat1 + lat2) / 2))
        return sqrt(dx * dx + dy * dy)
    }

    /**
     * High-stress stretches between [from] and [to] with their places, and every place involved with
     * its totals. Average stress at a place covers all readings taken there in the range.
     */
    fun analyze(
        stress: TreeMap<Long, Float>, fixes: TreeMap<Long, DoubleArray>, named: List<Place>, from: Long, to: Long,
    ): Pair<List<StressEpisode>, List<Place>> {
        val places = named.map { Place(it.lat, it.lon, it.name) }.toMutableList()
        fun placeFor(lat: Double, lon: Double, create: Boolean): Place? {
            places.minByOrNull { distanceM(lat, lon, it.lat, it.lon) }
                ?.takeIf { distanceM(lat, lon, it.lat, it.lon) <= RADIUS_M }?.let { return it }
            if (!create) return null
            return Place(lat, lon, null).also { places += it }
        }
        val episodes = episodes(stress, from, to).map { (s, e, values) ->
            // Median of the fixes during the stretch, or the nearest one in time.
            val during = fixes.subMap(s - FIX_WINDOW_SEC, e + FIX_WINDOW_SEC).values.toList()
            val loc = if (during.isNotEmpty()) doubleArrayOf(during.map { it[0] }.sorted()[during.size / 2], during.map { it[1] }.sorted()[during.size / 2])
            else locationAt(fixes, s)
            val place = loc?.let { placeFor(it[0], it[1], create = true) }
            place?.let { it.highStressSec += e - s; it.episodes++ }
            StressEpisode(s, e, values.average().toFloat(), values.max(), place)
        }
        val involved = places.filter { it.episodes > 0 }
        for ((t, v) in stress.subMap(from, to)) {
            val loc = locationAt(fixes, t) ?: continue
            val p = involved.minByOrNull { distanceM(loc[0], loc[1], it.lat, it.lon) } ?: continue
            if (distanceM(loc[0], loc[1], p.lat, p.lon) > RADIUS_M) continue
            p.stressSum += v
            p.stressCount++
        }
        return episodes to involved.sortedByDescending { it.highStressSec }
    }
}
