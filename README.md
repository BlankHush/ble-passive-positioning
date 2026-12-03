# Passive BLE positioning without infrastructure

Source code of a master's thesis project on **GNSS-independent positioning from Bluetooth Low Energy advertisements of third-party devices**.

Satellite navigation is easy to jam or spoof, and its accuracy drops in built-up areas. Meanwhile, every street is full of BLE devices: TVs, printers, smart-home sensors and other appliances constantly broadcast advertising packets. Any passive receiver can hear them without connecting to anything. This project uses these stationary devices as "natural beacons". A walk with a cheap receiver builds a radio map, and the position is then estimated from which devices are currently heard. No beacons are installed and no third-party databases are used.

The same data also shows the privacy side of the problem: devices with persistent addresses can be mapped and recognised again weeks later.

## How it works

```
 ESP32-S3 board                     Android phone (BleMapper app)
 ┌──────────────────────┐  USB-OTG  ┌──────────────────────────────────────────┐
 │ NimBLE passive scan  │  UART     │ records BLE lines + GPS into SQLite      │
 │ (observer role)      │ ────────▶ │ trains the model on recorded sessions     │
 │ 1 s aggregation      │ 115200 Bd │ estimates position online and on the map  │
 │ "AGG,..." lines      │           │ exports CSV for offline analysis          │
 └──────────────────────┘           └──────────────────────────────────────────┘
```

1. **Firmware** (`firmware/`). The ESP32-S3 scans passively. It aggregates the packets of each address over 1 s windows and prints one line per device and window:

   ```
   AGG,<board_ms>,<MAC>,<addr_type>,<mean_RSSI>,<packet_count>
   AGG,18043,12:34:56:78:9a:bc,1,-72,4
   ```

   Packets without RSSI and packets with the reserved random-address subtype are dropped. No payload is stored or forwarded.

