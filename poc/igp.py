#!/usr/bin/env python3
"""Proof of concept: talk to an iGPSPORT bike computer (BSC300T) over BLE.

Protocol knowledge from Gadgetbridge (AGPL-3.0, codeberg.org/Freeyourgadget/Gadgetbridge).

Usage:
  igp.py scan
  igp.py list     [--name BSC300T]
  igp.py download [--name BSC300T] [--out DIR] [--latest N | --ts GARMIN_TS ...]
  igp.py routes
  igp.py route-upload FILE.gpx [--title NAME]
  igp.py route-delete ID
"""
from __future__ import annotations

import argparse
import asyncio
import datetime as dt
import logging
import os
import struct
import sys

from bleak import BleakClient, BleakScanner

import cnx

log = logging.getLogger("igp")

# --- GATT ------------------------------------------------------------------
def _uuid(n: int, suffix: str) -> str:
    return f"6e40000{n}-b5a3-f393-e0a9-e50e24dc{suffix}"

# Four Nordic-UART-like services; "third" carries file transfers.
CH = {"first": "ca9e", "second": "ca8e", "third": "ca7e", "fourth": "ca6e"}
TX = {k: _uuid(2, s) for k, s in CH.items()}
RX = {k: _uuid(3, s) for k, s in CH.items()}

# --- protocol constants ------------------------------------------------------
SVC_FIRMWARE = 4
SVC_CYCLING_DATA = 6
SVC_ROUTE_PLAN = 7
SVC_FACTORY = 11
SVC_FILE_OPERATION = 21
CD_LIST_GET, CD_LIST_SEND, CD_FILE_GET, CD_FILE_SEND = 1, 2, 3, 4
RP_LIST_GET, RP_LIST_SEND, RP_FILE_DEL, RP_LIST_NUM_GET = 1, 2, 3, 7
OP_ADD = 3
FILE_TYPE_ROUTE_PLAN = 2
ROUTE_EXT = {1: "cnx", 2: "gpx", 3: "fit", 4: "tcx", 5: "xml"}
GARMIN_EPOCH = 631065600  # 1989-12-31T00:00:00Z


def crc8(data: bytes) -> int:
    """CRC-8/MAXIM (reflected poly 0x31 -> 0x8C), init 0."""
    crc = 0
    for b in data:
        for _ in range(8):
            mix = (crc ^ b) & 1
            crc >>= 1
            if mix:
                crc ^= 0x8C
            b >>= 1
    return crc


def frame(svc: int, sub: int, cmd: int, payload: bytes, file_op: bool = False) -> bytes:
    hdr = bytearray([0x01, svc, sub, 0x55 if file_op else 0xFF, cmd, 0xFF, 0xFF,
                     (len(payload) >> 8) & 0xFF, len(payload) & 0xFF, crc8(payload),
                     0x01] + [0xFF] * 8)
    hdr.append(crc8(bytes(hdr)))
    return bytes(hdr) + payload


# --- minimal protobuf --------------------------------------------------------
def _varint(v: int) -> bytes:
    out = bytearray()
    v &= (1 << 64) - 1
    while True:
        b = v & 0x7F
        v >>= 7
        if v:
            out.append(b | 0x80)
        else:
            out.append(b)
            return bytes(out)


def pb_int(field: int, v: int) -> bytes:
    return _varint(field << 3) + _varint(v)


def pb_bytes(field: int, v: bytes) -> bytes:
    return _varint((field << 3) | 2) + _varint(len(v)) + v


def pb_decode(buf: bytes) -> dict:
    """Decode to {field: [values]}; length-delimited stay bytes."""
    out, i = {}, 0
    while i < len(buf):
        key, i = _read_varint(buf, i)
        f, wt = key >> 3, key & 7
        if wt == 0:
            v, i = _read_varint(buf, i)
        elif wt == 2:
            ln, i = _read_varint(buf, i)
            v, i = buf[i:i + ln], i + ln
        elif wt == 5:
            v, i = struct.unpack_from("<I", buf, i)[0], i + 4
        elif wt == 1:
            v, i = struct.unpack_from("<Q", buf, i)[0], i + 8
        else:
            raise ValueError(f"wire type {wt}")
        out.setdefault(f, []).append(v)
    return out


def _read_varint(buf, i):
    shift = res = 0
    while True:
        b = buf[i]
        i += 1
        res |= (b & 0x7F) << shift
        if not b & 0x80:
            return res, i
        shift += 7


def garmin_to_dt(ts: int) -> dt.datetime:
    return dt.datetime.fromtimestamp(ts + GARMIN_EPOCH, tz=dt.timezone.utc)


