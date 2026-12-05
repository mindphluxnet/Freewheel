# iGPSPORT BSC300T – BLE protocol notes

Verified against a BSC300T on 2026-12-05 with `poc/igp.py` (macOS, bleak).
Base knowledge from [Gadgetbridge](https://codeberg.org/Freeyourgadget/Gadgetbridge)
(AGPL-3.0, `service/devices/igpsport`), cross-checked with the vendor app
`com.qiwu.worldwide.ride` 8.11.00 (`com.igpsport.blelib`).

## Transport

- No pairing/bonding and no encryption needed.
- Four Nordic-UART-like services `6e400001-b5a3-f393-e0a9-e50e24dcXXXX`
  with TX `6e400002-…` (write without response) and RX `6e400003-…` (notify):

  | name   | suffix | used for                                   |
  |--------|--------|--------------------------------------------|
  | first  | `ca9e` | general commands (firmware, factory, config)|
  | second | `ca8e` | device → phone requests (time, weather…)   |
  | third  | `ca7e` | activity list + FIT download               |
  | fourth | `ca6e` | route list / upload / delete               |

- MTU 247 → 244-byte writes.

## Frame

20-byte header, followed by a protobuf payload:

| byte | meaning |
|------|---------|
| 0    | kind: `01` command/data, `02` result, `03` request from device |
| 1    | main service (`service_type_index`) |
| 2    | sub service (`FF` if unused) |
| 3    | `FF` normal, `55` file request (activity), `AA` file upload |
| 4    | operation |
| 5–6  | `FF FF` |
| 7–8  | payload length, big endian (result packets: byte 7 = result, 0 = OK) |
| 9    | CRC-8 of payload |
| 10   | `01` |
| 11–18| `FF` |
| 19   | CRC-8 of bytes 0–18 |

CRC-8 is CRC-8/MAXIM (reflected poly `0x8C`, init 0).
Long payloads span several notifications; reassemble until `20 + length` bytes.

Service ids: 4 firmware, 6 cycling data, 7 route plan, 11 factory,
12 config, 21 file operation, 3 "back" (device requests; sub 6 = time, 2 = weather).

## Activities (service 6, channel "third")

1. Send `cycling_data_msg{service_type=6, op=LIST_GET(1)}` with byte 3 = `55`.
2. Reply op `LIST_SEND(2)`: repeated field 3 `{1: timestamp (FIT epoch), 2: size, 3: user_id, 4: device_id}`.
3. Send `{service_type=6, op=FILE_GET(3), 3: {1: timestamp}}` with byte 3 = `55`.
4. Reply starts with a header with byte 3 = `55`, op `FILE_SEND(4)`, then:
   `uint32 BE pb_len`, `file_download{1: file_size, 8: crc32}`, raw FIT bytes.
   All following notifications on "third" belong to the stream until
   `24 + pb_len + file_size` bytes are received.

Result: a standard FIT activity file (valid header/file CRC).

## Routes (service 7, channel "fourth")

- Count: op `LIST_NUM_GET(7)` → reply field 12 `{1: file_num, 2: page_size}` (page size 10).
- List: op `LIST_GET(1)` with field 12 `{3: start_index, 4: end_index}` → op `LIST_SEND(2)`,
  repeated field 5 `{1: id, 2: file_type (1 = cnx), 3: name, 7: status}`.
- Delete: op `FILE_DEL(3)` with field 5 = the route info → result packet.

### Upload (service 21 file operation, op ADD 3, channel "fourth")

```
header (byte 3 = AA, length/CRC fields 0)
uint32 BE pb_len
general_file_operation{1: 21, 2: 3, 3: 2 (route plan), 4: file_size, 5: random id,
                       6: name, 7: "cnx", 11: {1: distance_m*100, 2: ascent_m*100}}
file bytes
```

sent in 244-byte chunks; result packet `02 15 … 03`, byte 7 = 0 on success.

**The BSC300T rejects raw GPX (result 1). Routes must be CNX.**

### CNX format

XML (see `poc/cnx.py`, port of the vendor's `CnxUtil`):

```xml
<Route><Id>0</Id><Distance>10.3</Distance><Ascent>0</Ascent><Descent>0</Descent>
<Encode>2</Encode><Lang>0</Lang><TracksCount>N</TracksCount>
<Tracks>lat,lon,ele;dlat,dlon,dele;…</Tracks><Navs /><PointsCount>0</PointsCount><Points /></Route>
```

`Tracks`: first point absolute (7 decimals, truncated); second point the first
difference, every further point the second difference
`p[i] − 2·p[i−1] + p[i−2]` of lat/lon in 1e-7°; third value is the elevation
difference in whole metres. Distance in km.

## Open points

- Device sends "time" requests (`03 03 06 …`) on "second"; answer format not yet implemented.
- CNX with elevation and turn-by-turn `<Navs>` not yet tested.
