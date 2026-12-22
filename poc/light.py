#!/usr/bin/env python3
"""Proof of concept: talk to iGPSPORT bike lights (VS/TL series) over BLE.

Two protocol generations, both framed like the bike computer (20-byte header +
protobuf) on the FIRST channel (…ca9e):
  - "light"  (service 105): TL30, VS800, VS1200 (names matched exactly)
  - "light2" (service 106): VS500/VS800S/VS1200S/VS1800(S), TL50, …

Usage:
  light.py scan
  light.py probe [--name VS1200S] [--switch]   read everything; --switch also
                                               toggles the mode once and back
  light.py set-mode --name VS1200S MODE        MODE = number (see probe output)
"""
from __future__ import annotations

import argparse
import asyncio
import logging
import struct
import sys

from bleak import BleakClient, BleakScanner

from igp import Device, frame, pb_bytes, pb_decode, pb_int

log = logging.getLogger("light")

BATTERY_LEVEL = "00002a19-0000-1000-8000-00805f9b34fb"
DIS = {  # device information service
    "model": "00002a24-0000-1000-8000-00805f9b34fb",
    "serial": "00002a25-0000-1000-8000-00805f9b34fb",
    "firmware": "00002a26-0000-1000-8000-00805f9b34fb",
    "hardware": "00002a27-0000-1000-8000-00805f9b34fb",
    "software": "00002a28-0000-1000-8000-00805f9b34fb",
    "manufacturer": "00002a29-0000-1000-8000-00805f9b34fb",
}

PST_LIGHT, PST_BLE_LIGHT = 105, 106
POT_SET, POT_GET = 1, 2
OLD_LIGHTS = {"TL30", "VS1200", "VS800"}
LIGHT_NAMES = ("VS", "TL", "SR", "ET")

# --- light2 (service 106) -------------------------------------------------------
BLS = {0: "LIGHT_CFG", 1: "MODE_SUP", 2: "MODE_CUR", 3: "CUSTOME_MODE", 4: "SMT_CONFIG",
       5: "LEFT_TIME", 6: "BAT_PCT", 7: "MODE_ENABLE", 8: "CONFIG_RESPECTIVE", 9: "RIDE_CFG"}
BLM = {0: "OFF", 1: "HIGH", 2: "MID", 3: "LOW", 4: "HIGH_BLINK", 5: "LOW_BLINK", 6: "GRADIENT",
       7: "HBEAM_HSTEADY", 8: "HBEAM_MSTEADY", 9: "HBEAM_LSTEADY", 10: "LBEAM_HSTEADY",
       11: "LBEAM_MSTEADY", 12: "LBEAM_LSTEADY", 13: "ROTATION", 14: "LEFT_TURN", 15: "RIGHT_TURN",
       16: "SUPERHIGH", 17: "SOS", 18: "COMET", 19: "WATERFALL", 20: "PINWHEEL",
       **{32 + i: f"SPECIAL_{i + 1}" for i in range(10)}, **{64 + i: f"CUSTOM_{i + 1}" for i in range(12)}}
BLCS = {0: "ROUTE", 1: "RIDE_SYNC", 2: "BRAKE_LIGHT", 3: "AUTO_LIGHT", 4: "AUTO_SLEEP", 5: "SYNC_OFF",
        6: "TEAM_RIDE", 7: "RADAR", 8: "AUTO_START", 9: "LUMEN_VARY", 10: "ANGEL_VARY", 11: "HL_BEAM",
        12: "AUTO_TURN", 13: "AUTO_LOW", 14: "SLP_VARY", 15: "AUTO_LOWBAT", 16: "INTELL_SAVING",
        17: "KNOCK_TRANS", 18: "AUTO_LOOP", 19: "STOP_FLASH", 20: "AD_WARN", 21: "RADAR_WARN"}
