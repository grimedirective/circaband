/*  Copyright (C) 2026 the Cirqa app authors.
    Licensed under the GNU Affero General Public License v3 or later. See LICENSE. */
package com.cirqa.band

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothManager
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothDeviceFilter
import android.companion.CompanionDeviceManager
import android.companion.CompanionDeviceService
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.os.health.SystemHealthManager
import android.os.health.UidHealthStats
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.io.File

/** The one band connection in the process, shared by [BandService] and [MainActivity] ([listener]). */
object Band : CirqaLink.Callback {
    var listener: CirqaLink.Callback? = null
    var lastStatus: String? = null
        private set
    /** Last battery report: level %, status, hours left. */
    var lastBattery: Triple<Int, String, Int?>? = null
        private set
    private var link: CirqaLink? = null
    private var watch: BatteryWatch? = null
    fun link(context: Context): CirqaLink = link ?: run {
        val app = context.applicationContext
        val out = File(app.getExternalFilesDir(null), "band").apply { mkdirs() }
        CirqaLink(app, out, this).also {
            link = it
            watch = BatteryWatch(app, it)
        }
    }

    override fun onStatus(text: String) {
        lastStatus = text
        listener?.onStatus(text)
    }
    override fun onLog(line: String) { listener?.onLog(line) }
    override fun onFileSaved(file: File) { listener?.onFileSaved(file) }
    override fun onSyncDone() { listener?.onSyncDone() }
    override fun onConnected() { listener?.onConnected() }
    override fun onHeartRate(bpm: Int, resting: Int?) { listener?.onHeartRate(bpm, resting) }
    override fun onFindStopped(byBand: Boolean) { listener?.onFindStopped(byBand) }
    override fun onBattery(level: Int, status: String, hoursLeft: Int?) {
        lastBattery = Triple(level, status, hoursLeft)
        watch?.onBattery(level, status)
        listener?.onBattery(level, status, hoursLeft)
    }
}

/**
 * Alerts once at each of [THRESHOLDS] as the band discharges: a 3-second buzz on the band
 * (find-my-band, then stop) and a phone notification. Resets when the band charges.
 */
class BatteryWatch(private val context: Context, private val link: CirqaLink) {
    private val prefs = context.getSharedPreferences("cirqa", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())

    fun onBattery(level: Int, status: String) {
        if (status == "charging" || status == "fully charged") {
            prefs.edit().remove(KEY_ALERTED).apply()
            return
        }
        // Lowest threshold already alerted this discharge; 101 = none yet.
        val alerted = prefs.getInt(KEY_ALERTED, 101)
        val crossed = THRESHOLDS.filter { level <= it && it < alerted }.minOrNull() ?: return
        prefs.edit().putInt(KEY_ALERTED, crossed).apply()
        notify(level)
        link.findBand(true)
        main.postDelayed({ link.findBand(false) }, BUZZ_MS)
    }

    @SuppressLint("MissingPermission") // without POST_NOTIFICATIONS Android drops it silently
    private fun notify(level: Int) {
        val n = Notification.Builder(context, BandService.CHANNEL_BATTERY)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle("Band battery $level%")
            .setContentText("Charge your Cirqa band soon")
            .setContentIntent(BandService.openApp(context))
            .setAutoCancel(true)
            .build()
        context.getSystemService(NotificationManager::class.java).notify(NOTIFY_BATTERY, n)
    }

    companion object {
        val THRESHOLDS = listOf(25, 20, 10, 5)
        private const val KEY_ALERTED = "batteryAlertedAt"
        private const val BUZZ_MS = 3000L
        private const val NOTIFY_BATTERY = 2
    }
}

object AppUsage {
    private const val GPS_SENSOR = "-10000" // BatteryStats' handle for GPS in the sensor timers

    /**
     * This app's own use since Android last reset its battery stats (usually the last full charge),
     * from [SystemHealthManager]. Power figures are Android's estimates; some phones report none.
     */
    fun summary(context: Context): List<String> {
        val s = context.getSystemService(SystemHealthManager::class.java).takeMyUidSnapshot()
        fun ms(key: Int) = if (s.hasMeasurement(key)) s.getMeasurement(key) else 0L
        fun mah(key: Int) = ms(key) / 3_600_000.0 // milliamp-milliseconds to mAh
        fun hours(v: Long) = "%.1f h".format(v / 3_600_000.0)
        val cpu = ms(UidHealthStats.MEASUREMENT_USER_CPU_TIME_MS) + ms(UidHealthStats.MEASUREMENT_SYSTEM_CPU_TIME_MS)
        val gps = if (s.hasTimers(UidHealthStats.TIMERS_SENSORS)) s.getTimers(UidHealthStats.TIMERS_SENSORS)[GPS_SENSOR]?.time ?: 0L else 0L
        val bt = ms(UidHealthStats.MEASUREMENT_BLUETOOTH_RX_MS) + ms(UidHealthStats.MEASUREMENT_BLUETOOTH_TX_MS)
        val power = mapOf(
            "CPU" to mah(UidHealthStats.MEASUREMENT_CPU_POWER_MAMS),
            "Bluetooth" to mah(UidHealthStats.MEASUREMENT_BLUETOOTH_POWER_MAMS),
            "Wi-Fi" to mah(UidHealthStats.MEASUREMENT_WIFI_POWER_MAMS),
            "Mobile data" to mah(UidHealthStats.MEASUREMENT_MOBILE_POWER_MAMS),
        )
        val lines = mutableListOf(
            "Time on battery covered: ${hours(ms(UidHealthStats.MEASUREMENT_REALTIME_BATTERY_MS))}",
            "CPU time: ${"%.1f".format(cpu / 60_000.0)} min",
            "GPS on for this app: ${hours(gps)}",
            "Bluetooth send/receive: ${"%.1f".format(bt / 60_000.0)} min",
        )
        lines += if (power.values.all { it == 0.0 }) "Power estimate: not reported by this phone"
        else "Power estimate: " + power.entries.joinToString(", ") { "${it.key} %.1f mAh".format(it.value) } +
            " (total %.1f mAh)".format(power.values.sum())
        return lines
    }
}

