/*  Copyright (C) 2026 the Cirqa app authors.
    Licensed under the GNU Affero General Public License v3 or later. See LICENSE. */
package com.cirqa.band

import android.annotation.SuppressLint
import android.content.Context
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polyline
import java.io.File
import java.util.TreeMap
import kotlin.math.abs

/**
 * A day's route on an OpenStreetMap map, colored by the stress reading nearest in time, with a
 * marker per high-stress stretch. Only map tiles are downloaded; the route and stress stay on the phone.
 */
object StressMap {
    /** Readings further than this from a fix leave that stretch of route gray. */
    private const val STRESS_WINDOW_SEC = 600L
    /** Fixes further apart than this aren't joined by a line. */
    private const val MAX_JUMP_SEC = 1800L
    /** Route points closer together than this are thinned out. */
    private const val MIN_STEP_SEC = 60L

    const val NO_DATA = 0xFF9E9E9E.toInt()

    /** Garmin's ranges: rest 0-25, low 26-50, medium 51-75, high 76-100. */
    fun color(stress: Float?): Int = when {
        stress == null -> NO_DATA
        stress <= 25 -> 0xFF4FC3F7.toInt()
        stress <= 50 -> 0xFFFFE082.toInt()
        stress < StressPlaces.HIGH -> 0xFFFFA726.toInt()
        else -> 0xFFE53935.toInt()
    }

    private fun stressAt(stress: TreeMap<Long, Float>, t: Long): Float? {
        val near = listOfNotNull(stress.floorEntry(t), stress.ceilingEntry(t)).minByOrNull { abs(it.key - t) } ?: return null
        return if (abs(near.key - t) <= STRESS_WINDOW_SEC) near.value else null
    }

    @SuppressLint("ClickableViewAccessibility")
    fun create(
        context: Context, fixes: TreeMap<Long, DoubleArray>, stress: TreeMap<Long, Float>,
        episodes: List<StressEpisode>, from: Long, to: Long, onEpisode: (StressEpisode) -> Unit,
    ): MapView? {
        val route = ArrayList<Pair<Long, GeoPoint>>()
        for ((t, f) in fixes.subMap(from, to)) {
            if (route.isNotEmpty() && t - route.last().first < MIN_STEP_SEC) continue
            route += t to GeoPoint(f[0], f[1])
        }
        val marked = episodes.filter { it.place != null }
        if (route.isEmpty() && marked.isEmpty()) return null

        Configuration.getInstance().apply {
            userAgentValue = context.packageName // required by OpenStreetMap's tile policy
            osmdroidBasePath = File(context.cacheDir, "osmdroid")
            osmdroidTileCache = File(osmdroidBasePath, "tiles")
        }
        val map = MapView(context).apply {
            setTileSource(TileSourceFactory.MAPNIK)
            setMultiTouchControls(true)
            zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
            // Keep the page's ScrollView from stealing pans and pinches.
            setOnTouchListener { v, _ -> v.parent.requestDisallowInterceptTouchEvent(true); false }
        }

        // One polyline per run of the same color; a long gap between fixes starts a new run.
        var run = ArrayList<GeoPoint>()
        var runColor = 0
        fun flush() {
            if (run.size >= 2) map.overlays += Polyline(map).apply {
                setPoints(run)
                outlinePaint.color = runColor
                outlinePaint.strokeWidth = 10f
            }
        }
        for (i in 1 until route.size) {
            val (t0, p0) = route[i - 1]
            val (t1, p1) = route[i]
            if (t1 - t0 > MAX_JUMP_SEC) { flush(); run = ArrayList(); continue }
            val c = color(stressAt(stress, (t0 + t1) / 2))
            if (c != runColor || run.isEmpty()) {
                flush()
                run = arrayListOf(p0)
                runColor = c
            }
            run += p1
        }
        flush()

        for (e in marked) {
            val p = e.place!!
            map.overlays += Marker(map).apply {
                position = GeoPoint(p.lat, p.lon)
                setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
                setOnMarkerClickListener { _, _ -> onEpisode(e); true }
            }
        }

        val points = route.map { it.second } + marked.map { GeoPoint(it.place!!.lat, it.place.lon) }
        map.addOnFirstLayoutListener { _, _, _, _, _ ->
            val box = BoundingBox.fromGeoPointsSafe(points)
            if (box.latitudeSpan < 0.002 && box.longitudeSpanWithDateLine < 0.002) {
                map.controller.setZoom(16.0)
                map.controller.setCenter(box.centerWithDateLine)
            } else {
                map.zoomToBoundingBox(box, false, 48)
            }
        }
        return map
    }
}