CFG_STATUS = {0: "OFF", 1: "ON", 2: "FOLLOW"}
BLT = {0: "TAIL", 1: "FRONT", 2: "HEAD", 3: "LEFT", 4: "RIGHT", 5: "TIRE", 6: "PACK", 7: "PEDAL",
       8: "FRAME", 9: "SPOKE", 10: "RADAR", 11: "TURN", 12: "FLASH"}

# --- light (service 105) ----------------------------------------------------------
PLS = {1: "LIGHT_TYPE", 6: "MODE_SUP", 7: "CURRENT", 8: "CUSTOME", 9: "CUSTOME_SET",
       14: "AUTO_CONFIG", 15: "SLEEP_FOLLOW", 16: "AUTOLIGHT_FOLLOW", 17: "SYC_OFF",
       18: "REMAINING_TIME", 19: "CFG_SUP"}
PLM = {0: "UNSPECIFIED", 1: "HIGH", 2: "MID", 3: "LOW", 4: "HIGH_BLINK", 5: "LOW_BLINK",
       6: "GRADIENT", 7: "CUSTOM", 20: "OFF"}
PLCS = {1: "ROUTE", 2: "RIDE_SYNC", 3: "BRAKE_LIGHT", 4: "SYNC_LIGHT", 5: "SYNC_SLEEP", 6: "SYNC_OFF",
        7: "TEAM_RIDE", 8: "RADAR"}
AUTO_CFG = {1: "FOLLOW", 2: "SELF", 3: "OFF"}


def first(m: dict, f: int, default=None):
    return m.get(f, [default])[0]


def describe2(sub: int, m: dict) -> list[str]:
    """Human-readable lines for a light2 response (blt_message_format)."""
    out = []
    if 5 in m:
        s = pb_decode(first(m, 5))
        out.append(f"light type {BLT.get(first(s, 1, 0), first(s, 1, 0))}, count {first(s, 2, 0)}")
    for raw in m.get(6, []):
        s = pb_decode(raw)
        mode = first(s, 1, 0)
        editable = pb_decode(first(s, 4)).get(1, [0])[0] if 4 in s else 0
        out.append(f"mode {mode:3d} {BLM.get(mode, '?'):14s} type={'custom' if first(s, 2, 0) else 'normal'}"
                   f" enabled={bool(first(s, 3, 0))} editable={bool(editable)}")
    for raw in m.get(9, []):
        s = pb_decode(raw)
        cfg = first(s, 1, 0)
        ud = pb_decode(first(s, 3)) if 3 in s else None
        out.append(f"config {cfg:2d} {BLCS.get(cfg, '?'):14s} status={CFG_STATUS.get(first(s, 2, 0), first(s, 2, 0))}"
                   + (f" user_data={first(ud, 1, 0)}" if ud is not None else ""))
    if 13 in m:
        mode = first(pb_decode(first(m, 13)), 1, 0)
        out.append(f"current mode {mode} {BLM.get(mode, '?')}")
    if 14 in m:
        out.append(f"remaining time {first(pb_decode(first(m, 14)), 1, 0)}")
    if 15 in m:
        out.append(f"battery (BAT_PCT) {first(pb_decode(first(m, 15)), 13, 0)} %")
    if 16 in m:
        for raw in pb_decode(first(m, 16)).get(1, []):
            s = pb_decode(raw)
            out.append(f"ride cfg {s}")
    known = {1, 2, 3, 4, 5, 6, 9, 13, 14, 15, 16}
    for f in sorted(set(m) - known):
        out.append(f"field {f}: {m[f]}")
    return out


