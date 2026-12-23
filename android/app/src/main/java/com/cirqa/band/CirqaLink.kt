/*  Copyright (C) 2026 the Cirqa app authors.
    Ported from Gadgetbridge (CommunicatorV2, GarminSupport, FileSyncServiceHandler,
    ProtocolBufferHandler, FileTransferHandler), Copyright (C) 2023-2026 the Gadgetbridge contributors.

    This program is free software: you can redistribute it and/or modify it under the terms of the
    GNU Affero General Public License as published by the Free Software Foundation, either version 3
    of the License, or (at your option) any later version. See LICENSE. */
package com.cirqa.band

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.ZoneId
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/**
 * Pairs with a Garmin Cirqa band, connects over BLE and downloads the files it stores.
 *
 * Layers, bottom up:
 *  - Multi-link (ML): every write and notification starts with a handle byte. Handle 0 manages
 *    services: close all, then register GFDI, and per file a file-transfer service.
 *    Services are opened in plain mode, not Garmin's reliable (MLR) mode.
 *  - GFDI messages ([Gfdi]), COBS-framed, on the GFDI handle.
 *  - Protobuf "Smart" messages ([PbWriter]) inside GFDI PROTOBUF_REQUEST / PROTOBUF_RESPONSE.
 *
 * Sync: download the legacy directory (Gadgetbridge does this so the band flushes its data),
 * list items with the protobuf file service, then pull each one through a file-transfer
 * service. The band sends each file zlib-compressed and closes the handle when it is done.
 * Files are saved to [outDir]; nothing is marked as synced or deleted on the band.
 *
 * Everything runs on the main thread; GATT callbacks are posted to [main].
 */
@SuppressLint("MissingPermission") // BandService only starts once BLUETOOTH_CONNECT is granted
class CirqaLink(private val context: Context, private val outDir: File, private val callback: Callback) {

    interface Callback {
        fun onStatus(text: String)
        fun onLog(line: String)
        fun onFileSaved(file: File)
        fun onSyncDone()
        /** Handshake finished; the link is ready for [sync], [requestBattery] and [findBand]. */
        fun onConnected()
        /** A live heart-rate reading ([liveHeartRate]); [resting] if the band sent one. */
        fun onHeartRate(bpm: Int, resting: Int?)
        /** Battery [level] in percent, [status] (e.g. "charging"), estimated [hoursLeft] if known. */
        fun onBattery(level: Int, status: String, hoursLeft: Int?)
        /** The band stopped vibrating for find-my-band ([byBand] = dismissed on the band). */
        fun onFindStopped(byBand: Boolean)
    }

    /** Model and firmware from the last handshake, e.g. "CIRQA Smart Band, firmware 4.20". */
    var bandInfo: String? = null
        private set

    private enum class Phase { IDLE, FILTER, DIRECTORY, LISTING, DOWNLOADING }

    /** A band item to pull. [ref] is its ItemReference, sent back as-is in the pull request. */
    private class Item(val ref: ByteArray, val uid: UUID, val typeName: String, val size: Long, val timeMs: Long?)

    private val adapter = context.getSystemService(BluetoothManager::class.java).adapter
    private val main = Handler(Looper.getMainLooper())

    private var running = false
    private var scanning = false
    private var receiverRegistered = false
    private var device: BluetoothDevice? = null
    private var gatt: BluetoothGatt? = null
    private var tx: BluetoothGattCharacteristic? = null
    private var writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
    private var maxWrite = 20
    private val ops = ArrayDeque<(BluetoothGatt) -> Unit>()
    private var opBusy = false
    private var newlyBonded = false

    private val serviceByHandle = HashMap<Int, Int>()
    private val handleByService = HashMap<Int, Int>()
    private val gfdiCobs = Gfdi.CobsDecoder()

    private var lastRequestId = 0
    private val protobufChunks = HashMap<Int, ByteArrayOutputStream>()

    private var ready = false
    val isReady get() = ready
    private var phase = Phase.IDLE
    private var dirSize = -1
    private var dirReceived = 0
    private var dirCrc = 0
    private val typeNames = HashMap<Int, String>()
    private val savedNames = HashSet<String>()
    private val queue = ArrayDeque<Item>()
    private var listed = 0
    private var total = 0
    private var saved = 0
    private var failed = 0
    private var current: Item? = null
    private var transferService = -1
    private var transferHandle = 0
    private var transferStarted = false
    private val transferData = ByteArrayOutputStream()

    fun start() {
        if (running) return
        running = true
        val filter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(bondReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(bondReceiver, filter)
        }
        receiverRegistered = true
        val bonded = adapter?.bondedDevices?.firstOrNull { it.name == DEVICE_NAME }
        if (bonded != null) connect(bonded, auto = false) else scan()
    }

    fun stop() {
        running = false
        stopScan()
        if (receiverRegistered) {
            context.unregisterReceiver(bondReceiver)
            receiverRegistered = false
        }
        gatt?.let {
            it.disconnect()
            it.close()
        }
        gatt = null
        resetLink()
        status("Stopped")
    }