# --- device session ----------------------------------------------------------
class Device:
    def __init__(self, client: BleakClient):
        self.c = client
        self.packets: asyncio.Queue = asyncio.Queue()
        self._partial: bytearray | None = None
        self._partial_len = 0
        self._dl: bytearray | None = None
        self._dl_expected = 0
        self.dl_done = asyncio.Event()

    async def start(self):
        for name, uuid in RX.items():
            try:
                await self.c.start_notify(uuid, self._make_handler(name))
            except Exception as e:  # not every model has every service
                log.warning("notify %s failed: %s", name, e)

    def _make_handler(self, name):
        def h(_char, data: bytearray):
            self._on_data(name, bytes(data))
        return h

    def _on_data(self, ch: str, v: bytes):
        if self._dl is not None:
            if ch == "third":
                self._dl_add(v)
            return
        if self._partial is not None:
            self._partial += v
            if len(self._partial) >= self._partial_len:
                pkt, self._partial = bytes(self._partial), None
                self.packets.put_nowait((ch, pkt))
            return
        log.debug("<- %s %s", ch, v[:40].hex())
        if v[0] == 0x01 and v[3] == 0xFF and len(v) >= 20:
            size = struct.unpack_from(">H", v, 7)[0]
            if size + 20 > len(v):
                self._partial, self._partial_len = bytearray(v), size + 20
                return
            self.packets.put_nowait((ch, v))
        elif v[3] == 0x55 and v[1] == SVC_CYCLING_DATA and v[4] == CD_FILE_SEND:
            self._dl, self._dl_expected = bytearray(), 0
            self._dl_add(v)
        else:
            self.packets.put_nowait((ch, v))

    def _dl_add(self, v: bytes):
        self._dl += v
        if self._dl_expected == 0 and len(self._dl) >= 24:
            pb_size = struct.unpack_from(">I", self._dl, 20)[0]
            if len(self._dl) >= 24 + pb_size:
                info = pb_decode(bytes(self._dl[24:24 + pb_size]))
                self._dl_pb = pb_size
                self._dl_expected = 24 + pb_size + info.get(1, [0])[0]
                log.info("download: header %s", {k: v for k, v in info.items()})
        if self._dl_expected and len(self._dl) >= self._dl_expected:
            self.dl_done.set()
        elif self._dl_expected:
            pct = 100 * len(self._dl) // self._dl_expected
            print(f"\r  {len(self._dl)}/{self._dl_expected} bytes ({pct}%)", end="", flush=True)

    async def send(self, ch: str, data: bytes):
        log.debug("-> %s %s", ch, data.hex())
        await self.c.write_gatt_char(TX[ch], data, response=False)

    async def wait_ack(self, svc: int, cmd: int, timeout=60.0) -> int:
        """Wait for a 0x02 result packet; returns result byte (0 = success)."""
        loop = asyncio.get_running_loop()
        end = loop.time() + timeout
        while True:
            ch, p = await asyncio.wait_for(self.packets.get(), end - loop.time())
            if p[0] == 0x02 and p[1] == svc and p[4] == cmd:
                return p[7]
            log.debug("ignored packet on %s: %s", ch, p[:24].hex())

    async def _route_req(self, op: int, extra: bytes = b"") -> None:
        msg = pb_int(1, SVC_ROUTE_PLAN) + pb_int(2, op) + extra
        await self.send("fourth", frame(SVC_ROUTE_PLAN, 0xFF, op, msg))

    @staticmethod
    def _payload(p: bytes) -> dict:
        return pb_decode(p[20:20 + struct.unpack_from(">H", p, 7)[0]])

    async def list_routes(self) -> list[dict]:
        await self._route_req(RP_LIST_NUM_GET)
        m = self._payload(await self.wait_packet(SVC_ROUTE_PLAN, RP_LIST_NUM_GET))
        info = pb_decode(m.get(12, [b""])[0])
        total, page = info.get(1, [0])[0], max(1, info.get(2, [1])[0])
        log.info("routes on device: %d (page size %d)", total, page)
        routes, start = [], 0
        while start < total:
            stop = min(total, start + page) - 1
            await self._route_req(RP_LIST_GET, pb_bytes(12, pb_int(3, start) + pb_int(4, stop)))
            m = self._payload(await self.wait_packet(SVC_ROUTE_PLAN, RP_LIST_SEND))
            for raw in m.get(5, []):
                f = pb_decode(raw)
                routes.append({
                    "id": f.get(1, [0])[0],
                    "type": ROUTE_EXT.get(f.get(2, [0])[0], "?"),
                    "name": f.get(3, [b""])[0].decode(errors="replace"),
                    "distance": f.get(4, [None])[0],
                    "status": f.get(7, [None])[0],
                    "raw": {k: v for k, v in f.items() if k not in (3,)},
                })
            start = stop + 1
        return routes

    async def delete_route(self, route: dict) -> int:
        ftype = {v: k for k, v in ROUTE_EXT.items()}.get(route["type"], 0)
        info = pb_int(1, route["id"]) + pb_int(2, ftype) + pb_bytes(3, route["name"].encode())
        await self._route_req(RP_FILE_DEL, pb_bytes(5, info))
        return await self.wait_ack(SVC_ROUTE_PLAN, RP_FILE_DEL)

    async def upload_route(self, name: str, ext: str, data: bytes, file_id: int,
                           distance_m: float | None = None, ascent_m: float | None = None) -> int:
        op = (pb_int(1, SVC_FILE_OPERATION) + pb_int(2, OP_ADD) + pb_int(3, FILE_TYPE_ROUTE_PLAN)
              + pb_int(4, len(data)) + pb_int(5, file_id) + pb_bytes(6, name.encode())
              + pb_bytes(7, ext.encode()))
        if distance_m is not None:  # file_extra_Info, values x100 like the vendor app
            extra = pb_int(1, int(distance_m) * 100)
            if ascent_m is not None:
                extra += pb_int(2, int(ascent_m) * 100)
            op += pb_bytes(11, extra)
        hdr = bytearray([0x01, SVC_FILE_OPERATION, 0xFF, 0xAA, OP_ADD, 0xFF, 0xFF, 0, 0, 0, 0x01]
                        + [0xFF] * 8)
        hdr.append(crc8(bytes(hdr)))
        blob = bytes(hdr) + struct.pack(">I", len(op)) + op + data
        char = self.c.services.get_characteristic(TX["fourth"])
        chunk = char.max_write_without_response_size
        log.info("uploading %d bytes in %d-byte chunks", len(blob), chunk)
        for i in range(0, len(blob), chunk):
            await self.c.write_gatt_char(char, blob[i:i + chunk], response=False)
            print(f"\r  {min(i + chunk, len(blob))}/{len(blob)} bytes", end="", flush=True)
        print()
        return await self.wait_ack(SVC_FILE_OPERATION, OP_ADD)

    async def wait_packet(self, svc: int, cmd: int, timeout=15.0) -> bytes:
        loop = asyncio.get_running_loop()
        end = loop.time() + timeout
        while True:
            ch, p = await asyncio.wait_for(self.packets.get(), end - loop.time())
            if p[0] == 0x01 and p[1] == svc and p[4] == cmd:
                return p
            log.debug("ignored packet on %s: %s", ch, p[:24].hex())

    async def list_activities(self) -> list[dict]:
        msg = pb_int(1, SVC_CYCLING_DATA) + pb_int(2, CD_LIST_GET)
        await self.send("third", frame(SVC_CYCLING_DATA, 0xFF, CD_LIST_GET, msg, file_op=True))
        p = await self.wait_packet(SVC_CYCLING_DATA, CD_LIST_SEND)
        size = struct.unpack_from(">H", p, 7)[0]
        m = pb_decode(p[20:20 + size])
        acts = []
        for raw in m.get(3, []):
            f = pb_decode(raw)
            acts.append({
                "ts": f.get(1, [0])[0],
                "size": f.get(2, [0])[0],
                "user_id": f.get(3, [b""])[0].decode(errors="replace"),
                "device_id": f.get(4, [b""])[0].decode(errors="replace"),
            })
        return sorted(acts, key=lambda a: a["ts"])

    async def download(self, ts: int, timeout=600.0) -> bytes:
        self.dl_done.clear()
        msg = pb_int(1, SVC_CYCLING_DATA) + pb_int(2, CD_FILE_GET) + pb_bytes(3, pb_int(1, ts))
        await self.send("third", frame(SVC_CYCLING_DATA, 0xFF, CD_FILE_GET, msg, file_op=True))
        await asyncio.wait_for(self.dl_done.wait(), timeout)
        print()
        buf, self._dl = bytes(self._dl), None
        start = 24 + self._dl_pb
        return buf[start:self._dl_expected]


