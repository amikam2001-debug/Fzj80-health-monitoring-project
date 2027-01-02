# OBD Monitor prototype (background service)

Build the APK (pick one):
A) GitHub, no Android Studio: create a repo, upload this folder's contents, open the Actions tab, run "build", then download the "obd-monitor-apk" artifact.
B) Android Studio: File > Open this folder, wait for sync, Build > Build APK(s). Output: app/build/outputs/apk/debug/app-debug.apk

Install: copy the APK to a USB stick, open it on the head unit, allow "install unknown apps".

First run: 1. Choose adapter (key on, adapter plugged in). 2. Start monitoring. Tap Allow background running and Floating status.

CarPlay test: leave it running 30 minutes with CarPlay on screen. Check: link drops, longest gap, unexpected restarts, failed requests. Logs: Android/data/com.example.obdmonitor/files/logs (JSON lines; "hb" lines every 10 s show if the app froze).

v0.2: pair the adapter in the unit's Bluetooth settings first (CarPlay disconnected), then tap Choose adapter and pick the Paired entry. Tap Start monitoring before CarPlay connects. Use Save logs to Downloads to export logs.

v0.3: reconnects immediately when Bluetooth or the adapter returns, reuses the known sensor list after a drop, polls faster on classic Bluetooth, shows version and last outage.

v0.4: logs raw adapter replies for init and failures, resets the adapter (ATZ) after repeated failed connects, wakes the bus with 0100 after a reconnect, waits while the unit's Bluetooth is off.

v0.5: logs the adapter voltage (volt lines) at connect and every 30 s, resets the adapter (ATZ) on every classic reconnect.

v0.6: switches the unit's Bluetooth back on after the unit turns it off (targetSdk 32 so enable() is allowed), backs off when the adapter is contested, ATZ only after failed connects.

v0.7: button to switch the Bluetooth auto re-enable on/off (for call-audio tests), ATZ after the first failed connect, no re-enable attempts after 3 minutes without data.

v1.0: new Drive screen (coolant, load, intake temperature, fuel economy and fuel estimate, battery, fuel trim, events), first alert rules, Alerts list, Settings with the old controls. Trends and Trips are placeholders.

v1.1: Trends and Trips tabs, saved trips, pre-trip check, trouble-code reading every 60 s, net fuel trim alert, tap an event for details.

## v1.2: automatic log upload
Settings > "Upload setup" takes a repo (`owner/name`) and a fine-grained token. Use a separate PRIVATE repo for logs and a token limited to that repo with Contents: Read and write only. They are stored in the app's private storage, never in the APK or in this repo. While the unit has working internet (for example the phone hotspot), the app uploads new log lines every 2 minutes as gzip chunks under `logs/`. Upload needs internet, so it will usually only work when CarPlay is off.

## v1.3: updates
Each build is signed with a fixed key (GitHub secrets KEYSTORE_B64 and KEYSTORE_PASSWORD) and published as a release named build-N. The app checks the releases every 2 hours when online and offers a one-tap install.

## v1.7: split screen, sensors, quieter retries
- Split screen: in a window narrower than about 960 px the app shows a compact one-column Drive page plus Sensors, Alerts and Settings. On the unit: Recent Apps > three dots on the app card > Split to Left/Right, with ZLINK (CarPlay) in the other half. The Floating status (Settings) also draws over a full-screen CarPlay: three lines with coolant, battery, mpg, load, alert state, outside temperature and road grade; "move to next corner" changes its place.
- Sensors tab: the unit's GPS (altitude, road grade, speed), outside temperature and air pressure from the internet (Open-Meteo, position rounded to about 10 km), and values pushed by the iPhone (altitude, temperature, battery) to a small receiver on port 8765 that needs the 6-digit PIN shown on the page. GPS position is never written to the logs, only altitude, grade and accuracy.
- Bluetooth: the app keeps switching the unit's radio back on (one try per 20 s, one per minute after 3 minutes without data) so the iPhone can always reconnect. When the adapter is unplugged it retries slowly (up to every 30 s) and logs only a few of the failures.
- Values that cannot be real (O2 sensor stuck at 1.245 V, timing below -15 degrees, speed over 220 km/h) are logged as `reject` and not used.
- "Upload logs now" shows the real result (uploaded, waiting for internet, or the error).

## v2.7: new Settings tab
- Rectangular buttons in four groups (Truck connection, Fuel and tires, Screen, App and logs), larger text, current state under each button. Two columns, one in split screen.
- Start and Stop are one button (Stop asks first). Floating status on/off and corner are one choice list. Both ways of upload setup are one dialog.
- Removed: Fast mode and Auto Bluetooth switches (both always on), Start radio driver (the app starts it itself). Diagnostics are hidden until asked for.
- "Allow background running" shows only while Android still limits the app.

