/*  Copyright (C) 2026 the Cirqa app authors.
    Licensed under the GNU Affero General Public License v3 or later. See LICENSE. */
package com.cirqa.band

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.util.Log
import java.io.File
import java.util.Locale
import java.util.TreeMap

/**
 * Location log: Android hands us every fix it computes for other apps (passive), and [BandService]
 * asks for a balanced-power fix every 5 minutes. Fixes go to `location.csv` (unix seconds, latitude, longitude, accuracy m,
 * provider) in the app's files folder and never leave the phone.
 */
object LocationLog {
    private const val TAG = "CirqaLocation"

    fun file(context: Context) = File(context.getExternalFilesDir(null), "location.csv")

    fun hasPermission(context: Context) =
        context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED &&
            context.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** Registers (or re-registers) for passive fixes; they arrive in [LocationReceiver] even when the app is closed. */
    @SuppressLint("MissingPermission") // checked by hasPermission
    fun start(context: Context): Boolean {
        if (!hasPermission(context)) return false
        val manager = context.getSystemService(LocationManager::class.java)
        manager.requestLocationUpdates(LocationManager.PASSIVE_PROVIDER, 0L, 0f, pendingIntent(context))
        Log.i(TAG, "Passive location logging on")
        return true
    }

    private fun pendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context, 0, Intent(context, LocationReceiver::class.java).setAction(ACTION_FIX),
            // Mutable: the system adds the location to the intent.
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )

    fun append(context: Context, fixes: List<Location>) {
        if (fixes.isEmpty()) return
        val text = fixes.joinToString("") {
            String.format(Locale.US, "%d,%.6f,%.6f,%.0f,%s\n", it.time / 1000, it.latitude, it.longitude, it.accuracy, it.provider ?: "")
        }
        file(context).appendText(text)
    }

    /** Fixes by Unix second: latitude, longitude, accuracy (m). */
    fun read(context: Context): TreeMap<Long, DoubleArray> {
        val out = TreeMap<Long, DoubleArray>()
        val f = file(context)
        if (!f.exists()) return out
        f.forEachLine { line ->
            val p = line.split(',')
            if (p.size >= 4) {
                val t = p[0].toLongOrNull() ?: return@forEachLine
                out[t] = doubleArrayOf(p[1].toDouble(), p[2].toDouble(), p[3].toDouble())
            }
        }
        return out
    }

    const val ACTION_FIX = "com.cirqa.band.LOCATION_FIX"
}

/** Saves passive fixes, and turns logging back on after a reboot or app update. */
class LocationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> {
                LocationLog.start(context)
                BandService.startIfAssociated(context)
            }
            LocationLog.ACTION_FIX -> {
                val fixes = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableArrayListExtra(LocationManager.KEY_LOCATIONS, Location::class.java)
                        ?: listOfNotNull(intent.getParcelableExtra(LocationManager.KEY_LOCATION_CHANGED, Location::class.java))
                } else {
                    @Suppress("DEPRECATION")
                    listOfNotNull(intent.getParcelableExtra<Location>(LocationManager.KEY_LOCATION_CHANGED))
                }
                LocationLog.append(context, fixes)
            }
        }
    }
}
