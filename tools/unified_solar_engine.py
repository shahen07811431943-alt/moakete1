#!/usr/bin/env python3
"""محرك شروق موحّد: فلكي + انكسار + تكوير الأرض + أفق التضاريس (SRTM).

كل مكوّن معزول في دالة، ويمكن تعطيله لقياس أثره.
التحقق: مقارنة عمود الشروق في PrayerData.kt بالحساب، يومياً على السنة.
"""
from __future__ import annotations

import math
from datetime import date, datetime, time, timedelta, timezone

import numpy as np
import pandas as pd
import pvlib
from scipy.optimize import brentq

LAT, LON, ALT_M = 35.520968, 43.472522, 195.0
TZ_HOURS = 3.0
EARTH_R = 6_371_000.0
K_REFRACTION = 0.13          # انكسار جوي فعلي متوسط (منحنى نصف القطر الفعّال)
SUN_RADIUS_DEG = 0.2666      # نصف قطر الشمس الظاهري
EYE_M = 1.7
RANGE_M = 45_000
STEP_M = 30.0
BEARING_STEP = 0.25


# ── 1) المحرك الفلكي ─────────────────────────────────────────────
def sun_apparent(instants_utc: pd.DatetimeIndex, alt_m: float):
    """ارتفاع ظاهري (بعد الانكسار الجوي المحسوب من pvlib) وسمت."""
    pressure = float(pvlib.atmosphere.alt2pres(alt_m))
    sp = pvlib.solarposition.get_solarposition(
        instants_utc, LAT, LON, altitude=alt_m,
        pressure=pressure, temperature=15.0, method="nrel_numpy",
    )
    return sp["apparent_elevation"].to_numpy(), sp["azimuth"].to_numpy() % 360.0


# ── 2) محرك التضاريس: أفق حقيقي من SRTM ─────────────────────────
def horizon_profile(dem_lookup, ground_m: float) -> np.ndarray:
    """زاوية الأفق لكل اتجاه، بعد تصحيح التكوير والانكسار.

    dem_lookup(lat, lon) -> ارتفاع بالمتر. يُمرَّر من طبقة تحميل DEM.
    """
    dists = np.arange(STEP_M, RANGE_M + STEP_M, STEP_M)
    n_b = int(round(360.0 / BEARING_STEP))
    out = np.empty(n_b, dtype=float)
    curvature_drop = (1.0 - K_REFRACTION) * dists**2 / (2.0 * EARTH_R)  # ← محرك التكوير
    for i in range(n_b):
        b = math.radians(i * BEARING_STEP)
        lat = LAT + np.degrees(dists * math.cos(b) / EARTH_R)
        lon = LON + np.degrees(dists * math.sin(b) / (EARTH_R * math.cos(math.radians(LAT))))
        terrain = np.array([dem_lookup(la, lo) for la, lo in zip(lat, lon)])
        relief = terrain - (ground_m + EYE_M) - curvature_drop
        out[i] = np.degrees(np.arctan2(relief, dists)).max()
    return out


# ── 3) الشروق المستقر فوق الأفق ─────────────────────────────────
def sunrise_utc(day: date, horizon: np.ndarray | None, alt_m: float) -> datetime:
    """آخر تقاطع صاعد لحافة الشمس العليا فوق الأفق قبل الظهر."""
    start = datetime.combine(day, time(0, 0), tzinfo=timezone.utc) - timedelta(hours=TZ_HOURS)
    t = pd.date_range(start, periods=12 * 3600 // 5 + 1, freq="5s")
    elev, az = sun_apparent(t, alt_m)
    if horizon is None:
        hor = np.zeros_like(elev)
    else:
        bearings = np.arange(len(horizon)) * BEARING_STEP
        hor = np.interp(az, np.append(bearings, 360.0), np.append(horizon, horizon[0]))
    vis = elev + SUN_RADIUS_DEG - hor
    rising = np.flatnonzero((vis[:-1] < 0) & (vis[1:] >= 0))
    if rising.size == 0:
        raise RuntimeError(f"لا تقاطع للشروق في {day}")
    idx = int(rising[-1])

    def f(sec: float) -> float:
        e, a = sun_apparent(pd.DatetimeIndex([start + timedelta(seconds=sec)]), alt_m)
        h = 0.0 if horizon is None else float(np.interp(a[0], np.append(bearings, 360.0),
                                                       np.append(horizon, horizon[0])))
        return float(e[0]) + SUN_RADIUS_DEG - h

    s = brentq(f, idx * 5.0, (idx + 1) * 5.0, xtol=0.05)
    return start + timedelta(seconds=float(s))


# ── 4) التحقق مقابل الجدول ─────────────────────────────────────
def to_local_seconds(dt_utc: datetime) -> int:
    loc = dt_utc + timedelta(hours=TZ_HOURS)
    return loc.hour * 3600 + loc.minute * 60 + loc.second


def compare_with_table(table: dict[date, int], horizon: np.ndarray | None, alt_m: float) -> dict:
    """table: {التاريخ: ثانية الشروق المحلية من الجدول}. يُرجع ملخص الخطأ."""
    errs = []
    for day, table_sec in sorted(table.items()):
        model_sec = to_local_seconds(sunrise_utc(day, horizon, alt_m))
        errs.append(table_sec - model_sec)
    e = np.abs(np.asarray(errs, dtype=float))
    return {
        "days": len(e),
        "mae_s": round(float(e.mean()), 2),
        "p95_s": round(float(np.percentile(e, 95)), 2),
        "max_s": round(float(e.max()), 2),
        "within_60s_pct": round(float((e <= 60).mean() * 100), 2),
    }
