# Handoff: Garmin Cirqa app

Status as of 2026-11-15.

## Goal

The user's own Android app that pairs directly with their Garmin Cirqa band (screenless, BLE name
`CIRQA Smart Band`) and reads its data, replacing Garmin Connect. No Gadgetbridge install and no
comparison with Garmin Connect (user decisions). License: AGPL-3.0 (the protocol code is ported
from Gadgetbridge; `LICENSE`).

## Layout

```
android\app\src\main\java\com\cirqa\band\
  Gfdi.kt          GFDI messages: length/type/CRC framing, COBS, message ids, our capabilities
  Pb.kt            minimal protobuf reader/writer (Smart field 43 = file access service)
  CirqaLink.kt     scan, bond, GATT, multi-link handles, GFDI handshake, sync and file download
  MainActivity.kt  Connect / Sync now / Stop, status, file count, log
```

Gadgetbridge source used as reference: codeberg.org/Freeyourgadget/Gadgetbridge (master, 2026-11-15),
mainly `service/devices/garmin/` (CommunicatorV2, GarminSupport, FileSyncServiceHandler,
ProtocolBufferHandler, FileTransferHandler) and `GBProtobufGenerator/src/main/proto/garmin/`.

## Protocol as implemented

1. Bond (Android pairing prompt), connect, MTU 515, find ML pair `6a4e281x` / `6a4e282x`.
2. Handle 0: close all, then register GFDI (service 1) in **plain mode, not MLR**.
3. Band sends DEVICE_INFORMATION and CONFIGURATION; we reply as Gadgetbridge does, then send
   supported-file-types request, device settings, TIME_UPDATED, SYNC_READY (plus PAIR_COMPLETE etc.
   right after bonding), and start a sync.
4. Sync: legacy directory download (file index 0), then protobuf ItemListRequest (no exclude
   flags, so already-synced items are listed too), then per item PullItemDataRequest, register a
   file-transfer service (0x2018...), send `00 00 <handle u16> 00 00`, collect data until the
   band closes the handle, zlib-inflate, save.
5. Files go to `/sdcard/Android/data/com.cirqa.band/files/band/`, named
   `<type>_<time>_<uuid>.<fit|xml|bin>`. Items already saved (by uuid) are skipped.
   Nothing is marked synced or deleted on the band.

## Not verified

**Verified 2026-11-15 on the A024 (adb `0002015CK001551`), band firmware 4.20:** pairing, plain
(non-MLR) mode, handshake and sync all work. First sync: 53 items listed, 53 saved, 0 failed,
824 KB total, about 30 s. Most are FIT files whose type names the band doesn't send (`FIT_TYPE_n`),
plus `Activity_AutoDetect` and `KPI` (.bin) and one `UNKNOWN`.

Known issues:
- The band sends GFDI 5036 (notification subscription); unhandled, no visible effect so far.
- The band sends a protobuf HTTP request for Garmin's servers (passive-logging config) that
  carries an OAuth Authorization header. The app logs unhandled protobufs in full to logcat, so
  that header lands in the phone log. Stop logging message bodies.

## Build and install

```powershell
cd C:\Users\Crystal\Documents\GarminCirqa\android
$env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
.\gradlew.bat assembleDebug
& "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe" -s <serial> install -r app\build\outputs\apk\debug\app-debug.apk
```

Logcat tag: `Cirqa`. Pull files: `adb pull /sdcard/Android/data/com.cirqa.band/files/band`.

## What the band stores (first sync, `data\inventory.txt`, `tools\fit_inventory.py`)

Decoded with Garmin's FIT SDK (`tools\.venv`, garmin-fit-sdk 21.221.0). Unnamed message numbers were
looked up in Gadgetbridge's `FitCodeGenerator/src/main/resources/fit_profile.json`.
- Daily monitoring (type 32), Nov 11-16 only: steps, HR, intensity, active calories (per ~minute),
  stress, respiration, SpO2, resting HR. Unidentified: msg 233 (~1 per minute), 24, 408, 407.
- Sleep (49): sleep levels, sleep assessment scores, restless moments, sleep insight (3 nights).
- HRV (68): overnight values plus HRV status summary (3 nights).
- Skin temperature (73): overnight deviation plus raw samples.
- Sleep disruption (79), metrics (44: training readiness, sleep demand, recovery, training load),
  naps and daily sleep (72).
- Activities (4): 7, Aug 6 - Nov 11, with HR records, sessions, laps, HR zones.
- Workouts (5), device (1), settings changelog (41).
- Not FIT: Activity_AutoDetect (.bin, 3), KPI (.bin), one XML.
History before Nov 11 for daily data is not on the band; older days are presumably only in
Garmin's cloud.

## App UI (2026-11-15, verified on the A024 with screenshots)

Garmin FIT Java SDK `com.garmin:fit:21.176.0`. `BandData.kt` parses new files after each sync;
`ChartView.kt` draws line, bar and sleep-stage charts; `MainActivity.kt` has tabs Day, Sleep,
Activities, Log. It connects and syncs on open; there's no background sync (user decision).
- Steps, distance and active calories are running totals per activity type that restart at
  local midnight, and one day can span several files. `BandData.deltas` follows them across
  files. Nov 15 steps = 3,968, which matches the raw walking total (1,984 cycles × 2).
- Body Battery is read from unnamed field 3 of stress_level; its values look like Body Battery
  (rise overnight, fall during the day). Not confirmed against Garmin.
- A "day" is the user's waking day (user decision): from waking after the night that ended
  on that date until falling asleep the next night; midnight stands in for a missing night.
  `BandData.dayWindow` / `deltas(kind, from, to)`. The Sleep tab labels a night by the day before it.
- Charts: touch or slide sideways for a time/value readout; time labels sized to the span.
- Passive location (`LocationLog.kt`, 2026-11-16): `LocationManager.PASSIVE_PROVIDER` with a
  PendingIntent to `LocationReceiver`, so fixes arrive with the app closed; re-registered on boot
  and app update. Saved to `files/location.csv` (unix s, lat, lon, accuracy m, provider). Needs
  "Allow all the time". The Day tab shows fixes per hour to judge coverage. No map yet. Coverage
  under Android's background location limits is unknown until tested.
- Tabs now: Day, Sleep, Trends (7/30 days; steps, sleep, score, HRV with balanced-range
  shading, resting HR, stress, Body Battery high), Activity, Band (battery via Smart field 8
  DeviceStatusService, find-my-band via Smart field 12 FindMyWatchService, log). Built and
  installed 2026-11-16; not yet tried on the phone. Whether the Cirqa vibrates for find-my-band is unknown.
- Band settings: not started. Gadgetbridge uses the realtime settings protobuf service
  (`gdi_realtime_settings.proto`, `GarminRealtimeSettingsFragment`); its Cirqa notes say alarms
  can't be saved that way.
- Don't tap the phone with adb without asking: the user uses it, and a test tap once landed in
  the Clock app.
- Not shown yet: intensity minutes, training readiness/load, sleep disruption, the non-FIT files.

## Next

Whatever the user wants from the new screens.
