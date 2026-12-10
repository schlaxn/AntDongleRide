# MyTraining (Android)

Standalone Android training recorder and Bluetooth broadcaster. What is plugged into the USB port (OTG) picks the mode:
a **WaterRower S4**, an **ANT+ USB stick**, or **nothing** (simulation). Heart rate comes from a Bluetooth sensor
(a watch broadcasting its heart rate, or a strap) in every mode, and from ANT+ with the stick. No root, no vendor
service. Recording runs in a foreground service, so it survives a locked screen, and ends in a `.fit` file.

## HARD CONSTRAINT: read-only, never write to sensors
Besides ANT+ (below): the only thing sent to a **Bluetooth** heart rate sensor is the standard notification switch
(`HeartRate.requireNotifyOnly`), and the only thing sent to the **WaterRower** is its `USB` handshake
(`S4.requireHandshakeOnly`).

This app only **listens**. It must never transmit anything to a sensor, in particular nothing that can
change a power meter's configuration: no calibration or zero offset, no crank length, no capabilities or
8 Hz / cycling-dynamics "set" commands, no acknowledged or burst data of any kind. Calibration and crank
length are done with the official app (for example the Favero Assioma app when moving the pedals to a new
bike). A wrong write over ANT+ could damage expensive pedals, so there is no write path at all.

How it is enforced:
- The only messages the app sends are the ones that configure the **stick itself** (reset, network key,
  receive channels, search timeouts, extended data, open/close). The whitelist is `Ant.STICK_CONFIG_MSGS`
  in `AntProtocol.kt`.
- Every byte sent to the stick passes through `UsbAnt.write`, which calls `Ant.requireReadOnly` and throws
  for anything else (broadcast, acknowledged, burst, advanced burst, ...). Unit tests in
  `AntProtocolTest.kt` cover this. Do not weaken or bypass it.
- Consequence: the cycling dynamics pages that need a display to enable them (power phase 0xE0/0xE1, PCO and
  rider position 0xE2, torque barycenter 0x14; ANT+ Bicycle Power profile 4.5.2) only arrive if some other
  device has already switched them on. Standard pages (power, balance 0x10, torque effectiveness and pedal
  smoothness 0x13, battery) need no enabling. An earlier version that sent the enable command exists in git
  history (commit b7fda8d) and was removed on purpose.

Status: simulation, rower sessions over USB and Bluetooth heart rate verified on the phone. MyWhoosh connects in the rower
profile (it shows no power for rowers). Not yet verified with this app: the ANT+ stick (heart rate and pedals worked in the earlier ANT+ logger).

## What it does
| USB port | Recorded | Heart rate | Bluetooth broadcast |
|---|---|---|---|
| WaterRower S4 | speed, distance, stroke rate, power (cube law) | Bluetooth | rower (FTMS + power) or bike |
| ANT+ stick | power, cadence, speed, pedal dynamics | ANT+ or Bluetooth | none |
| nothing | simulated pace and stroke rate | Bluetooth | rower (FTMS + power) or bike |

- Landscape (either way round). Three pages (swipe or tabs), no scrolling, everything scaled to the display, true-black theme:
  **Setup** (start the session, heart rate watch, mode settings, messages), **Train** (the interval plan) and **Live**
  (start/stop recording, values with the running plan, while a simulation runs its sliders; pedal dashboard
  for ANT+).
- **Interval plan** (rower and simulation), after the desktop app's `workout.py`: a warm-up ramp, blocks x reps of work and
  recovery, a rest between blocks, a cool-down. Every target is a percentage of the one FTP (default 170 W). Default
  3-12-30-15 with work 120 %, recovery 50 %, rest and cool-down 60 %; the ramp goes from 60 % to 80 % in steps of 5 % every
  minute (5 minutes); rest 4:00, cool-down 3:00. All set with - and + (hold to repeat), locked while recording; the
  presets (standard 3-12-30-15; sweet spot 1-3-480-180 at 90 % FTP with 60 % for recovery, rest and cool-down and a ramp of 50 to 80 % over 7 minutes; a ramp test, with no blocks: 40 to 160 % FTP in 5 % steps of a minute, then 5 minutes of cool-down) set the structure, durations and percentages and keep the FTP. The plan starts with the recording. Live
  then shows the phase, its countdown, its target beside the average power so far in this interval (the work done over the
  time, so it does not trail like the shown power) and the next phase, next to power, stroke rate, heart rate and time.
  During a recorded work interval (not in warm-up, recovery, rest or cool-down) an arrow under the power shows when
  holding the present power would end the interval too far off its target: green up for more, red down for less. "Too far"
  is 10 % of the target at the start of the interval, shrinking to 3 % at its end. With "Use the plan" off Live shows the same four values over
  the whole width. Pace and distance are recorded, not shown. The plan is not written to the `.fit`.
- **Bike profile** (rower and simulation): broadcasts only Cycling Power, speed x speed factor (1/2 to 2) and stroke
  rate x cadence factor, to ride a bike app while rowing. The factors never reach the `.fit`; Setup always shows them, with the power they make, while the bike profile is on.
- **Pause** (beside Start/Stop on Live) pauses the recording only; the broadcast goes on. Time, plan, distance and strokes
  stand still, and the `.fit` gets a timer stop and start with no records in between.
