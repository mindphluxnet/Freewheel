# iGPSPORT BSC300T – BLE protocol notes

Verified against a BSC300T (December 2026) with `poc/igp.py` (macOS, bleak)
and the Freewheel Android app. Base knowledge from
[Gadgetbridge](https://codeberg.org/Freeyourgadget/Gadgetbridge)
(AGPL-3.0, `service/devices/igpsport`), cross-checked with the behaviour of the
vendor app `com.qiwu.worldwide.ride` 8.11.00.

Each section says whether it was **verified** on the device or is only
**derived** from the vendor app.

## Transport

- No pairing/bonding and no encryption needed.
- The device advertises as `BSC…` (other models: `iGS…`, `BiNavi…`).
- Four Nordic-UART-like services `6e400001-b5a3-f393-e0a9-e50e24dcXXXX`
  with TX `6e400002-…` (write without response) and RX `6e400003-…` (notify).
  Enable notifications on all four RX characteristics.

  | name   | suffix | used for                                          |
  |--------|--------|---------------------------------------------------|
  | first  | `ca9e` | general commands (firmware, factory, config)      |
  | second | `ca8e` | requests from the device (time, AGPS, weather …)  |
  | third  | `ca7e` | activity list + FIT download                      |
  | fourth | `ca6e` | routes (list, upload, delete), answers to requests |

- Request MTU 247 → writes of up to 244 bytes.
- When the device is switched off it drops the link with reason `0x13`
  (remote user terminated connection).

## Frame

20-byte header, followed by a protobuf payload:

| byte  | meaning |
|-------|---------|
| 0     | kind: `01` command/data, `02` result, `03` request/push from the device |
| 1     | main service |
| 2     | sub service (`FF` if unused) |
| 3     | `FF` normal, `55` file request (activity), `AA` file upload |
| 4     | operation |
| 5–6   | `FF FF` |
| 7–8   | payload length, big endian; in result and push packets byte 7 is the result/status value |
| 9     | CRC-8 of the payload |
| 10    | `01` |
| 11–18 | `FF` |
| 19    | CRC-8 of bytes 0–18 |

CRC-8 is CRC-8/MAXIM (reflected poly `0x8C`, init 0).
Long payloads span several notifications; reassemble until `20 + length` bytes.

Example (Gadgetbridge test vector):
`01 0c 14 ff 02 ff ff 00 06 4a 01 ff ff ff ff ff ff ff ff f0` + `08 0c 10 14 18 02`.

Service ids:

| id | service | notes |
|----|---------|-------|
| 3  | BACK | requests from the device; sub 2 = weather, 3 = air pressure, 4 = elevation, 5 = AGPS ephemeris, 6 = time |
| 4  | firmware | |
| 6  | cycling data | activities |
| 7  | route plan | |
| 11 | factory | |
| 12 | config | |
| 13 | device status | cycling status push |
| 21 | file operation | uploads |

## Activities (service 6, channel "third") – verified

1. Send `cycling_data_msg{1: 6, 2: LIST_GET(1)}` with byte 3 = `55`.
2. Reply op `LIST_SEND(2)`: repeated field 3 `{1: timestamp (FIT epoch), 2: size}`
   (spread over several notifications). It is followed by a result packet
   `02 06 FF FF 04 … 01` that can be ignored.
3. Send `{1: 6, 2: FILE_GET(3), 3: {1: timestamp}}` with byte 3 = `55`.
4. Reply starts with a header with byte 3 = `55`, op `FILE_SEND(4)`, then:
   `uint32 BE pb_len`, `file_download{1: file_size, 8: crc32}`, raw FIT bytes.
   All following notifications on "third" belong to the stream until
   `24 + pb_len + file_size` bytes are received.

FIT epoch = Unix time − 631065600. The result is a standard FIT activity
file with valid header and file CRC.

## Routes (service 7, channel "fourth") – verified

- Count: op `LIST_NUM_GET(7)` → reply field 12 `{1: file_num, 2: page_size}` (page size 10).
- List (page by page): op `LIST_GET(1)` with field 12 `{3: start_index, 4: end_index}`
  → op `LIST_SEND(2)`, repeated field 5 `{1: id, 2: file_type (1 = cnx), 3: name, 7: status}`.
- Delete: op `FILE_DEL(3)` with field 5 = the route info as listed → result packet,
  byte 7 = 0 on success.

### Upload (service 21 file operation, op ADD 3, channel "fourth") – verified

```
header (byte 3 = AA, length and CRC fields 0)
uint32 BE pb_len
general_file_operation{1: 21, 2: 3, 3: 2 (route plan), 4: file_size, 5: random id,
                       6: name, 7: "cnx", 11: {1: distance_m*100, 2: ascent_m*100}}
file bytes
```

Sent in 244-byte chunks; result packet `02 15 … 03`, byte 7 = 0 on success.

**The BSC300T rejects raw GPX (result 1). Routes must be CNX.**

### CNX format – verified (elevation: see below)

XML (see `poc/cnx.py` and `Cnx.kt`, modelled on the vendor app's converter):

```xml
<Route><Id>0</Id><Distance>10.3</Distance><Ascent>0</Ascent><Descent>0</Descent>
<Encode>2</Encode><Lang>0</Lang><TracksCount>N</TracksCount>
<Tracks>lat,lon,ele;dlat,dlon,dele;…</Tracks><Navs /><PointsCount>0</PointsCount><Points /></Route>
```

`Tracks`: first point absolute (7 decimals, truncated); second point the first
difference, every further point the second difference
`p[i] − 2·p[i−1] + p[i−2]` of lat/lon in 1e-7°; third value is the elevation
difference in whole metres. Distance in km.

The vendor app's encoder supports elevation, but the app always passes 0 and
sends CNX to every model; newer models show climbs from their own on-device
data, and the BSC300T has no elevation display for routes. Freewheel therefore
sends 0 as well. `Cnx.encodeTracks(withElevation = true)` remains available
(absolute values rounded to whole metres before differencing, gaps filled).

In practice: Freewheel simplifies tracks with Ramer–Douglas–Peucker (2 m
tolerance) before encoding, e.g. 369 → 230 points; navigation on the device
works with that. The device's maximum point count is unknown.

## Requests from the device (channel "second")

The device sends requests with kind `03` and an empty payload, e.g.
`03 03 06 FF 01 FF FF 00 FF … C2` (BACK, sub 6 = time, op 1).
Answers go to channel **"fourth"**.

### Time – verified

While connected the device asks for the time every ~5 s. Answer:

```
Frame.build(service 3, sub 6, op 2,
            back_msg{1: 3, 2: 6, 3: 2, 9: {1: unix_seconds, 2: utc_offset_seconds, 3: unix_milliseconds}})
```

The device acknowledges with a result packet `02 03 06 FF 02 … 00` on "fourth",
sets its clock and stops asking.

### Weather – verified

The device asks with `03 03 02 FF 01 …` on "second" (BACK, sub 2), e.g. right after
connecting and when the weather screen is opened; it shows "waiting for weather
information" until it gets an answer. The vendor library reads the wanted number of
days and hours from header bytes 8–9 and 10–11 (uint16 LE, `FFFF` = not given; then
3 days and 4 hours). The BSC300T sends `FFFF` for both. The weather can also be
sent unsolicited, e.g. hourly. Packet on "fourth":

```
Frame.build(service 3, sub 2, op 2, back_msg{
  1: 3, 2: 2, 3: 2,
  4: {1: code, 2: max °C, 3: min °C, 4: rain %, 5: "yyyy-MM-dd",
      6: sunrise, 7: sunset}                                                 × days (default 3)
  5: {1: temp °C, 2: code, 3: day max, 4: day min, 5: "yyyy-MM-dd HH:mm",
      6: wind direction ° (string), 7: wind speed km/h (string),
      9: humidity %, 10: air quality, 11: region (string)}                   current
  6: {1: code, 2: temp °C, 3: rain %, 4: "yyyy-MM-dd HH:mm",
      5: wind direction ° (string), 6: wind speed km/h (string)}             × hours (default 4)
  7: {1: air pressure hPa}                                                   the vendor app always sends 1000
})
```

The device answers with a result packet `02 03 02 FF 02 …` on "fourth";
byte 7 = 0 accepted, 1 rejected (nothing is shown then).

- **Field types matter.** In the vendor schema codes, rain probability, humidity,
  air quality, air pressure **and the current temperature (field 5.1)** are
  uint32; day/hour temperatures and the day max/min of field 5 are int32. A
  negative current temperature must therefore be sent as a 32-bit two's
  complement (5-byte varint, `ff ff ff ff 0f` for −1). Encoded as int32
  (10-byte varint) the device rejects the whole packet with result 1.
- Condition codes are QWeather icon codes (100 sunny, 101 cloudy, 104 overcast,
  300 showers, 305–307 rain, 400–402 snow, 501 fog, 999 unknown …).
- Times are in UTC (as in the vendor app's `utcTime` fields).
- The device shows the wind speed as sent, with the unit km/h.
- Fields 4.6/4.7 (sunrise/sunset), 5.10 and 5.11 are optional; Freewheel does
  not send them.

### AGPS ephemeris – not planned

`03 03 05 FF 01 …` (BACK, sub 5). Left unanswered, the device repeats it
roughly every 90 s; this does no harm. The vendor app answers with EPO files
(GPS, BeiDou, GLONASS, Galileo) from the iGPSPORT server, which requires a
vendor account, so Freewheel does not support it. Without it the first GPS fix
after a long break just takes a little longer.

### Cycling status push – derived, not yet observed

Kind `03`, service 13 (device status); byte 7 holds the cycling status:
`0` free/idle, `1` riding, `2` paused. A change from riding/paused to idle
means a ride was finished and saved; Freewheel then lists and downloads new
activities (with retries, as the FIT file may not be written yet). The
vendor app uses the same transition to start its ride sync.

## Bike lights (service 106, channel "first") – partly verified

Newer iGPSPORT lights (VS1200S verified; VS500, VS800S, VS1800(S), TL50 by the vendor
app's code) use the same 20-byte frames on the FIRST channel (`…ca9e`). Only that
channel exists, plus Device Information and Battery (`0x180F`/`0x2A19`). Lights
named exactly `TL30`, `VS1200` or `VS800` use an older protocol (service 105,
`PeripheralLight`) that is not implemented. A name ending in `_U` (e.g. `TL50_U`)
is the Goodix boot loader (only service `a6ed0401-…`): the light is in update mode.

Header: byte 1 = 106, byte 2 = sub-service, byte 4 = operation (1 SET, 2 GET).
Payload `blt_message_format`: 1 service (106), 2 operation, 3 sub-service, plus
one data field:

| sub | name         | GET answer field                                   | SET field |
|-----|--------------|----------------------------------------------------|-----------|
| 0   | LIGHT_CFG    | 5 `{1 light type (1 front, 0 tail), 2 count}` – answer has sub 0xFF in the header | – |
| 1   | MODE_SUP     | 6 repeated `{1 mode, 2 type (1 custom), 3 enabled, 4 {1 editable}}` | – |
| 2   | MODE_CUR     | 13 `{1 mode}`                                      | 13 `{1 mode}` – verified |
| 4   | SMT_CONFIG   | 9 repeated `{1 config, 2 status, 3 {1 user data}}`  | 10 (one entry) |
| 5   | LEFT_TIME    | 14 `{1 time}` (VS1200S: 0)                          | – |
| 6   | BAT_PCT      | 15 `{13 percent}` (VS1200S: 0, like the battery service) | – |
| 9   | RIDE_CFG     | VS1200S: result 1 (not supported)                   | – |

SET is answered by a result frame (kind 2, same service/sub/op, byte 7 = 0 on
success). A mode change, also by the light's button, is pushed as a kind-3 frame
`03 6a 02 ff 01 ff ff <mode>`; a second push `03 6b 03 …` (service 107) follows.

Modes (`BLE_LIGHT_MODE`): 0 off, 1 high, 2 medium, 3 low, 4 flash high, 5 flash
low, 6 gradient, 7–12 high/low beam steps, 16 super high, 17 SOS, 32–41 special,
64–75 custom. VS1200S reports 2, 1, 4, 5, 64.

Smart configs (`BLE_LIGHT_CONFIG_SUP`), status 0 off / 1 on / 2 follow device:
2 brake light, 3 auto light (sensor), 4 auto sleep (user data = waiting time in s),
5 off with the bike computer, 6 group ride, 9 brightness by speed, 13 dim when
stopped (user data = waiting time in s), 15 power saving at low battery, 17 knock.
The vendor app offers waiting times of 30 s to 20 min in 30 s steps. VS1200S
reports 5 off, 3 on, 9 off, 4 on (120 s), 13 on (120 s), 15 on.

## Open points

- Confirm the cycling status push during a real ride.
- Air pressure (sub 3) and elevation (sub 4) requests have not been seen yet.
- Device settings (user data, units) are not implemented.

Not planned: AGPS (needs a vendor account), firmware updates (only from the
vendor's server; a failed transfer could brick the device), turn-by-turn
`<Navs>` (the vendor app leaves them empty too).