async def find(name: str, timeout=15.0):
    print(f"Scanning for '{name}' ...")
    dev = await BleakScanner.find_device_by_filter(
        lambda d, ad: name.lower() in (d.name or ad.local_name or "").lower(), timeout=timeout)
    if not dev:
        sys.exit(f"No device matching '{name}' found. Is it on and not connected to the phone?")
    print(f"Found {dev.name} ({dev.address})")
    return dev


async def cmd_scan(_args):
    found = await BleakScanner.discover(timeout=10.0, return_adv=True)
    for d, ad in sorted(found.values(), key=lambda x: -x[1].rssi):
        svcs = ",".join(u[:8] for u in ad.service_uuids)
        print(f"{ad.rssi:5d}  {d.address}  {d.name or ad.local_name or '-':24s} {svcs}")


async def cmd_list(args):
    dev = await find(args.name)
    async with BleakClient(dev) as c:
        d = Device(c)
        await d.start()
        acts = await d.list_activities()
        print(f"{len(acts)} activities:")
        for a in acts:
            print(f"  ts={a['ts']:<11d} {garmin_to_dt(a['ts']).astimezone():%Y-%m-%d %H:%M}  {a['size']:>9d} B")


async def cmd_download(args):
    dev = await find(args.name)
    os.makedirs(args.out, exist_ok=True)
    async with BleakClient(dev) as c:
        d = Device(c)
        await d.start()
        acts = await d.list_activities()
        sel = [a for a in acts if a["ts"] in set(args.ts)] if args.ts else acts[-args.latest:]
        for a in sel:
            fn = os.path.join(args.out, garmin_to_dt(a["ts"]).strftime("%Y-%m-%d_%H-%M-%S") + ".fit")
            print(f"Downloading {fn} ({a['size']} B)")
            data = await d.download(a["ts"])
            ok = data[8:12] == b".FIT"
            with open(fn, "wb") as fh:
                fh.write(data)
            print(f"  saved {len(data)} B, FIT header {'OK' if ok else 'MISSING'}")