- Recording starts only with a live heart rate, from ANT+ or Bluetooth. `samples_<time>_<kind>.csv` is written every second (`.part` while recording) and
  exported on stop to `row_`, `ride_` (ANT+) or `sim_<time>.fit`, copied to Downloads. Dropouts stay gaps. A recording
  that was never stopped is exported at the next app start.
- Rower power follows the effort within two strokes: the cube law applied moment by moment (as the monitor does),
  averaged over the last two strokes, and so is the speed.
- Rower mode keeps every monitor line in `s4_<time>.csv`.
- ANT+ mode also keeps the raw `capture_<time>.csv` (`ts_ms,<raw ANT frame hex>` with ride and wheel markers) for the
  scripts in `analysis/`. Files are in `Android/data/app.mytraining/files/`.
- Watchdog: if the ANT+ stick restarts itself, channels are re-configured.
- Uploading to Garmin Connect: the Garmin Connect Android app cannot import activity files (it treats a `.fit` as a
  course), and there is no official personal upload API. The Setup button opens `connect.garmin.com/app/import-data`
  in Chrome; pick the exported file from Downloads there.
- Screen stays on while the app is open. Optional "Dim screen when idle" (off by default): after 15 s without a touch
  the brightness drops, any touch restores it (that first touch presses nothing).

## Build and install (Windows)
1. JDK 17: `winget install EclipseAdoptium.Temurin.17.JDK`
2. Android SDK command-line tools with `platforms;android-36` and `build-tools;36.0.0`; set `sdk.dir` in
   `android/local.properties` (not committed).
3. `winget install Google.PlatformTools` for `adb`.
4. `cd android && gradlew.bat testDebugUnitTest assembleDebug`
5. Phone: enable Developer options and USB debugging. The dongle needs the phone's only USB port, so
   use Wi-Fi adb: with the cable attached run `adb tcpip 5555`, then `adb connect <phone-ip>:5555`, then
   unplug the cable. (Lasts until the phone reboots.)
6. `adb install -r app/build/outputs/apk/debug/app-debug.apk`

## Signed release APK (for sideloading to a friend)
The key and its passwords live OUTSIDE the repo. Never commit or paste the key, the properties file or the
passwords, and do not let an AI assistant create or read the properties file: assistants are shown file
changes automatically, which exposes the password.
1. Create the key once, in your own terminal (it asks for the password itself; keep the `.jks` and the
   password backed up, because updates must be signed with the same key). One password is enough: for the
   default PKCS12 keystore the key password equals the keystore password.
   ```
   New-Item -ItemType Directory -Force E:\jschlager\keys
   & "C:\Program Files\Eclipse Adoptium\jdk-17.0.21.9-hotspot\bin\keytool.exe" -genkeypair -v `
     -keystore E:\jschlager\keys\antlogger-release.jks -alias antlogger -keyalg RSA -keysize 4096 -validity 10000
   ```
2. In your own editor create `E:\jschlager\keys\signing.properties`:
   ```
   storeFile=E:/jschlager/keys/antlogger-release.jks
   storePassword=<password>
   keyAlias=antlogger
   keyPassword=<same password>
   ```
3. Build with the path in the environment variable:
   `$env:ANTLOGGER_SIGNING_PROPS="E:\jschlager\keys\signing.properties"; cd android; gradlew.bat assembleRelease`
   Result: `app/build/outputs/apk/release/app-release.apk`.
   Raise `versionCode` in `app/build.gradle.kts` for every release you hand out.
4. Check the signature: `apksigner verify --print-certs app-release.apk` (in the SDK's build-tools).
When the signing properties are available, **debug builds are signed with the same key** (and have the same
applicationId), so debug and release can replace each other with `adb install -r` without uninstalling. Do not
hand out a debug APK: it is debuggable. Without the properties file, debug uses Android's generic debug key.
Without `keystore.properties` a release build is produced unsigned (`app-release-unsigned.apk`).
Google's developer verification (global from 2027) may require registering the package name and key for
sideloaded apps; see the Android Developer Console, free "limited distribution" account for up to 20 devices.

## Layout
- ANT+: `AntProtocol.kt` framing, checksum and the read-only guard, `UsbAnt.kt` bulk transfer, `AntSession.kt` channels,
  reader and setup threads, watchdog, `Decoder.kt` page decoding.
- WaterRower and simulation: `UsbS4.kt`, `RowerLink.kt`, `S4.kt`, `Encoders.kt` (Bluetooth byte layouts).
- Bluetooth: `Broadcaster.kt` and `SensorPeripheral.kt` (what the phone poses as), `HeartRate.kt` and
  `HeartRateClient.kt` (the watch).
- Session and recording: `TrainingService.kt` foreground service, `Training.kt` one session, `Model.kt` modes, live
  values, bike pose, `RideLog.kt`, `FitExporter.kt` (official Garmin FIT SDK), `RideExport.kt`, `Workout.kt` (the interval plan).
- Screens: `MainActivity.kt`, `DashView.kt`, `LiveView.kt` (ANT+), `RowView.kt` (rower, simulation), `TrainPage.kt` and
  `PlanView.kt` (the Train page).
- Lessons learned: never block the thread that reads the stick while writing to it (the stick's serial
  queue overflows, event 0x34, and it resets itself).