/** Keeps the band connected while the app is closed, so [BatteryWatch] sees battery changes. */
class BandService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val n = Notification.Builder(this, CHANNEL_SERVICE)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Watching band battery and location")
            .setContentIntent(openApp(this))
            .setOngoing(true)
            .build()
        val tracking = LocationLog.hasPermission(this)
        val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
            (if (tracking) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0)
        startForeground(NOTIFY_SERVICE, n, types)
        Band.link(this).start()
        if (tracking) startLocation()
        return START_STICKY
    }

    override fun onDestroy() {
        getSystemService(LocationManager::class.java).removeUpdates(locationListener)
        Band.link(this).stop()
        super.onDestroy()
    }

    // Own fixes; other apps' fixes still arrive through LocationLog's passive receiver.
    private val locationListener = LocationListener { LocationLog.append(this, listOf(it)) }

    @SuppressLint("MissingPermission") // checked by LocationLog.hasPermission
    private fun startLocation() {
        val request = LocationRequest.Builder(LOCATION_INTERVAL_MS)
            .setQuality(LocationRequest.QUALITY_BALANCED_POWER_ACCURACY)
            .build()
        val lm = getSystemService(LocationManager::class.java)
        lm.removeUpdates(locationListener)
        lm.requestLocationUpdates(LocationManager.FUSED_PROVIDER, request, mainExecutor, locationListener)
    }

    companion object {
        const val CHANNEL_SERVICE = "band"
        const val CHANNEL_BATTERY = "battery"
        private const val NOTIFY_SERVICE = 1
        private const val LOCATION_INTERVAL_MS = 5 * 60_000L

        /** Starts the service; needs BLUETOOTH_CONNECT (Android refuses a connected-device service without it). */
        fun start(context: Context) {
            if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) return
            createChannels(context)
            context.startForegroundService(Intent(context, BandService::class.java))
        }

        /** After boot or an app update: start only if the band was set up as a companion device. */
        fun startIfAssociated(context: Context) {
            if (isAssociated(context)) start(context)
        }

        fun openApp(context: Context): PendingIntent = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

        private fun createChannels(context: Context) {
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL_SERVICE, "Band connection", NotificationManager.IMPORTANCE_MIN))
            nm.createNotificationChannel(NotificationChannel(CHANNEL_BATTERY, "Band battery alerts", NotificationManager.IMPORTANCE_HIGH))
        }

        // ------------------------------------------------- companion device (CDM)

        @SuppressLint("MissingPermission")
        private fun bandAddress(context: Context): String? =
            context.getSystemService(BluetoothManager::class.java).adapter?.bondedDevices
                ?.firstOrNull { it.name == CirqaLink.DEVICE_NAME }?.address

        fun isAssociated(context: Context): Boolean {
            val cdm = context.getSystemService(CompanionDeviceManager::class.java)
            val address = bandAddress(context) ?: return false
            return if (Build.VERSION.SDK_INT >= 33) {
                cdm.myAssociations.any { it.deviceMacAddress?.toString().equals(address, ignoreCase = true) }
            } else {
                @Suppress("DEPRECATION")
                cdm.associations.any { it.equals(address, ignoreCase = true) }
            }
        }

        /** Shows Android's one-time "allow Cirqa to manage CIRQA Smart Band" dialog; the result comes to [activity]'s onActivityResult. */
        fun associate(activity: Activity, requestCode: Int, onError: (String) -> Unit) {
            val address = bandAddress(activity) ?: return onError("The band isn't paired yet")
            val request = AssociationRequest.Builder()
                .addDeviceFilter(BluetoothDeviceFilter.Builder().setAddress(address).build())
                .setSingleDevice(true)
                .build()
            val cb = object : CompanionDeviceManager.Callback() {
                override fun onAssociationPending(sender: IntentSender) = launch(sender)
                @Deprecated("Android 12 path")
                override fun onDeviceFound(sender: IntentSender) = launch(sender)
                private fun launch(sender: IntentSender) =
                    activity.startIntentSenderForResult(sender, requestCode, null, 0, 0, 0)
                override fun onFailure(error: CharSequence?) = onError("Companion setup failed: $error")
            }
            @Suppress("DEPRECATION")
            activity.getSystemService(CompanionDeviceManager::class.java).associate(request, cb, null)
        }

        /** Asks Android to wake [BandPresenceService] when the band comes in range. */
        fun observePresence(context: Context, onError: (String) -> Unit) {
            val address = bandAddress(context) ?: return
            try {
                @Suppress("DEPRECATION")
                context.getSystemService(CompanionDeviceManager::class.java).startObservingDevicePresence(address)
            } catch (e: Exception) {
                onError("Couldn't watch for the band: ${e.message}")
            }
        }
    }
}

/** Android binds this when the associated band comes in range; it (re)starts [BandService]. */
class BandPresenceService : CompanionDeviceService() {
    @Deprecated("Android 12 path")
    override fun onDeviceAppeared(address: String) = BandService.start(this)
    override fun onDeviceAppeared(associationInfo: AssociationInfo) = BandService.start(this)
}
