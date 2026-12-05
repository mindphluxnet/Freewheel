#!/usr/bin/env python3
"""Minimal FIT validator: checks CRCs, counts messages, prints session summary."""
from __future__ import annotations

import datetime as dt
import os
import struct
import sys
from collections import Counter

CRC_TABLE = [0x0000, 0xCC01, 0xD801, 0x1400, 0xF001, 0x3C00, 0x2800, 0xE401,
             0xA001, 0x6C00, 0x7800, 0xB401, 0x5000, 0x9C01, 0x8801, 0x4400]


def fit_crc(data: bytes, crc: int = 0) -> int:
    for b in data:
        for nib in (b & 0xF, b >> 4):
            tmp = CRC_TABLE[crc & 0xF]
            crc = ((crc >> 4) & 0x0FFF) ^ tmp ^ CRC_TABLE[nib]
    return crc


BASE = {0x00: "B", 0x01: "b", 0x02: "B", 0x83: "h", 0x84: "H", 0x85: "i", 0x86: "I",
        0x88: "f", 0x89: "d", 0x0A: "B", 0x8B: "H", 0x8C: "I", 0x8E: "q", 0x8F: "Q", 0x90: "Q"}
MESG = {0: "file_id", 18: "session", 19: "lap", 20: "record", 21: "event", 23: "device_info",
        34: "activity", 49: "file_creator", 12: "sport", 22: "device_settings", 13: "zones_target"}
FIT_EPOCH = 631065600
SEMI = 180 / 2 ** 31


def parse(path: str):
    buf = open(path, "rb").read()
    hsize = buf[0]
    _proto, _prof, dsize, magic = struct.unpack_from("<BHI4s", buf, 1)
    assert magic == b".FIT", "no .FIT magic"
    if hsize == 14:
        hcrc = struct.unpack_from("<H", buf, 12)[0]
        print(f"header CRC  {'ok' if hcrc in (0, fit_crc(buf[:12])) else 'BAD'}")
    end = hsize + dsize
    fcrc = struct.unpack_from("<H", buf, end)[0]
    print(f"file CRC    {'ok' if fit_crc(buf[:end]) == fcrc else 'BAD'}  ({len(buf)} B, data {dsize} B)")

    defs, counts, sessions, points, i = {}, Counter(), [], [], hsize
    while i < end:
        h = buf[i]; i += 1
        if h & 0x80:  # compressed timestamp header
            local, is_def, dev = (h >> 5) & 3, False, False
        else:
            local, is_def, dev = h & 0xF, bool(h & 0x40), bool(h & 0x20)
        if is_def:
            arch = buf[i + 1]
            gnum = struct.unpack_from("<H" if arch == 0 else ">H", buf, i + 2)[0]
            n = buf[i + 4]; i += 5
            fields = [tuple(buf[i + 3 * k:i + 3 * k + 3]) for k in range(n)]; i += 3 * n
            dsz = 0
            if dev:
                nd = buf[i]; i += 1
                dsz = sum(buf[i + 3 * k + 1] for k in range(nd)); i += 3 * nd
            defs[local] = (gnum, "<" if arch == 0 else ">", fields, dsz)
        else:
            gnum, endian, fields, dsz = defs[local]
            counts[MESG.get(gnum, gnum)] += 1
            vals = {}
            for fnum, size, bt in fields:
                raw = buf[i:i + size]; i += size
                fmt = BASE.get(bt)
                if fmt and struct.calcsize(fmt) == size:
                    vals[fnum] = struct.unpack(endian + fmt, raw)[0]
            i += dsz
            if gnum == 18:
                sessions.append(vals)
            elif gnum == 20 and vals.get(0, 0x7FFFFFFF) != 0x7FFFFFFF:
                points.append((vals[0] * SEMI, vals[1] * SEMI,
                               vals[2] / 5 - 500 if vals.get(2, 0xFFFF) != 0xFFFF else None))
    print("messages   ", dict(counts.most_common()))
    for s in sessions:
        start = dt.datetime.fromtimestamp(s.get(2, 0) + FIT_EPOCH).astimezone()
        print(f"session     start {start:%Y-%m-%d %H:%M}, sport {s.get(5)}, "
              f"distance {s.get(9, 0) / 100000:.2f} km, elapsed {s.get(7, 0) / 1000 / 60:.1f} min, "
              f"moving {s.get(8, 0) / 1000 / 60:.1f} min, avg {s.get(14, 0) * 3.6 / 1000:.1f} km/h, "
              f"ascent {s.get(22)} m")
    print(f"gps points  {len(points)}")
    return points


def write_gpx(points, path, name, step=5):
    pts = points[::step] + ([points[-1]] if (len(points) - 1) % step else [])
    with open(path, "w", encoding="utf-8") as fh:
        fh.write('<?xml version="1.0" encoding="UTF-8"?>\n'
                 '<gpx version="1.1" creator="igp-poc" xmlns="http://www.topografix.com/GPX/1/1">\n'
                 f'<trk><name>{name}</name><trkseg>\n')
        for lat, lon, ele in pts:
            e = f"<ele>{ele:.1f}</ele>" if ele is not None else ""
            fh.write(f'<trkpt lat="{lat:.6f}" lon="{lon:.6f}">{e}</trkpt>\n')
        fh.write("</trkseg></trk></gpx>\n")
    print(f"wrote {path} ({len(pts)} points)")


if __name__ == "__main__":
    import argparse
    ap = argparse.ArgumentParser()
    ap.add_argument("files", nargs="+")
    ap.add_argument("--gpx", help="write track of the (single) input file as GPX route")
    a = ap.parse_args()
    for p in a.files:
        print(p)
        pts = parse(p)
        if a.gpx:
            write_gpx(pts, a.gpx, os.path.splitext(os.path.basename(a.gpx))[0])