def describe1(sub: int, m: dict) -> list[str]:
    """Human-readable lines for an old light response (peripheral_light_format)."""
    if 5 not in m:
        return [f"(no message) {m}"]
    s = pb_decode(first(m, 5))
    out = []
    if 1 in s:
        modes = s[1] if not isinstance(s[1][0], bytes) else list(s[1][0])  # packed repeated enum
        out.append("modes supported: " + ", ".join(f"{x} {PLM.get(x, '?')}" for x in modes))
    if 2 in s:
        out.append(f"current mode {first(s, 2)} {PLM.get(first(s, 2), '?')}")
    if 5 in s:
        a = pb_decode(first(s, 5))
        out.append(f"auto config: auto_light={AUTO_CFG.get(first(a, 1, 0), first(a, 1, 0))} brake={first(a, 2)}"
                   f" team_ride={first(a, 3)} auto_sleep={AUTO_CFG.get(first(a, 4, 0), first(a, 4, 0))}"
                   f" sleep_cnt={first(a, 5)} sync_off={first(a, 6)} auto_pwr={a.get(7)} auto_low={a.get(8)}")
    if 8 in s:
        out.append(f"remaining time {first(s, 8)}")
    if 10 in s:
        out.append(f"light type {first(s, 10)}")
    if 11 in s:
        cfgs = s[11] if not isinstance(s[11][0], bytes) else list(s[11][0])
        out.append("configs supported: " + ", ".join(f"{x} {PLCS.get(x, '?')}" for x in cfgs))
    for f in sorted(set(s) - {1, 2, 5, 8, 10, 11}):
        out.append(f"field {f}: {s[f]}")
    return out


class Light:
    def __init__(self, client: BleakClient, name: str):
        self.c = client
        self.name = name
        self.old = name in OLD_LIGHTS
        self.svc = PST_LIGHT if self.old else PST_BLE_LIGHT
        self.d = Device(client)

    async def start(self):
        await self.d.start()

    async def request(self, op: int, sub: int, body: bytes = b"", timeout=5.0):
        """Sends one request; returns (header bytes, decoded payload) or None on timeout."""
        if self.old:
            msg = pb_int(1, self.svc) + pb_int(2, op) + pb_int(3, sub) + (pb_bytes(5, body) if body else b"")
        else:
            msg = pb_int(1, self.svc) + pb_int(2, op) + pb_int(3, sub) + body
        await self.d.send("first", frame(self.svc, sub, op, msg))
        loop = asyncio.get_running_loop()
        end = loop.time() + timeout
        while True:
            try:
                ch, p = await asyncio.wait_for(self.d.packets.get(), end - loop.time())
            except asyncio.TimeoutError:
                return None
            if len(p) >= 20 and p[1] == self.svc and p[2] in (sub, 0xFF if sub == 0 else sub) and p[4] == op:
                size = struct.unpack_from(">H", p, 7)[0]
                return p[:20], pb_decode(p[20:20 + size]) if size else {}
            log.info("other packet on %s: %s", ch, p[:40].hex())

    async def get(self, sub: int) -> dict | None:
        names = PLS if self.old else BLS
        r = await self.request(POT_GET, sub)
        label = f"GET {sub} {names.get(sub, '?')}"
        if r is None:
            print(f"  {label}: no answer")
            return None
        hdr, m = r
        print(f"  {label}: header {hdr.hex()}")
        for line in (describe1 if self.old else describe2)(sub, m):
            print(f"      {line}")
        return m

    async def set_mode(self, mode: int) -> int | None:
        if self.old:
            r = await self.request(POT_SET, 7, pb_int(2, mode))
        else:
            r = await self.request(POT_SET, 2, pb_bytes(13, pb_int(1, mode)))
        if r is None:
            print(f"  SET mode {mode}: no answer")
            return None
        hdr, m = r
        print(f"  SET mode {mode}: header {hdr.hex()} payload {m}")
        return hdr[7]

    async def current_mode(self) -> int | None:
        r = await self.request(POT_GET, 7 if self.old else 2)
        if r is None:
            return None
        m = r[1]
        if self.old:
            return first(pb_decode(first(m, 5, b"")), 2) if 5 in m else None
        return first(pb_decode(first(m, 13, b"")), 1, 0) if 13 in m else None


