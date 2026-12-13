#!/usr/bin/env python3
"""محرك شروق موحّد بالثانية: فلكي (pvlib SPA) + انكسار (pvlib) + تكوير الأرض + أفق التضاريس (SRTM).

يقارن النتيجة بعمود الشروق في PrayerData.kt يوماً بالثانية، ويكتب التقرير في مجلد reports/.
"""
from __future__ import annotations

import csv
import gzip
import json
import math
import re
import urllib.request
from datetime import date, datetime, time, timedelta, timezone
from pathlib import Path

import numpy as np
import pandas as pd
import pvlib
from scipy.ndimage import distance_transform_edt
from scipy.optimize import brentq

LAT, LON, ALT_M = 35.520968, 43.472522, 195.0
TZ_HOURS = 3.0
YEAR = 2024            # سنة كبيسة لتطابق 366 صفاً في الجدول
EARTH_R = 6_371_000.0
K_REF = 0.13
SUN_R = 0.2666
EYE_M = 1.7
RANGE_M = 45_000.0
STEP_M = 30.0
BEARING_STEP = 0.25
SAMPLE_S = 5
OUT = Path("reports")
CACHE = Path(".dem_cache")
PRAYER = Path("app/src/main/kotlin/com/moakete/PrayerData.kt")


# ── التحميل والعينات من SRTM ──

def load_tile(a: int, b: int) -> np.ndarray:
    ns = "N" if a >= 0 else "S"
    ew = "E" if b >= 0 else "W"
    name = f"{ns}{abs(a):02d}{ew}{abs(b):03d}"
    path = CACHE / f"{name}.hgt"
    if not path.exists():
        CACHE.mkdir(exist_ok=True)
        url = f"https://elevation-tiles-prod.s3.amazonaws.com/skadi/{ns}{abs(a):02d}/{name}.hgt.gz"
        req = urllib.request.Request(url, headers={"User-Agent": "moakete-solar-engine/3.0"})
        with urllib.request.urlopen(req, timeout=300) as r:
            path.write_bytes(gzip.decompress(r.read()))
    raw = np.frombuffer(path.read_bytes(), dtype=">i2")
    side = math.isqrt(raw.size)
    if side * side != raw.size:
        raise RuntimeError(f"حجم ملف غير صالح: {name}")
    dem = raw.reshape(side, side).astype(np.float32)
    bad = dem == -32768
    if bad.any():
        idx = distance_transform_edt(bad, return_distances=False, return_indices=True)
        dem[bad] = dem[tuple(i[bad] for i in idx)]
    return dem


def sample_dem(tiles: dict, lat: np.ndarray, lon: np.ndarray) -> np.ndarray:
    out = np.full(lat.shape, np.nan, dtype=np.float64)
    tla = np.floor(lat).astype(int)
    tlo = np.floor(lon).astype(int)
    for (a, b), dem in tiles.items():
        m = (tla == a) & (tlo == b)
        if not m.any():
            continue
        side = dem.shape[0]
        row = np.clip(np.rint((a + 1 - lat[m]) * (side - 1)).astype(int), 0, side - 1)
        col = np.clip(np.rint((lon[m] - b) * (side - 1)).astype(int), 0, side - 1)
        out[m] = dem[row, col]
    if np.isnan(out).any():
        raise RuntimeError("نقاط خارج البلاطات المحمّلة")
    return out


# ── محرك التضاريس ──

def horizon_profile(tiles: dict, ground_m: float) -> np.ndarray:
    dists = np.arange(STEP_M, RANGE_M + STEP_M, STEP_M)
    bearings = np.radians(np.arange(0.0, 360.0, BEARING_STEP))
    lat0 = math.radians(LAT)
    lat = LAT + np.degrees(np.outer(np.cos(bearings), dists) / EARTH_R)
    lon = LON + np.degrees(np.outer(np.sin(bearings), dists) / (EARTH_R * math.cos(lat0)))
    terrain = sample_dem(tiles, lat, lon)
    curvature = (1.0 - K_REF) * dists**2 / (2.0 * EARTH_R)
    relief = terrain - (ground_m + EYE_M) - curvature[None, :]
    return np.degrees(np.arctan2(relief, dists[None, :])).max(axis=1)


