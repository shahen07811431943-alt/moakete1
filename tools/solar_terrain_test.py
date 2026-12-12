#!/usr/bin/env python3
"""Experimental sunrise-vs-terrain comparison for the Moaketei reference site.

Uses pvlib's NREL-SPA-based solar position implementation and a 1-arc-second
SRTM HGT tile. Terrain horizon is approximated with an effective-Earth-radius
ray model (standard k=0.13). This is a research test, not a validated
operational prayer-time engine.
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
import pvlib
from scipy.optimize import brentq
from scipy.ndimage import distance_transform_edt

LAT = 35.519485
LON = 43.472756
TZ_HOURS = 3
REFERENCE_ALTITUDE_M = 195.0
YEAR = 2024  # 366-day leap year to match the 366 rows in PrayerData.kt
MAX_RANGE_M = 50_000
SAMPLE_STEP_M = 30.0
EARTH_RADIUS_M = 6_371_000.0
REFRACTION_K = 0.13
SOLAR_SEMIDIAMETER_DEG = 0.2666
OUT = Path("solar-terrain-results")
OUT.mkdir(exist_ok=True)


def load_srtm_tile() -> tuple[np.ndarray, float]:
    tile_lat = math.floor(LAT)
    tile_lon = math.floor(LON)
    ns = "N" if tile_lat >= 0 else "S"
    ew = "E" if tile_lon >= 0 else "W"
    tile = f"{ns}{abs(tile_lat):02d}{ew}{abs(tile_lon):03d}"
    url = f"https://elevation-tiles-prod.s3.amazonaws.com/skadi/{ns}{abs(tile_lat):02d}/{tile}.hgt.gz"
    cache = OUT / f"{tile}.hgt"
    if not cache.exists():
        gz_path = OUT / f"{tile}.hgt.gz"
        print(f"Downloading SRTM tile {tile} from public AWS elevation tiles...")
        request = urllib.request.Request(url, headers={"User-Agent": "moaketei-solar-terrain-test/1.0"})
        with urllib.request.urlopen(request, timeout=120) as response, open(gz_path, "wb") as f:
            f.write(response.read())
        with gzip.open(gz_path, "rb") as src, open(cache, "wb") as dst:
            dst.write(src.read())
        gz_path.unlink(missing_ok=True)
    raw = np.fromfile(cache, dtype=">i2")
    side = int(round(math.sqrt(raw.size)))
    if side not in (1201, 3601):
        raise RuntimeError(f"Unexpected HGT dimensions: {raw.size} samples")
    dem = raw.astype(np.float32).reshape((side, side))
    spacing = 1.0 / (side - 1)
    # Replace void cells with nearest valid sample; retain a count for QA.
    valid = dem != -32768
    if not valid.any():
        raise RuntimeError("SRTM tile contains no valid elevations")
    void_count = int((~valid).sum())
    if void_count:
        nearest = distance_transform_edt(~valid, return_distances=False, return_indices=True)
        dem[~valid] = dem[tuple(axis[~valid] for axis in nearest)]
    print(f"SRTM tile {tile}: {side}x{side}, spacing={spacing*3600:.0f} arc-sec, voids={void_count}")
    return dem, spacing


def dem_elevation(dem: np.ndarray, spacing: float, lat: float, lon: float) -> float:
    row = int(round((math.floor(LAT) + 1 - lat) / spacing))
    col = int(round((lon - math.floor(LON)) / spacing))
    row = min(max(row, 0), dem.shape[0] - 1)
    col = min(max(col, 0), dem.shape[1] - 1)
    return float(dem[row, col])


def parse_prayerdata(path: Path) -> dict[date, str]:
    source = path.read_text(encoding="utf-8")
    months: dict[int, list[list[str]]] = {}
    for month, body in re.findall(r"val\s+month(\d+)\s*=\s*arrayOf\((.*?)\n\)", source, re.S):
        values = re.findall(r'"(\d{2}:\d{2})"', body)
        rows = [values[i:i+6] for i in range(0, len(values), 6)]
        if any(len(row) != 6 for row in rows):
            raise RuntimeError(f"Month {month} contains an incomplete six-time row")
        months[int(month)] = rows
    if len(months) != 12:
        raise RuntimeError(f"Expected 12 month arrays, found {len(months)}")
    result: dict[date, str] = {}
    for month, rows in months.items():
        for day, row in enumerate(rows, start=1):
            result[date(YEAR, month, day)] = row[1]  # second column = sunrise
    if len(result) != 366:
        raise RuntimeError(f"Expected 366 daily sunrise values, parsed {len(result)}")
    return result


def solar_position(when_utc: datetime, altitude_m: float):
    idx = pvlib.solarposition.get_solarposition(
        time=pd_timestamp(when_utc), latitude=LAT, longitude=LON,
        altitude=altitude_m, pressure=float(pvlib.atmosphere.alt2pres(altitude_m)), temperature=15.0,
        method="nrel_numpy",
    )
    return float(idx["apparent_elevation"].iloc[0]), float(idx["azimuth"].iloc[0])


def pd_timestamp(value: datetime):
    import pandas as pd
    return pd.DatetimeIndex([value])


def terrain_horizon(dem: np.ndarray, spacing: float, bearing_deg: float, observer_elev: float) -> tuple[float, float, float]:
    distances = np.arange(SAMPLE_STEP_M, MAX_RANGE_M + SAMPLE_STEP_M, SAMPLE_STEP_M)
    az = math.radians(bearing_deg)
    # Local spherical forward approximation is adequate for this 50 km profile.
    lat0 = math.radians(LAT)
    north = distances * math.cos(az)
    east = distances * math.sin(az)
    latitudes = LAT + np.degrees(north / EARTH_RADIUS_M)
    longitudes = LON + np.degrees(east / (EARTH_RADIUS_M * math.cos(lat0)))
    rows = np.rint((math.floor(LAT) + 1 - latitudes) / spacing).astype(int)
    cols = np.rint((longitudes - math.floor(LON)) / spacing).astype(int)
    inside = (rows >= 0) & (rows < dem.shape[0]) & (cols >= 0) & (cols < dem.shape[1])
    rows = np.clip(rows, 0, dem.shape[0] - 1)
    cols = np.clip(cols, 0, dem.shape[1] - 1)
    terrain = dem[rows, cols]
    curvature_drop = (1.0 - REFRACTION_K) * distances**2 / (2.0 * EARTH_RADIUS_M)
    apparent_relief = terrain - observer_elev - curvature_drop
    angles = np.degrees(np.arctan2(apparent_relief, distances))
    angles[~inside] = -90.0
    best = int(np.argmax(angles))
    return float(angles[best]), float(distances[best]), float(terrain[best])


def find_crossing(day: date, horizon_deg: float, observer_elev: float) -> datetime:
    local_midnight_utc = datetime.combine(day, time(0, 0), tzinfo=timezone.utc) - timedelta(hours=TZ_HOURS)
    def f(minutes: float) -> float:
        instant = local_midnight_utc + timedelta(minutes=minutes)
        apparent_elev, _ = solar_position(instant, observer_elev)
        return apparent_elev + SOLAR_SEMIDIAMETER_DEG - horizon_deg
    # Sunrise in this region is normally between 01:40 and 04:20 UTC.
    # A direct bracket avoids thousands of redundant SPA evaluations.
    bracket = (60.0, 360.0)
    if not (f(bracket[0]) < 0 <= f(bracket[1])):
        grid = np.arange(0, 721, 10, dtype=float)
        vals = [f(float(m)) for m in grid]
        bracket = None
        for i in range(len(grid)-1):
            if vals[i] < 0 <= vals[i+1]:
                bracket = (float(grid[i]), float(grid[i+1]))
                break
        if bracket is None:
            raise RuntimeError(f"No sunrise crossing found for {day}")
    minutes = brentq(f, *bracket, xtol=0.05)
    return local_midnight_utc + timedelta(minutes=float(minutes))


def fmt_local(utc_dt: datetime) -> str:
    return (utc_dt + timedelta(hours=TZ_HOURS)).strftime("%H:%M:%S")


def main():
    import pandas as pd
    prayer_file = Path("app/src/main/kotlin/com/moakete/PrayerData.kt")
    if not prayer_file.exists():
        raise FileNotFoundError(prayer_file)
    table = parse_prayerdata(prayer_file)
    dem, spacing = load_srtm_tile()
    dem_site = dem_elevation(dem, spacing, LAT, LON)
    print(f"Reference coordinates: {LAT:.6f}, {LON:.6f}; DEM site elevation={dem_site:.1f}m; configured reference={REFERENCE_ALTITUDE_M:.1f}m")

    rows = []
    for day, table_time in sorted(table.items()):
        # Use the flat astronomical sunrise only to estimate the day's azimuth.
        utc_start = datetime.combine(day, time(0, 0), tzinfo=timezone.utc) - timedelta(hours=TZ_HOURS)
        flat_horizon = 0.0
        flat_utc = find_crossing(day, flat_horizon, dem_site)
        _, azimuth = solar_position(flat_utc, dem_site)
        horizon, obstruction_distance, obstruction_elev = terrain_horizon(dem, spacing, azimuth, dem_site)
        terrain_utc = find_crossing(day, horizon, dem_site)
        # Re-evaluate the azimuth at the terrain-delayed sunrise and refine once.
        _, terrain_azimuth = solar_position(terrain_utc, dem_site)
        if abs(terrain_azimuth - azimuth) > 0.02:
            azimuth = terrain_azimuth
            horizon, obstruction_distance, obstruction_elev = terrain_horizon(dem, spacing, azimuth, dem_site)
            terrain_utc = find_crossing(day, horizon, dem_site)

        table_dt = datetime.combine(day, datetime.strptime(table_time, "%H:%M").time())
        table_seconds = table_dt.hour*3600 + table_dt.minute*60
        flat_seconds = (flat_utc + timedelta(hours=TZ_HOURS)).hour*3600 + (flat_utc + timedelta(hours=TZ_HOURS)).minute*60 + (flat_utc + timedelta(hours=TZ_HOURS)).second
        terrain_local = terrain_utc + timedelta(hours=TZ_HOURS)
        terrain_seconds = terrain_local.hour*3600 + terrain_local.minute*60 + terrain_local.second
        rows.append({
            "date": day.isoformat(),
            "table_sunrise": table_time,
            "flat_sunrise_model": fmt_local(flat_utc),
            "terrain_sunrise_model": fmt_local(terrain_utc),
            "solar_azimuth_deg": round(azimuth, 3),
            "terrain_horizon_deg": round(horizon, 4),
            "obstruction_distance_km": round(obstruction_distance/1000, 3),
            "obstruction_elevation_m": round(obstruction_elev, 1),
            "table_minus_flat_seconds": table_seconds-flat_seconds,
            "table_minus_terrain_seconds": table_seconds-terrain_seconds,
            "terrain_minus_flat_seconds": terrain_seconds-flat_seconds,
        })
        if day.day == 21 and day.month in (3, 6, 12):
            print(f"{day}: table={table_time}, flat={fmt_local(flat_utc)}, terrain={fmt_local(terrain_utc)}, az={azimuth:.2f}°, horizon={horizon:.3f}°, ridge={obstruction_distance/1000:.2f}km")

    csv_path = OUT / "daily_sunrise_comparison.csv"
    with csv_path.open("w", newline="", encoding="utf-8") as f:
        writer = csv.DictWriter(f, fieldnames=list(rows[0]))
        writer.writeheader()
        writer.writerows(rows)

    diffs = np.array([r["table_minus_terrain_seconds"] for r in rows], dtype=float)
    abs_diffs = np.abs(diffs)
    summary = {
        "year_assumption": YEAR,
        "coordinates": {"latitude": LAT, "longitude": LON},
        "timezone": "UTC+03:00",
        "configured_reference_altitude_m": REFERENCE_ALTITUDE_M,
        "srtm_dem_site_elevation_m": round(dem_site, 1),
        "terrain_model": "SRTM 1-arc-second HGT; 30m ray samples; effective Earth radius k=0.13; pvlib nrel_numpy apparent solar elevation",
        "max_range_km": MAX_RANGE_M/1000,
        "days_compared": len(rows),
        "mean_signed_table_minus_terrain_seconds": round(float(np.mean(diffs)), 2),
        "mean_absolute_error_seconds": round(float(np.mean(abs_diffs)), 2),
        "median_absolute_error_seconds": round(float(np.median(abs_diffs)), 2),
        "p95_absolute_error_seconds": round(float(np.percentile(abs_diffs, 95)), 2),
        "max_absolute_error_seconds": round(float(np.max(abs_diffs)), 2),
        "within_30_seconds_percent": round(float(np.mean(abs_diffs <= 30)*100), 2),
        "within_60_seconds_percent": round(float(np.mean(abs_diffs <= 60)*100), 2),
        "warning": "Experimental terrain-limited estimate, not field-validated. DEM is ~30m surface data; atmosphere, local horizon microrelief, and the source year/definition of the historical table are uncertain. Minute-resolution table limits validation precision."
    }
    (OUT / "summary.json").write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    print(f"Reports written to {OUT}")


if __name__ == "__main__":
    main()