async def _session(name):
    dev = await find(name)
    client = BleakClient(dev)
    await client.connect()
    d = Device(client)
    await d.start()
    return client, d


def _print_routes(routes):
    print(f"{len(routes)} routes:")
    for r in routes:
        dist = f"{r['distance'] / 100000:.1f} km" if r["distance"] else "?"
        print(f"  id={r['id']:<11d} {r['type']:4s} {dist:>9s}  {r['name']}   {r['raw']}")


async def cmd_routes(args):
    client, d = await _session(args.name)
    try:
        _print_routes(await d.list_routes())
    finally:
        await client.disconnect()


async def cmd_route_upload(args):
    data = open(args.file, "rb").read()
    base, ext = os.path.splitext(os.path.basename(args.file))
    ext = ext.lstrip(".").lower()
    if ext not in ROUTE_EXT.values():
        sys.exit(f"unsupported route type: {ext}")
    title, dist, asc = args.title or base, None, None
    if ext == "gpx":
        gpx_name, pts = cnx.read_gpx(args.file)
        title = args.title or gpx_name or base
        dist, asc = cnx.stats(pts)
        if not args.raw:
            data, ext = cnx.to_cnx(pts, with_elevation=args.elevation), "cnx"
    file_id = int.from_bytes(os.urandom(4), "big") & 0x7FFFFFFF
    client, d = await _session(args.name)
    try:
        print(f"Uploading '{title}' ({ext}, {len(data)} B, id {file_id})")
        res = await d.upload_route(title, ext, data, file_id, dist, asc)
        print("result:", "OK" if res == 0 else f"error {res}")
        _print_routes(await d.list_routes())
    finally:
        await client.disconnect()


async def cmd_route_delete(args):
    client, d = await _session(args.name)
    try:
        routes = {r["id"]: r for r in await d.list_routes()}
        if args.id not in routes:
            sys.exit(f"no route with id {args.id}")
        res = await d.delete_route(routes[args.id])
        print("result:", "OK" if res == 0 else f"error {res}")
        _print_routes(await d.list_routes())
    finally:
        await client.disconnect()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("-v", action="store_true")
    sub = ap.add_subparsers(dest="cmd", required=True)
    sub.add_parser("scan")
    parsers = {n: sub.add_parser(n) for n in ("list", "download", "routes", "route-upload", "route-delete")}
    for p in parsers.values():
        p.add_argument("--name", default="BSC300T")
    p = parsers["download"]
    p.add_argument("--out", default="downloads")
    p.add_argument("--latest", type=int, default=1)
    p.add_argument("--ts", type=int, nargs="*")
    parsers["route-upload"].add_argument("file")
    parsers["route-upload"].add_argument("--title")
    parsers["route-upload"].add_argument("--raw", action="store_true", help="send GPX as-is (no CNX conversion)")
    parsers["route-upload"].add_argument("--elevation", action="store_true", help="encode elevation in CNX")
    parsers["route-delete"].add_argument("id", type=int)
    a = ap.parse_args()
    logging.basicConfig(level=logging.DEBUG if a.v else logging.INFO, format="%(message)s")
    logging.getLogger("bleak").setLevel(logging.WARNING)
    cmds = {"scan": cmd_scan, "list": cmd_list, "download": cmd_download, "routes": cmd_routes,
            "route-upload": cmd_route_upload, "route-delete": cmd_route_delete}
    asyncio.run(cmds[a.cmd](a))


if __name__ == "__main__":
    main()
