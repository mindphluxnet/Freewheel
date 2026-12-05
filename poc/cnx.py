"""GPX -> CNX (iGPSPORT route format), modelled on the vendor app's CnxUtil.

CNX is a small XML document. <Tracks> holds the polyline: the first point is
absolute "lat,lon,ele"; the second is the first difference and every further
point the second difference (p[i] - 2*p[i-1] + p[i-2]) of lat/lon in 1e-7 deg.
The third component is the first difference of elevation in whole metres.
"""
from __future__ import annotations

import math
import xml.etree.ElementTree as ET

SCALE = 10_000_000


def _trunc7(v: float) -> float:
    p = 10 ** 7
    return (math.floor(v * p) if v >= 0 else math.ceil(v * p)) / p


def read_gpx(path: str) -> tuple[str | None, list[tuple[float, float, float | None]]]:
    root = ET.parse(path).getroot()
    ns = root.tag[:root.tag.index("}") + 1] if root.tag.startswith("{") else ""
    name_el = root.find(f".//{ns}trk/{ns}name")
    if name_el is None:
        name_el = root.find(f".//{ns}rte/{ns}name")
    pts = []
    for tag in ("trkpt", "rtept"):
        for p in root.iter(f"{ns}{tag}"):
            ele = p.find(f"{ns}ele")
            pts.append((float(p.get("lat")), float(p.get("lon")),
                        float(ele.text) if ele is not None and ele.text else None))
        if pts:
            break
    return (name_el.text if name_el is not None else None), pts


def stats(pts) -> tuple[float, float]:
    """(distance m, ascent m)"""
    dist = asc = 0.0
    for (la1, lo1, e1), (la2, lo2, e2) in zip(pts, pts[1:]):
        p1, p2 = math.radians(la1), math.radians(la2)
        a = math.sin((p2 - p1) / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(math.radians(lo2 - lo1) / 2) ** 2
        dist += 2 * 6371000 * math.asin(math.sqrt(a))
        if e1 is not None and e2 is not None and e2 > e1:
            asc += e2 - e1
    return dist, asc


def encode_tracks(pts, with_elevation: bool = False) -> str:
    la = [_trunc7(p[0]) for p in pts]
    lo = [_trunc7(p[1]) for p in pts]
    el = [(p[2] or 0.0) if with_elevation else 0.0 for p in pts]
    out = [f"{la[0]!r},{lo[0]!r},{el[0]!r}"]
    for i in range(1, len(pts)):
        if i == 1:
            dla, dlo = la[1] - la[0], lo[1] - lo[0]
        else:
            dla = la[i] - 2 * la[i - 1] + la[i - 2]
            dlo = lo[i] - 2 * lo[i - 1] + lo[i - 2]
        out.append(f"{round(dla * SCALE)},{round(dlo * SCALE)},{int(el[i] - el[i - 1])}")
    return ";".join(out)


def to_cnx(pts, with_elevation: bool = False) -> bytes:
    dist, _asc = stats(pts)
    lines = [
        "<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>",
        "<Route>",
        "  <Id>0</Id>",
        f"  <Distance>{dist / 1000:.1f}</Distance>",
        "  <Ascent>0</Ascent>",
        "  <Descent>0</Descent>",
        "  <Encode>2</Encode>",
        "  <Lang>0</Lang>",
        f"  <TracksCount>{len(pts)}</TracksCount>",
        f"  <Tracks>{encode_tracks(pts, with_elevation)}</Tracks>",
        "  <Navs />",
        "  <PointsCount>0</PointsCount>",
        "  <Points />",
        "</Route>",
    ]
    return "\n".join(lines).encode("utf-8")


def decode_tracks(s: str) -> list[tuple[float, float]]:
    """Inverse of encode_tracks (for verification)."""
    parts = [p.split(",") for p in s.split(";")]
    la, lo = [float(parts[0][0])], [float(parts[0][1])]
    for i, (a, b, _e) in enumerate(parts[1:], start=1):
        a, b = int(a) / SCALE, int(b) / SCALE
        if i == 1:
            la.append(la[0] + a); lo.append(lo[0] + b)
        else:
            la.append(a + 2 * la[-1] - la[-2]); lo.append(b + 2 * lo[-1] - lo[-2])
    return list(zip(la, lo))