    /** Downloads every item the band lists that isn't already in [outDir]. */
    fun sync() {
        if (!ready) {
            status("Not connected")
            return
        }
        if (phase != Phase.IDLE) return
        beginSync()
        requestDirectory()
    }

    /** Asks the band for its battery level; the answer arrives in [Callback.onBattery]. */
    fun requestBattery() {
        if (ready) sendSmart(PbWriter().msg(2, PbWriter()), "battery request", SMART_DEVICE_STATUS)
    }

    /** Starts the band vibrating for up to a minute so you can find it, or stops it. */
    fun findBand(start: Boolean) {
        if (!ready) {
            status("Not connected")
            return
        }
        val request = if (start) PbWriter().msg(1, PbWriter().varint(1, 60)) else PbWriter().msg(3, PbWriter())
        sendSmart(request, if (start) "find my band" else "stop find my band", SMART_FIND_MY_WATCH)
    }

    // ------------------------------------------------------- scanning and pairing

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            main.post {
                if (!scanning) return@post
                stopScan()
                val d = result.device
                if (d.bondState == BluetoothDevice.BOND_BONDED) {
                    connect(d, auto = false)
                } else {
                    device = d
                    newlyBonded = true
                    status("Pairing with ${d.address}… accept the Android pairing prompt")
                    d.createBond()
                }
            }
        }

        override fun onScanFailed(errorCode: Int) {
            main.post {
                scanning = false
                status("Scan failed (error $errorCode)")
            }
        }
    }

    private fun scan() {
        val scanner = adapter?.bluetoothLeScanner
        if (scanner == null) {
            status("Bluetooth is off")
            return
        }
        val filter = ScanFilter.Builder().setDeviceName(DEVICE_NAME).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanning = true
        scanner.startScan(listOf(filter), settings, scanCallback)
        status("Searching for \"$DEVICE_NAME\"… put the band in pairing mode")
    }

    private fun stopScan() {
        if (!scanning) return
        scanning = false
        adapter?.bluetoothLeScanner?.stopScan(scanCallback)
    }

    private val bondReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            val d = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            }
            if (d == null || d.address != device?.address || gatt != null) return
            when (intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)) {
                BluetoothDevice.BOND_BONDED -> connect(d, auto = false)
                BluetoothDevice.BOND_NONE -> status("Pairing failed or was declined")
            }
        }
    }

    // ----------------------------------------------------------------- connection

    private fun connect(d: BluetoothDevice, auto: Boolean) {
        device = d
        status(if (auto) "Waiting for the band to come back in range…" else "Connecting to ${d.address}…")
        gatt = d.connectGatt(context, auto, gattCallback, BluetoothDevice.TRANSPORT_LE)
    }

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, statusCode: Int, newState: Int) {
            main.post {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    status("Connected, setting up…")
                    g.requestMtu(515)
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    g.close()
                    if (gatt === g) gatt = null
                    resetLink()
                    log("Disconnected (status $statusCode)")
                    val d = device
                    if (running && d != null) connect(d, auto = true)
                }
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, statusCode: Int) {
            main.post {
                maxWrite = minOf(512, maxOf(23, mtu) - 3)
                log("MTU $mtu")
                g.discoverServices()
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, statusCode: Int) {
            main.post { setUp(g) }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, statusCode: Int) {
            main.post {
                if (statusCode != BluetoothGatt.GATT_SUCCESS) log("Enabling notifications failed (status $statusCode)")
                opDone()
            }
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, statusCode: Int) {
            main.post {
                if (statusCode != BluetoothGatt.GATT_SUCCESS) log("Write failed (status $statusCode)")
                opDone()
            }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            main.post { onNotify(value) }
        }

        @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION") // Android 12 path
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33) {
                val value = c.value ?: return
                main.post { onNotify(value) }
            }
        }
    }

    /** Finds the first ML characteristic pair (receive 281x / send 282x), subscribes and resets services. */
    private fun setUp(g: BluetoothGatt) {
        val service = g.getService(ML_SERVICE)
        for (i in ML_RX.indices) {
            val rx = service?.getCharacteristic(ML_RX[i]) ?: continue
            val send = service.getCharacteristic(ML_TX[i]) ?: continue
            tx = send
            writeType = if (send.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0) {
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            } else {
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            }
            log("Using ML characteristics ${rx.uuid} / ${send.uuid}")
            subscribe(rx)
            writeRaw(management(CLOSE_ALL_REQ, 0, 0))
            return
        }
        status("This device has no Garmin multi-link service")
        g.disconnect()
    }

    private fun resetLink() {
        clearOps()
        ready = false
        phase = Phase.IDLE
        serviceByHandle.clear()
        handleByService.clear()
        gfdiCobs.reset()
        protobufChunks.clear()
        queue.clear()
        current = null
        transferService = -1
    }

    // ------------------------------------------------------------- multi-link layer

    private fun onNotify(v: ByteArray) {
        if (v.isEmpty()) return
        val handle = v[0].toInt() and 0xFF
        if (handle == 0) {
            onManagement(v)
            return
        }
        val data = v.copyOfRange(1, v.size)
        val service = serviceByHandle[handle]
        when {
            service == SVC_GFDI -> gfdiCobs.feed(data, ::onGfdi) { log("Dropped a malformed GFDI frame") }
            service != null && service == transferService -> onTransferData(data)
            // Realtime HR (layout from Gadgetbridge): type, bpm, resting bpm, then ff ff.
            service == SVC_REALTIME_HR -> if (data.size >= 3) {
                val bpm = data[1].toInt() and 0xFF
                if (bpm > 0) callback.onHeartRate(bpm, (data[2].toInt() and 0xFF).takeIf { it > 0 })
            } else {
                log("Short live heart rate frame: ${brief(v)}")
            }
            else -> log("Data on unknown handle $handle: ${brief(v)}")
        }
    }

    private fun onManagement(v: ByteArray) {
        val bb = ByteBuffer.wrap(v).order(ByteOrder.LITTLE_ENDIAN)
        bb.position(1)
        val type = bb.get().toInt()
        val client = bb.long
        if (client != CLIENT_ID) {
            log("Ignoring handle message for client $client: ${brief(v)}")
            return
        }
        when (type) {
            REGISTER_ML_RESP -> {
                val service = bb.short.toInt() and 0xFFFF
                val result = bb.get().toInt() and 0xFF
                if (result != 0) {
                    log("Band refused service ${serviceName(service)} (status $result)")
                    if (service == transferService) transferFailed("the band refused the transfer service")
                    if (service == SVC_REALTIME_HR) status("Live heart rate: the band refused (status $result)")
                    return
                }
                val handle = bb.get().toInt() and 0xFF
                val reliable = bb.get().toInt() and 0xFF
                serviceByHandle[handle] = service
                handleByService[service] = handle
                log("Opened ${serviceName(service)} on handle $handle")
                if (reliable != 0) {
                    status("The band opened ${serviceName(service)} in reliable (MLR) mode, which this app doesn't support yet")
                    return
                }
                if (service == SVC_GFDI) {
                    gfdiCobs.reset()
                } else if (service == transferService) {
                    val th = transferHandle
                    writeRaw(byteArrayOf(handle.toByte(), 0, 0, th.toByte(), (th shr 8).toByte(), 0, 0))
                }
            }
            CLOSE_HANDLE_RESP -> {
                val service = bb.short.toInt() and 0xFFFF
                val handle = bb.get().toInt() and 0xFF
                serviceByHandle.remove(handle)
                handleByService.remove(service)
                log("Closed ${serviceName(service)} (handle $handle)")
                if (service == transferService) {
                    finishTransfer()
                } else if (service == SVC_GFDI) {
                    writeRaw(management(REGISTER_ML_REQ, SVC_GFDI, 0))
                }
            }
            CLOSE_ALL_RESP -> {
                serviceByHandle.clear()
                handleByService.clear()
                writeRaw(management(REGISTER_ML_REQ, SVC_GFDI, 0))
            }
            else -> log("Unhandled handle message: ${brief(v)}")
        }
    }

    /** A handle-0 request: type, our client id, service code and one more byte (mode or handle). */
    private fun management(type: Int, service: Int, extra: Int): ByteArray =
        ByteBuffer.allocate(13).order(ByteOrder.LITTLE_ENDIAN)
            .put(0).put(type.toByte()).putLong(CLIENT_ID).putShort(service.toShort()).put(extra.toByte())
            .array()

    /** Starts or stops the band streaming heart rate; readings arrive in [Callback.onHeartRate]. */
    fun liveHeartRate(enable: Boolean) {
        if (!ready) return
        val handle = handleByService[SVC_REALTIME_HR]
        if (enable && handle == null) writeRaw(management(REGISTER_ML_REQ, SVC_REALTIME_HR, 0))
        if (!enable && handle != null) writeRaw(management(CLOSE_HANDLE_REQ, SVC_REALTIME_HR, handle))
    }

    private fun serviceName(code: Int) = when (code) {
        SVC_GFDI -> "GFDI"
        SVC_REALTIME_HR -> "live heart rate"
        in FILE_TRANSFER_SERVICES -> "file transfer 0x${code.toString(16)}"
        else -> "service $code"
    }

    // ------------------------------------------------------------------ GFDI layer

    private fun send(msg: ByteArray, what: String) {
        val handle = handleByService[SVC_GFDI]
        if (handle == null) {
            log("GFDI is not open; dropped $what")
            return
        }
        val payload = Gfdi.cobsEncode(msg)
        var pos = 0
        while (pos < payload.size) {
            val end = minOf(payload.size, pos + maxWrite - 1)
            writeRaw(byteArrayOf(handle.toByte()) + payload.copyOfRange(pos, end))
            pos = end
        }
    }

    private fun onGfdi(raw: ByteArray) {
        val m = Gfdi.parse(raw)
        if (m == null) {
            log("Bad GFDI message (length or CRC): ${brief(raw)}")
            return
        }
        when (m.type) {
            Gfdi.DEVICE_INFORMATION -> onDeviceInformation(m)
            Gfdi.CONFIGURATION -> {
                send(Gfdi.ack(Gfdi.CONFIGURATION), "ack configuration")
                send(Gfdi.Out(Gfdi.CONFIGURATION).u8(Gfdi.OUR_CAPABILITIES.size).bytes(Gfdi.OUR_CAPABILITIES).build(),
                    "our capabilities")
                if (!ready) onReady()
            }
            Gfdi.CURRENT_TIME_REQUEST -> sendTime(m.u32())
            Gfdi.AUTH_NEGOTIATION -> {
                val unknown = m.u8()
                val flags = m.u32()
                log("Auth negotiation, flags 0x${Integer.toHexString(flags)}")
                send(Gfdi.Out(Gfdi.RESPONSE).u16(Gfdi.AUTH_NEGOTIATION).u8(Gfdi.STATUS_ACK).u8(0).u8(unknown).u32(flags).build(),
                    "auth negotiation reply")
            }
            Gfdi.PROTOBUF_REQUEST, Gfdi.PROTOBUF_RESPONSE -> onProtobuf(m)
            Gfdi.FILE_TRANSFER_DATA -> onDirectoryData(m)
            Gfdi.SYNCHRONIZATION -> onSynchronization(m)
            Gfdi.RESPONSE -> onResponse(m)
            Gfdi.FILE_AVAILABLE, Gfdi.WEATHER_REQUEST, Gfdi.BATTERY_STATUS -> {
                log("Band sent message ${m.type}")
                send(Gfdi.ack(m.type), "ack ${m.type}")
            }
            else -> log("Unhandled GFDI message ${m.type}: ${brief(raw)}")
        }
    }

    private fun onDeviceInformation(m: Gfdi.In) {
        val protocol = m.u16()
        val product = m.u16()
        val unit = m.u32().toLong() and 0xFFFFFFFFL
        val software = m.u16()
        val maxPacket = m.u16()
        m.str() // Bluetooth friendly name
        val name = m.str()
        val model = m.str()
        log(String.format(Locale.US, "Band: %s %s, firmware %d.%02d, unit %d, product %d, protocol %d, max packet %d",
            name, model, software / 100, software % 100, unit, product, protocol, maxPacket))
        bandInfo = String.format(Locale.US, "%s, firmware %d.%02d", name.ifBlank { model }, software / 100, software % 100)
        send(Gfdi.ack(Gfdi.DEVICE_INFORMATION), "ack device information")
        val phoneName = adapter?.name?.takeIf { it.isNotBlank() } ?: "Cirqa app"
        send(Gfdi.Out(Gfdi.RESPONSE).u16(Gfdi.DEVICE_INFORMATION).u8(Gfdi.STATUS_ACK)
            .u16(150).u16(-1).u32(-1).u16(7791).u16(-1)
            .str(phoneName).str(Build.MANUFACTURER).str(Build.DEVICE)
            .u8(if (protocol / 100 == 1) 1 else 0)
            .build(), "our device information")
    }

    /** What Gadgetbridge sends once the band has sent its capabilities. */
    private fun onReady() {
        send(Gfdi.Out(Gfdi.SUPPORTED_FILE_TYPES_REQUEST).build(), "supported file types request")
        // 3 settings: AUTO_UPLOAD_ENABLED (6) = true, WEATHER_CONDITIONS_ENABLED (7) = true, WEATHER_ALERTS_ENABLED (8) = false
        send(Gfdi.Out(Gfdi.DEVICE_SETTINGS).u8(3).u8(6).u8(1).u8(1).u8(7).u8(1).u8(1).u8(8).u8(1).u8(0).build(),
            "device settings")
        systemEvent(Gfdi.EVT_TIME_UPDATED)
        systemEvent(Gfdi.EVT_SYNC_READY)
        if (newlyBonded) {
            systemEvent(Gfdi.EVT_PAIR_COMPLETE)
            systemEvent(Gfdi.EVT_SYNC_COMPLETE)
            systemEvent(Gfdi.EVT_SETUP_WIZARD_COMPLETE)
            newlyBonded = false
        }
        ready = true
        status("Connected")
        requestBattery()
        callback.onConnected()
    }

    private fun systemEvent(event: Int) = send(Gfdi.Out(Gfdi.SYSTEM_EVENT).u8(event).u8(0).build(), "system event $event")

    private fun sendTime(referenceId: Int) {
        val now = Instant.now()
        val rules = ZoneId.systemDefault().rules
        val offset = TimeZone.getDefault().getOffset(now.toEpochMilli()) / 1000
        val next = rules.nextTransition(now)
        val nextStart = next?.let { garminTime(it.toEpochSecond()) } ?: 0
        val nextEnd = next?.let { rules.nextTransition(it.instant) }?.let { garminTime(it.toEpochSecond()) } ?: 0
        send(Gfdi.Out(Gfdi.RESPONSE).u16(Gfdi.CURRENT_TIME_REQUEST).u8(Gfdi.STATUS_ACK)
            .u32(referenceId).u32(garminTime(now.epochSecond)).u32(offset).u32(nextEnd).u32(nextStart)
            .build(), "current time")
    }

    private fun onSynchronization(m: Gfdi.In) {
        val type = m.u8()
        val mask = when (m.u8()) {
            8 -> m.body.long
            4 -> m.u32().toLong() and 0xFFFFFFFFL
            else -> {
                log("Synchronization request with an unexpected bitmask size")
                return
            }
        }
        send(Gfdi.ack(Gfdi.SYNCHRONIZATION), "ack synchronization")
        // Manual, or workouts (3), activities (5), activity summary (21) or sleep (26) to sync.
        val proceed = type == 0 || listOf(3, 5, 21, 26).any { mask and (1L shl it) != 0L }
        log("Band asks to sync (type $type, mask 0x${java.lang.Long.toHexString(mask)})")
        if (proceed && ready && phase == Phase.IDLE) {
            beginSync()
            phase = Phase.FILTER
            send(Gfdi.Out(Gfdi.FILTER).u8(3).build(), "filter (only new)")
        }
    }

    private fun onResponse(m: Gfdi.In) {
        val original = m.u16()
        val result = m.u8()
        when (original) {
            Gfdi.DOWNLOAD_REQUEST -> if (phase == Phase.DIRECTORY) {
                if (result != Gfdi.STATUS_ACK) {
                    syncFailed("the band refused the directory download (status $result)")
                    return
                }
                val downloadStatus = m.u8()
                val size = m.u32()
                if (downloadStatus != 0) {
                    syncFailed("directory download status $downloadStatus")
                    return
                }
                dirSize = size
                log("Directory is $size bytes")
                if (size == 0) directoryDone()
            }
            Gfdi.FILTER -> if (phase == Phase.FILTER) requestDirectory()
            Gfdi.PROTOBUF_REQUEST, Gfdi.PROTOBUF_RESPONSE -> {
                val requestId = m.u16()
                m.u32()
                val chunkStatus = m.u8()
                val code = m.u8()
                if (result != 0 || chunkStatus != 0 || code != 0) {
                    log("Band: protobuf #$requestId status $result, chunk status $chunkStatus, code $code")
                }
            }
            else -> if (result != Gfdi.STATUS_ACK) log("Band answered message $original with status $result")
        }
    }

    // ----------------------------------------------------------------------- sync

    private fun beginSync() {
        listed = 0
        saved = 0
        failed = 0
        queue.clear()
        typeNames.clear()
        savedNames.clear()
        outDir.list()?.let { savedNames.addAll(it) }
        status("Syncing…")
    }

    private fun requestDirectory() {
        phase = Phase.DIRECTORY
        dirSize = -1
        dirReceived = 0
        dirCrc = 0
        // file index 0 (directory), offset 0, type NEW, CRC seed 0, size 0, flags 0
        send(Gfdi.Out(Gfdi.DOWNLOAD_REQUEST).u16(0).u32(0).u8(1).u16(0).u32(0).u8(0).build(), "directory download request")
    }

    private fun onDirectoryData(m: Gfdi.In) {
        m.u8() // flags
        val crc = m.u16()
        val offset = m.u32()
        val data = m.rest()
        if (phase != Phase.DIRECTORY || dirSize < 0) {
            log("Unexpected file data at offset $offset")
            return
        }
        if (offset != dirReceived) {
            syncFailed("directory data arrived out of order (offset $offset, expected $dirReceived)")
            return
        }
        val newCrc = Gfdi.crc(data, seed = dirCrc)
        if (newCrc != crc) {
            syncFailed("directory data failed its CRC check")
            return
        }
        dirCrc = newCrc
        dirReceived += data.size
        send(Gfdi.Out(Gfdi.RESPONSE).u16(Gfdi.FILE_TRANSFER_DATA).u8(Gfdi.STATUS_ACK).u8(0).u32(dirReceived).build(),
            "ack directory data")
        if (dirReceived >= dirSize) directoryDone()
    }

    private fun directoryDone() {
        log("Directory received; listing items")
        phase = Phase.LISTING
        requestItemList(null)
    }

    private fun requestItemList(sessionId: Int?) {
        val request = PbWriter()
        sessionId?.let { request.varint(1, it.toLong()) }
        request.msg(5, PbWriter().fixed64(1, FLAGS_SYNCED).fixed64(2, FLAGS_SYNCED)) // get_flags: "synced"
        sendSmart(PbWriter().msg(9, request), "item list request")
    }

    private fun onItemList(response: PbMessage): () -> Unit {
        val result = response.int(1) ?: 0
        if (result != 0) return { syncFailed("item list failed (status $result)") }
        response.msgs(4).forEach(::addItem)
        val sessionId = response.int(2)
        return { if (sessionId != null) requestItemList(sessionId) else startDownloads() }
    }

    private fun addItem(item: PbMessage) {
        listed++
        val uidMsg = item.msg(1)
        if (uidMsg == null) {
            log("Listed item without an id")
            return
        }
        val uid = UUID(uidMsg.long(1) ?: 0, uidMsg.long(2) ?: 0)
        val dataType = item.msg(2)
        val key = dataType?.int(3)
        // Only the first item of each type carries the type's name.
        dataType?.str(2)?.let { name -> if (key != null) typeNames[key] = name }
        var ref = item.raw
        val typeName = dataType?.str(2) ?: key?.let { typeNames[it] }?.also { name ->
            ref = item.withField(2, PbWriter().bytes(2, name.toByteArray()).toByteArray())
        } ?: when {
            dataType?.has(1) == true && key == 3 -> "DEVICE_XML"
            key != null -> "TYPE_$key"
            else -> "UNKNOWN"
        }
        if (dataType?.int(1) == FORMAT_SOFTWARE_UPDATE) {
            log("Skipping software update item $typeName")
            return
        }
        if (savedNames.any { it.contains(uid.toString()) }) return
        val modified = item.long(7)?.takeIf { it != 0L }
        val created = (uid.mostSignificantBits ushr 32).takeIf { it != 0L && it != 0xFFFFFFFFL }
        val timeMs = (modified ?: created)?.let { (it + Gfdi.GARMIN_EPOCH) * 1000 }
        queue.addLast(Item(ref, uid, typeName, item.long(3) ?: 0, timeMs))
    }

    private fun startDownloads() {
        total = queue.size
        log("Band listed $listed items; $total not downloaded yet")
        phase = Phase.DOWNLOADING
        downloadNext()
    }

    private fun downloadNext() {
        val item = queue.removeFirstOrNull()
        current = item
        if (item == null) {
            systemEvent(Gfdi.EVT_SYNC_COMPLETE)
            phase = Phase.IDLE
            status("Sync done: $saved saved, $failed failed, $listed listed")
            callback.onSyncDone()
            return
        }
        status("Downloading ${saved + failed + 1} of $total: ${item.typeName} (${item.size} bytes)")
        // item, priority 24, transport MULTILINK_TRANSPORT_PIPE, offset 0, compression window 15
        val pull = PbWriter().bytes(1, item.ref).varint(2, 24).varint(3, 0).varint(4, 0).varint(5, 15)
        sendSmart(PbWriter().msg(1, pull), "pull ${item.typeName} ${item.uid}")
    }

    private fun onPullResponse(response: PbMessage): () -> Unit {
        val result = response.int(1) ?: 0
        val handle = response.int(3)
        if (result != 0 || handle == null) {
            return { transferFailed("the band refused it (result $result, error ${response.long(5)})") }
        }
        return {
            transferHandle = handle
            transferStarted = false
            transferData.reset()
            transferService = FILE_TRANSFER_SERVICES.first { it !in handleByService }
            writeRaw(management(REGISTER_ML_REQ, transferService, 0))
        }
    }

    private fun onTransferData(data: ByteArray) {
        if (transferStarted) {
            transferData.write(data)
        } else if (data.size >= 3 && data[0].toInt() == 0 && data[1].toInt() == 0 && data[2].toInt() == 0) {
            transferStarted = true
        } else {
            log("Unexpected first transfer message: ${brief(data)}")
        }
    }

    private fun finishTransfer() {
        transferService = -1
        val item = current ?: return
        val compressed = transferData.toByteArray()
        if (!transferStarted || compressed.isEmpty()) {
            transferFailed("the transfer closed with no data")
            return
        }
        val data = inflate(compressed)
        if (data == null) {
            save(item, compressed, "zlib")
            transferFailed("it couldn't be decompressed (saved the compressed ${compressed.size} bytes)")
            return
        }
        val ext = when {
            data.size >= 12 && String(data, 8, 4, Charsets.US_ASCII) == ".FIT" -> "fit"
            data.size >= 5 && String(data, 0, 5, Charsets.US_ASCII) == "<?xml" -> "xml"
            else -> "bin"
        }
        save(item, data, ext)
        saved++
        downloadNext()
    }

    private fun transferFailed(reason: String) {
        transferService = -1
        log("Couldn't download ${current?.typeName} ${current?.uid}: $reason")
        failed++
        downloadNext()
    }

    private fun save(item: Item, data: ByteArray, ext: String) {
        val time = item.timeMs?.let { SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date(it)) } ?: "unknown-time"
        val type = item.typeName.replace(Regex("[^A-Za-z0-9_-]"), "_")
        val file = File(outDir, "${type}_${time}_${item.uid}.$ext")
        file.writeBytes(data)
        item.timeMs?.let { file.setLastModified(it) }
        log("Saved ${file.name} (${data.size} bytes)")
        callback.onFileSaved(file)
    }

    private fun syncFailed(reason: String) {
        phase = Phase.IDLE
        status("Sync failed: $reason")
    }

    // ------------------------------------------------------------- protobuf layer

    /** Sends [service] as field [field] of a Smart message (default: the file access service). */
    private fun sendSmart(service: PbWriter, what: String, field: Int = SMART_FILE_ACCESS) {
        val smart = PbWriter().msg(field, service).toByteArray()
        lastRequestId = (lastRequestId + 1) % 65536
        send(Gfdi.Out(Gfdi.PROTOBUF_REQUEST).u16(lastRequestId).u32(0).u32(smart.size).u32(smart.size).bytes(smart).build(),
            what)
    }

    private fun sendProtobufStatus(type: Int, requestId: Int, offset: Int, chunkStatus: Int, code: Int) =
        send(Gfdi.Out(Gfdi.RESPONSE).u16(type).u8(Gfdi.STATUS_ACK).u16(requestId).u32(offset).u8(chunkStatus).u8(code).build(),
            "protobuf status")

    private fun onProtobuf(m: Gfdi.In) {
        val requestId = m.u16()
        val offset = m.u32()
        val total = m.u32()
        val data = ByteArray(m.u32())
        m.body.get(data)

        val chunked = offset != 0 || data.size != total
        val complete: ByteArray? = if (!chunked) {
            data
        } else {
            if (offset == 0) protobufChunks[requestId] = ByteArrayOutputStream(total)
            val buf = protobufChunks[requestId]
            if (buf == null || buf.size() != offset) {
                log("Protobuf #$requestId chunk at $offset is out of order")
                sendProtobufStatus(m.type, requestId, offset, CHUNK_DISCARDED, PB_MISSING_PACKET)
                return
            }
            buf.write(data)
            if (buf.size() >= total) protobufChunks.remove(requestId)?.toByteArray() else null
        }
        if (complete == null) {
            sendProtobufStatus(m.type, requestId, offset, CHUNK_KEPT, PB_NO_ERROR)
            return
        }

        val smart = try {
            PbMessage(complete)
        } catch (e: Exception) {
            log("Couldn't parse protobuf #$requestId: $e")
            sendProtobufStatus(m.type, requestId, offset, CHUNK_DISCARDED, PB_PARSE_ERROR)
            return
        }
        val fileAccess = smart.msg(SMART_FILE_ACCESS)
        if (fileAccess == null) {
            val deviceStatus = smart.msg(SMART_DEVICE_STATUS)
            val find = smart.msg(SMART_FIND_MY_WATCH)
            when {
                deviceStatus != null -> onDeviceStatus(deviceStatus)
                find != null -> onFindMyWatch(find)
                else -> {
                    log("Unhandled protobuf message, Smart fields ${smart.fieldNumbers()} (${complete.size} bytes)")
                    sendProtobufStatus(m.type, requestId, offset, CHUNK_DISCARDED, PB_UNKNOWN_REQUEST_ID)
                    return
                }
            }
            sendProtobufStatus(m.type, requestId, offset, CHUNK_KEPT, PB_NO_ERROR)
            return
        }

        var reply: PbWriter? = null
        var followUp: (() -> Unit)? = null
        when {
            fileAccess.has(10) -> followUp = onItemList(fileAccess.msg(10)!!)
            fileAccess.has(2) -> followUp = onPullResponse(fileAccess.msg(2)!!)
            fileAccess.has(5) -> {
                log("Band transfer status request: reason ${fileAccess.msg(5)!!.int(3)}")
                reply = PbWriter().msg(21, PbWriter().varint(1, 1)) // next_transfer_priority = 1
            }
            fileAccess.has(12) -> {
                log("Band added ${fileAccess.msg(12)!!.msgs(1).size} new items")
                followUp = { if (phase == Phase.IDLE) sync() }
            }
            fileAccess.has(22) -> followUp = { if (phase == Phase.IDLE) sync() }
            else -> log("File service message, fields ${fileAccess.fieldNumbers()}")
        }

        if (reply != null && !chunked) {
            send(Gfdi.ack(m.type), "ack protobuf")
        } else {
            sendProtobufStatus(m.type, requestId, offset, CHUNK_KEPT, PB_NO_ERROR)
        }
        reply?.let {
            val bytes = PbWriter().msg(43, it).toByteArray()
            send(Gfdi.Out(Gfdi.PROTOBUF_RESPONSE).u16(requestId).u32(0).u32(bytes.size).u32(bytes.size).bytes(bytes).build(),
                "protobuf response")
        }
        followUp?.invoke()
    }

    /** DeviceStatusService: battery response (3) or battery-changed notification (1). */
    private fun onDeviceStatus(service: PbMessage) {
        val response = service.msg(3)
        if (response != null) {
            val level = response.int(2)
            if (response.int(1) != 1 || level == null) {
                log("Battery request failed (status ${response.int(1)})")
                return
            }
            val status = BATTERY_STATUS.getOrElse(response.int(3) ?: 0) { "unknown" }
            log("Band battery $level% ($status)")
            callback.onBattery(level, status, response.int(4))
        } else if (service.has(1)) {
            requestBattery()
        } else {
            log("Device status message, fields ${service.fieldNumbers()}")
        }
    }

    /** FindMyWatchService: our request's response (2, 4), or the band dismissing it (3). */
    private fun onFindMyWatch(service: PbMessage) {
        when {
            service.has(3) -> {
                status("Find my band: dismissed on the band")
                callback.onFindStopped(byBand = true)
            }
            service.has(2) -> {
                val result = service.msg(2)?.int(1)
                if (result == FIND_OK) status("Find my band: the band is vibrating")
                else status("Find my band: the band refused (status $result)")
                if (result != FIND_OK) callback.onFindStopped(byBand = false)
            }
            service.has(4) -> callback.onFindStopped(byBand = false)
        }
    }

    // ------------------------------------------------------------ GATT op queue

    private fun subscribe(c: BluetoothGattCharacteristic) = enqueue { g ->
        g.setCharacteristicNotification(c, true)
        val cccd = c.getDescriptor(CCCD)
        val enable = if (c.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) {
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        } else {
            BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        }
        if (Build.VERSION.SDK_INT >= 33) {
            g.writeDescriptor(cccd, enable)
        } else {
            @Suppress("DEPRECATION")
            cccd.value = enable
            @Suppress("DEPRECATION")
            g.writeDescriptor(cccd)
        }
    }

    private fun writeRaw(value: ByteArray) = enqueue { g ->
        val c = tx ?: return@enqueue opDone()
        if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(c, value, writeType)
        } else {
            @Suppress("DEPRECATION")
            c.writeType = writeType
            @Suppress("DEPRECATION")
            c.value = value
            @Suppress("DEPRECATION")
            g.writeCharacteristic(c)
        }
    }

    private fun enqueue(op: (BluetoothGatt) -> Unit) {
        ops.addLast(op)
        runNextOp()
    }

    /** Each op ends in onDescriptorWrite / onCharacteristicWrite, which call this. */
    private fun opDone() {
        opBusy = false
        runNextOp()
    }

    private fun runNextOp() {
        val g = gatt ?: return
        if (opBusy) return
        val op = ops.removeFirstOrNull() ?: return
        opBusy = true
        op(g)
    }

    private fun clearOps() {
        ops.clear()
        opBusy = false
    }

    // -------------------------------------------------------------------- helpers

    /** zlib-decompresses a whole transfer; null if the data is corrupt or cut short. */
    private fun inflate(compressed: ByteArray): ByteArray? {
        val inflater = Inflater()
        inflater.setInput(compressed)
        val out = ByteArrayOutputStream(compressed.size * 4)
        val buf = ByteArray(8192)
        try {
            while (!inflater.finished()) {
                val n = inflater.inflate(buf)
                if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) return null
                out.write(buf, 0, n)
            }
        } catch (e: DataFormatException) {
            return null
        } finally {
            inflater.end()
        }
        return out.toByteArray()
    }

    private fun garminTime(unixSeconds: Long) = (unixSeconds - Gfdi.GARMIN_EPOCH).toInt()

    /** Message contents can include credentials, so logs show only the size. */
    private fun brief(b: ByteArray) = "${b.size} bytes"

    private fun status(text: String) {
        log(text)
        callback.onStatus(text)
    }

    private fun log(line: String) {
        Log.i(TAG, line)
        callback.onLog(line)
    }

    companion object {
        private const val TAG = "Cirqa"
        const val DEVICE_NAME = "CIRQA Smart Band"

        private val ML_SERVICE = UUID.fromString("6a4e2800-667b-11e3-949a-0800200c9a66")
        private val ML_RX = (0..4).map { UUID.fromString("6a4e281$it-667b-11e3-949a-0800200c9a66") }
        private val ML_TX = (0..4).map { UUID.fromString("6a4e282$it-667b-11e3-949a-0800200c9a66") }
        private val CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        /** Identifies this app to the band; Gadgetbridge uses 2. */
        private const val CLIENT_ID = 2L

        private const val REGISTER_ML_REQ = 0
        private const val REGISTER_ML_RESP = 1
        private const val CLOSE_HANDLE_RESP = 3
        private const val CLOSE_HANDLE_REQ = 2
        private const val CLOSE_ALL_REQ = 5
        private const val CLOSE_ALL_RESP = 6

        private const val SVC_GFDI = 1
        /** Multi-link service code for realtime heart rate (Gadgetbridge CommunicatorV2). */
        private const val SVC_REALTIME_HR = 6
        private val FILE_TRANSFER_SERVICES = listOf(0x2018, 0x4018, 0x6018, 0xA018, 0xC018, 0xE018)

        private const val CHUNK_KEPT = 0
        private const val CHUNK_DISCARDED = 1
        private const val PB_NO_ERROR = 0
        private const val PB_UNKNOWN_REQUEST_ID = 100
        private const val PB_MISSING_PACKET = 102
        private const val PB_PARSE_ERROR = 200

        // Smart message fields (gdi_smart_proto.proto)
        private const val SMART_DEVICE_STATUS = 8
        private const val SMART_FIND_MY_WATCH = 12
        private const val SMART_FILE_ACCESS = 43

        /** RemoteDeviceBatteryStatusBatteryStatus values. */
        private val BATTERY_STATUS = listOf("unknown", "normal", "low", "critical", "charging", "fully charged", "error", "low (pulse ox)")
        private const val FIND_OK = 100

        private const val FLAGS_SYNCED = 42405L
        private const val FORMAT_SOFTWARE_UPDATE = 1
    }
}