## v2.6: gear, lock-up, EGR temperature; tire reading fix
- Drive screen: gear 1st to 4th (while moving), "locked" while the torque converter is locked up, and EGR gas temperature. Worked out from the January 1 recording; see `Drivetrain.kt`.
- E4, E5, E8 and F9 are logged only, until what they are is confirmed. Brake strength can later be worked out from these logs (speed and F9).
- No new warnings yet: normal values for this truck come first.
- Tires: a message whose two pressure calculations are more than 6 psi apart is now skipped. Such messages showed up to 59 psi at the start of a drive. Their encoding is not solved yet, so a wheel may keep an older reading for some minutes.

## v2.5: recording the hidden readings
- The v2.4 test found 23 service 01 readings beyond the standard list (C3 to FA). Sensors tab: "Guided switch test" (brake, accelerator, shifter, engine start, A/C; about 3 minutes, parked) and "Record hidden readings" for a drive. Normal monitoring continues.

## v2.4: second transmission temperature test
- The first test (service 21, 768 requests) got no answer to any of them on December 31 / January 1. It had no control question.
- This one asks all of service 01, including B4 (used for this temperature on newer Toyotas), then checks that a direct question reaches the computer. About 2 minutes, at most 4; the switch on is enough.

## v2.3: transmission temperature test
- Sensors tab > "Transmission temperature test". Parked, engine running, about 5 minutes. Run it once with a cold transmission and once after a drive; comparing the two shows whether the truck's computer shares the fluid temperature.
- It asks Toyota's extra readings (service 21, numbers 00 to FF) and logs the answers. It only reads. It stops if the truck moves.

## v2.2: rear wheels, switch on
- Rear left and rear right are told apart by which sensor's numbers make both pressure methods agree. In v2.1 some rear right messages were shown on rear left.
- The tire receiver runs whenever the head unit is on (ignition switch in accessory or on), engine running or not. The 20-minute limit after the engine stops is gone.

## v2.1: lighter tire receiver
- Lower processor load: the build is no longer "debuggable", and the decoder does about 40% less work for the same messages (measured by replaying recordings on a PC; not yet on the head unit).
- Pressure is worked out two ways. When they differ (below 41.5 psi), the one nearer the last reading is taken; with nothing to compare, the card says Unconfirmed until the next message.
- A message that gives an impossible value no longer marks a wheel, because the wheel may be wrong too.
- Every minute the log gets a `tpms_health` line (share of radio data received, seconds behind live, decoder load), and every message its strength. Settings diagnostics show the same.

## v2.0: tire pressure and temperature
- Receives the CAREUD U912 sensors with an RTL-SDR dongle (tested on recordings from an RTL-SDR Blog V3). Needs the free "Rtl-sdr driver" app (marto.rtl_tcp_andro) on the head unit. The app talks to it on 127.0.0.1 only.
- The message format was worked out from this truck's own sensors. The per-sensor numbers in `Tpms.kt` are for these four sensors; a replaced sensor needs a new recording. The CAREUD display remains the low-pressure alarm.
- Shown per wheel: Updated, Unconfirmed (outside 6 to 48 psi, or a sudden change of more than 3 psi until the next message agrees), Unreadable, Old (over 10 minutes), Waiting.
- After a tire rotation: Tires > Tire rotation > Find wheels, or swap two wheels. The CAREUD display is updated separately.
- Trips keep the average pressure per wheel. Every message is logged with its raw bytes.
- The receiver ran while the engine did and for 20 minutes after (changed in v2.2).

## v1.9: trips survive a restart
- The running trip is saved every 5 s and when the engine stops. After an app or head unit restart it is picked up again, or added to the Trips list if the engine was last running more than 5 minutes ago.
- A trip left open while the head unit sleeps is closed before a new one starts.

## v1.8: tire correction, honest counting
- The iPhone receiver from v1.7 is removed. The unit's GPS and the internet weather stay.
- Tire correction: speed, miles and MPG are multiplied by a factor that starts at 1.05 (LT285/75R16 against stock). It follows GPS by at most 0.01 per step. A step needs 5 minutes of samples (collected across trips) with speed above 50 mph, less than 2 mph change over 20 s and GPS accuracy better than 15 m. Limits 0.95 to 1.15. Reset on the Sensors tab. More than 2 % away from 1.05 raises a Watch alert.
- Miles and fuel are counted by real elapsed time.
- When a reading stops arriving it shows "--" and is not counted. A trip ends 30 s after the engine stops, or after 5 minutes without data.
- Highway: a 60 s block averaging 50 mph or more that never drops below 40 mph. Otherwise city.