2. **Android app** (`android/`, "BleMapper"). The app reads the board through a USB-serial adapter (Silicon Labs CP210x, [usb-serial-for-android](https://github.com/mik3y/usb-serial-for-android)). It stores the lines together with GPS fixes, trains the model and shows the estimate on a map. A foreground service keeps recording with the screen off.
   - **Record tab:** walking/vehicle mode; 30 s calibration that marks the user's own devices; pause (GPS keeps recording); live test mode.
   - **Model tab:** train on any subset of sessions and validate on another one. The error is shown as a band around the GPS track whose half-width equals the positioning error.
   - **Devices tab:** map of stationary devices (similar to WiGLE). CSV and device-map export to `Downloads/BleMapper`.

3. **Method** (`android/.../Localization.kt`, mirrored in `analysis/blemodel.py`):
   - **Fingerprint.** The set of persistent addresses (public and static random) heard within 3 s. Signal strength is not used, because the transmit power of third-party devices is unknown and RSSI fluctuates strongly.
   - **Vocabulary.** A device enters the vocabulary if it was heard in at least 5 windows. Devices with a median RSSI above −45 dBm are treated as "own" devices and excluded. **Mobile devices** are also excluded: those whose 5 strongest observations are spread over more than 100 m.
   - **Similarity.** Jaccard distance between fingerprints: `d(A, B) = 1 − |A∩B| / |A∪B|`.
   - **Per-point estimate.** WKNN with k = 5 and weights 1 / (d + 0.001).
   - **Tracking.** Viterbi over the training fingerprints (states):
     - emission cost: `d / 0.15`;
     - transition cost: `(distance / L)²`, with transitions longer than `L = v_max·Δt + 5 m` forbidden (`v_max` = 3 m/s walking, 20 m/s vehicle; `Δt` = 3 s);
     - a gap longer than 4.8 s restarts the chain;
     - three outputs: online without delay, online with a 12 s delay (4 steps of backtracking), and a full pass over the whole recording.
   - **Surveyed area.** 10 m cells within 20 m of the training points. The error is evaluated only inside this area.

## Results (thesis experiments)

Eight walking sessions (≈ 7.5 h) in two areas: area 1 with sparse detached housing and area 2 with denser low-rise buildings. Training and test sessions are always different; area 2 figures are leave-one-out results (train on two sessions, test on the third).

| | Area 1 (sparse) | Area 2 (denser) |
|---|---|---|
| Stationary devices per 3 s fingerprint (median) | 6 | 19–20 |
| Per-point WKNN, median / P90 | 22–85 m / ≈ 1 km (20–49 % empty fingerprints) | 12.7–14.1 m / 46–48 m |
| Viterbi, whole recording, median / P90 | 13–22 m / 45–71 m | 12.5–14.5 m / 43–69 m |
| Live test on the phone, 12 s delay | – | median 14.7 m, P90 60.8 m, 87 % ≤ 50 m |

- **Stability over time.** A radio map trained 11–16 days earlier was as accurate as one trained the same day.
- **Building density** (share of a 50 m circle covered by OpenStreetMap buildings). The median error falls from 26–29 m at ≤ 10 % density to 9–12 m at 30–40 %.
- **Main failure mode.** When the route leaves the surveyed area, the tracker freezes at the edge of known territory.
- **Privacy.** 43–56 % of the heard addresses were persistent. 231 persistent addresses were heard in all three area-2 sessions over 16 days.

The Android app and the Python port produce the same estimates (within 1 m).

## Repository layout

```
firmware/   ESP-IDF project (ESP32-S3, NimBLE observer, AGG output over UART)
android/    BleMapper Android Studio project (Kotlin, Jetpack Compose)
analysis/   Python port of the method and evaluation tools
```

## Building and running

**Firmware.** Requires [ESP-IDF](https://docs.espressif.com/projects/esp-idf/) v6.1 and an ESP32-S3 board; the thesis used one with 16 MB flash.

```
cd firmware
idf.py set-target esp32s3      # sdkconfig is already configured for ESP32-S3
idf.py build flash monitor     # you should see AGG,... lines every second
```

The project is based on the ESP-IDF NimBLE `blecent` example. The positioning-specific code is the aggregation part at the top of `main/main.c`: `agg_packet_ok`, `agg_add`, `agg_task`. Connect the phone to the board's **UART** (CP210x) USB port, not the native USB port.

**Android app.** Open `android/` in Android Studio and run it on a phone (minSdk 24). The app needs location and notification permissions. Connect the board with a USB-OTG adapter; the app asks for USB access when the board is plugged in.

**Analysis.** Python ≥ 3.10.

```
pip install -r analysis/requirements.txt
cd analysis
python evaluate.py path/to/exported_csv --train 11 --test 12
```

`evaluate.py` trains on the given sessions and prints median / P90 / mean error for all four methods. `density.py` computes building density from an OpenStreetMap building GeoJSON (e.g. an Overpass export). `geo_export.py` writes tracks and test points to GeoJSON.

The CSV files exported by the app are:

| File | Columns |
|---|---|
| `session.csv` | id, start_ms, end_ms, mode, purpose, note |
| `gps.csv` | session_id, t_phone_ms, lat, lon, acc_m, speed_ms |
| `ble.csv` | session_id, t_phone_ms, board_ms, mac, addr_type, rssi, cnt |
| `blacklist.csv` | mac, addr_type, rssi, added_ms (own devices from calibration) |
| `estimate.csv` | session_id, t_phone_ms, est_lat, est_lon, true_lat, true_lon, inside, err_m, kind |

## Data and privacy

**The recorded data is not published.** It contains real MAC addresses of other people's devices and the author's GPS tracks. Publishing it would create exactly the kind of tracking map the thesis warns about.

The system itself minimises data:
- only address, address type, mean RSSI and packet count are stored, with no payload;
- rotating addresses (RPA, NRPA) and mobile devices are not used by the model;
- everything stays on the phone.

If you record your own data, please treat it as personal data (for example under the GDPR) and do not publish raw MAC addresses together with locations.

## License

Apache License 2.0, see [LICENSE](LICENSE). `firmware/main/main.c` and `firmware/main/blecent.h` are derived from the Apache NimBLE / ESP-IDF `blecent` example and keep their original Apache-2.0 headers.