def horizon_at(horizon: np.ndarray, az: np.ndarray) -> np.ndarray:
    b = np.arange(len(horizon)) * BEARING_STEP
    return np.interp(az, np.append(b, 360.0), np.append(horizon, horizon[0]))


# ── المحرك الفلكي + الانكسار (pvlib) ──

def sun(times_utc: pd.DatetimeIndex, alt_m: float):
    p = float(pvlib.atmosphere.alt2pres(alt_m))
    sp = pvlib.solarposition.get_solarposition(
        times_utc, LAT, LON, altitude=alt_m, pressure=p, temperature=15.0, method="nrel_numpy",
    )
    return sp["apparent_elevation"].to_numpy(float), sp["azimuth"].to_numpy(float) % 360.0


# ── الشروق المستقر فوق الأفق ──

def sunrise_utc(day: date, horizon, alt_m: float) -> datetime:
    start = datetime.combine(day, time(0, 0), tzinfo=timezone.utc) - timedelta(hours=TZ_HOURS)
    t = pd.date_range(start, periods=12 * 3600 // SAMPLE_S + 1, freq=f"{SAMPLE_S}s")
    el, az = sun(t, alt_m)
    hor = np.zeros_like(el) if horizon is None else horizon_at(horizon, az)
    vis = el + SUN_R - hor
    cross = np.flatnonzero((vis[:-1] < 0) & (vis[1:] >= 0))
    if cross.size == 0:
        raise RuntimeError(f"لا تقاطع شروق في {day}")
    i = int(cross[-1])

    def f(sec: float) -> float:
        e, a = sun(pd.DatetimeIndex([start + timedelta(seconds=sec)]), alt_m)
        h = 0.0 if horizon is None else float(horizon_at(horizon, a)[0])
        return float(e[0]) + SUN_R - h

    s = brentq(f, i * SAMPLE_S, (i + 1) * SAMPLE_S, xtol=0.01)
    return start + timedelta(seconds=float(s))


def local_seconds(dt_utc: datetime) -> float:
    loc = dt_utc + timedelta(hours=TZ_HOURS)
    return loc.hour * 3600 + loc.minute * 60 + loc.second + loc.microsecond / 1e6


# ── الجدول المرجعي ──

def parse_table() -> dict[date, int]:
    src = PRAYER.read_text(encoding="utf-8")
    months = re.findall(r"val\s+month(\d+)\s*=\s*arrayOf\((.*?)\n\)", src, re.S)
    if len(months) != 12:
        raise RuntimeError(f"عدد المصفوفات الشهرية {len(months)} بدل 12")
    out: dict[date, int] = {}
    for m, body in months:
        vals = re.findall(r'"(\d{2}:\d{2})"', body)
        for d, i in enumerate(range(0, len(vals), 6), start=1):
            row = vals[i:i + 6]
            if len(row) != 6:
                raise RuntimeError(f"صف ناقص في الشهر {m}")
            hh, mm = map(int, row[1].split(":"))
            out[date(YEAR, int(m), d)] = hh * 3600 + mm * 60
    if len(out) != 366:
        raise RuntimeError(f"عدد الأيام {len(out)} بدل 366")
    return out


# ── التشغيل والتقرير ──

def stats(err: np.ndarray) -> dict:
    a = np.abs(err)
    return {
        "days": int(a.size),
        "mean_signed_s": round(float(err.mean()), 2),
        "mae_s": round(float(a.mean()), 2),
        "median_s": round(float(np.median(a)), 2),
        "p95_s": round(float(np.percentile(a, 95)), 2),
        "max_s": round(float(a.max()), 2),
        "within_30s_pct": round(float((a <= 30).mean() * 100), 2),
        "within_60s_pct": round(float((a <= 60).mean() * 100), 2),
    }


def main() -> None:
    OUT.mkdir(exist_ok=True)
    table = parse_table()
    tiles = {}
    for a in range(math.floor(LAT - 0.6), math.floor(LAT + 0.6) + 1):
        for b in range(math.floor(LON - 0.7), math.floor(LON + 0.7) + 1):
            tiles[(a, b)] = load_tile(a, b)
    ground = float(sample_dem(tiles, np.array([LAT]), np.array([LON]))[0])
    horizon = horizon_profile(tiles, ground)

    rows = []
    for day, table_s in sorted(table.items()):
        flat_s = local_seconds(sunrise_utc(day, None, ALT_M))
        terr_s = local_seconds(sunrise_utc(day, horizon, ALT_M))
        rows.append({
            "date": day.isoformat(),
            "table_s": table_s,
            "flat_s": round(flat_s, 2),
            "terrain_s": round(terr_s, 2),
            "err_flat_s": round(table_s - flat_s, 2),
            "err_terrain_s": round(table_s - terr_s, 2),
            "terrain_effect_s": round(terr_s - flat_s, 2),
        })

    with (OUT / "daily_comparison.csv").open("w", newline="", encoding="utf-8") as f:
        w = csv.DictWriter(f, fieldnames=list(rows[0]))
        w.writeheader()
        w.writerows(rows)

    err_t = np.array([r["err_terrain_s"] for r in rows])
    err_f = np.array([r["err_flat_s"] for r in rows])
    summary = {
        "site": {"lat": LAT, "lon": LON, "alt_m": ALT_M, "ground_dem_m": round(ground, 1)},
        "tz": f"UTC+{TZ_HOURS:g}",
        "table_year_mapping": YEAR,
        "engines": ["pvlib SPA + apparent refraction", "SRTM horizon 360 bearings @0.25deg, 45km",
                    "earth curvature k=0.13", "persistent upper-limb crossing (5s scan + brentq)"],
        "terrain_model": stats(err_t),
        "flat_model": stats(err_f),
        "terrain_helps": bool(np.abs(err_t).mean() < np.abs(err_f).mean()),
    }
    (OUT / "summary.json").write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding="utf-8")

    worst = sorted(rows, key=lambda r: -abs(r["err_terrain_s"]))[:15]
    t = summary["terrain_model"]
    fl = summary["flat_model"]
    lines = [
        "# تقرير اختبار محرك الشروق الموحّد",
        "",
        f"الموقع: {LAT}, {LON}، ارتفاع {ALT_M} م. الأرض من SRTM: {ground:.1f} م.",
        "",
        "| المقياس | مسطح (بدون تضاريس) | مع التضاريس |",
        "|---|---|---|",
    ]
    for k, label in [("mae_s", "متوسط الخطأ (ث)"), ("max_s", "أكبر خطأ (ث)"),
                     ("within_30s_pct", "نسبة الأيام ضمن 30 ث"),
                     ("within_60s_pct", "نسبة الأيام ضمن 60 ث")]:
        lines.append(f"| {label} | {fl[k]} | {t[k]} |")
    lines += ["", f"هل التضاريس تحسّن النتيجة؟ **{'نعم' if summary['terrain_helps'] else 'لا'}**", "",
              "## أسوأ 15 يوماً (مع التضاريس)", "",
              "| اليوم | الجدول | المحسوب | الخطأ (ث) |", "|---|---|---|---|"]
    for r in worst:
        lines.append(f"| {r['date']} | {r['table_s']} | {r['terrain_s']:.0f} | {r['err_terrain_s']:.0f} |")
    (OUT / "solar_report.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(json.dumps(summary, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