async def read_gatt_info(c: BleakClient):
    for label, uuid in [("battery", BATTERY_LEVEL), *DIS.items()]:
        try:
            v = await c.read_gatt_char(uuid)
            print(f"  {label}: {v[0]} %" if label == "battery" else f"  {label}: {v.decode(errors='replace')}")
        except Exception as e:
            log.debug("%s: %s", label, e)
    print("  services:")
    for s in c.services:
        print(f"    {s.uuid}  " + " ".join(f"{ch.uuid[4:8]}({','.join(ch.properties)})" for ch in s.characteristics))


async def find_lights(timeout=10.0):
    found = await BleakScanner.discover(timeout=timeout, return_adv=True)
    out = []
    for d, ad in found.values():
        name = d.name or ad.local_name or ""
        if name.upper().startswith(LIGHT_NAMES):
            out.append((d, name, ad.rssi))
    return sorted(out, key=lambda x: -x[2])


async def cmd_scan(_args):
    lights = await find_lights()
    if not lights:
        print("No lights found. Are they switched on (and not connected to the phone)?")
    for d, name, rssi in lights:
        print(f"{rssi:5d}  {d.address}  {name}")


async def probe_one(d, name: str, switch: bool):
    print(f"\n=== {name} ({d.address})")
    async with BleakClient(d) as c:
        await read_gatt_info(c)
        light = Light(c, name)
        await light.start()
        print(f"  protocol: {'light (105)' if light.old else 'light2 (106)'}")
        subs = [1, 6, 7, 8, 14, 18, 19] if light.old else [0, 1, 2, 4, 5, 6, 9]
        for sub in subs:
            await light.get(sub)
        if switch:
            cur = await light.current_mode()
            modes = await light.get(6 if light.old else 1) or {}
            if light.old:
                s = pb_decode(first(modes, 5, b"")) if 5 in modes else {}
                cands = s.get(1, [])
                cands = list(cands[0]) if cands and isinstance(cands[0], bytes) else cands
            else:
                cands = [first(pb_decode(r), 1, 0) for r in modes.get(6, []) if first(pb_decode(r), 3, 0)]
            other = next((x for x in cands if x not in (cur, 0, 20)), None)
            print(f"  switch test: current {cur}, trying {other}")
            if cur is not None and other is not None:
                await light.set_mode(other)
                await asyncio.sleep(2)
                print(f"  now: {await light.current_mode()}")
                await light.set_mode(cur)
                await asyncio.sleep(1)
                print(f"  back: {await light.current_mode()}")


async def cmd_probe(args):
    lights = await find_lights()
    if args.name:
        lights = [x for x in lights if args.name.lower() in x[1].lower()]
    if not lights:
        sys.exit("No lights found. Are they switched on (and not connected to the phone)?")
    for d, name, rssi in lights:
        print(f"found {name} {d.address} rssi {rssi}")
    for d, name, _ in lights:
        try:
            await probe_one(d, name, args.switch)
        except Exception as e:
            print(f"  failed: {e!r}")


async def cmd_set_mode(args):
    lights = [x for x in await find_lights() if args.name.lower() in x[1].lower()]
    if not lights:
        sys.exit(f"No light matching '{args.name}'.")
    d, name, _ = lights[0]
    async with BleakClient(d) as c:
        light = Light(c, name)
        await light.start()
        await light.set_mode(args.mode)
        print(f"current: {await light.current_mode()}")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("-v", action="store_true")
    sub = ap.add_subparsers(dest="cmd", required=True)
    sub.add_parser("scan")
    p = sub.add_parser("probe")
    p.add_argument("--name")
    p.add_argument("--switch", action="store_true")
    p = sub.add_parser("set-mode")
    p.add_argument("--name", required=True)
    p.add_argument("mode", type=int)
    args = ap.parse_args()
    logging.basicConfig(level=logging.DEBUG if args.v else logging.WARNING, format="%(name)s %(message)s")
    asyncio.run({"scan": cmd_scan, "probe": cmd_probe, "set-mode": cmd_set_mode}[args.cmd](args))


if __name__ == "__main__":
    main()
