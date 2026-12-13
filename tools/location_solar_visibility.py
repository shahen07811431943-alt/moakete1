#!/usr/bin/env python3
"""Location-only solar visibility model: SPA + directional DEM horizon.

This is a terrain-based geometric estimate, not direct optical observation.
The 0-90 m near field is deliberately flagged as unresolved by 30 m DEM data.
"""
from __future__ import annotations

import csv
import gzip
import json
import math
import os
import re
import urllib.request
from datetime import date, datetime, time, timedelta, timezone
from pathlib import Path

import numpy as np
import pandas as pd
import pvlib
from scipy.ndimage import distance_transform_edt, median_filter
from scipy.optimize import brentq

LAT = float(os.getenv("SOLAR_LAT", "35.520968"))
LON = float(os.getenv("SOLAR_LON", "43.472522"))
TZ_HOURS = float(os.getenv("SOLAR_TZ_HOURS", "3"))
YEAR = int(os.getenv("SOLAR_YEAR", "2024"))  # Calendar mapping only; source observation years are undocumented.
GROUND_ELEVATION_OVERRIDE_M = os.getenv("SOLAR_GROUND_ELEVATION_M", "").strip()
MAX_RANGE_M = 45_000  # Entire 45 km circle fits inside the N35E043 SRTM tile.
STEP_M = 30.0
BEARING_STEP_DEG = 0.25  # Four bearings per degree; ~196 m cross-track at 45 km.
MIN_RANGES_M = (30.0, 90.0, 300.0, 500.0, 1_000.0)
OBSERVER_EYE_M = 1.7
EARTH_RADIUS_M = 6_371_000.0
REFRACTION_K = 0.13
SOLAR_SEMIDIAMETER_DEG = 0.2666
OUT = Path("location-solar-visibility-results")
OUT.mkdir(exist_ok=True)


def download_dem() -> tuple[dict[tuple[int, int], np.ndarray], float, str]:
    # Load every one-degree SRTM tile touched by the requested 45 km circle.
    edge_points = [destination(LAT, LON, bearing, MAX_RANGE_M) for bearing in (0, 90, 180, 270)]
    min_lat = min([LAT] + [p[0] for p in edge_points])
    max_lat = max([LAT] + [p[0] for p in edge_points])
    min_lon = min([LON] + [p[1] for p in edge_points])
    max_lon = max([LON] + [p[1] for p in edge_points])
    tile_lats = range(math.floor(min_lat), math.floor(max_lat) + 1)
    tile_lons = range(math.floor(min_lon), math.floor(max_lon) + 1)
    tiles: dict[tuple[int, int], np.ndarray] = {}
    spacing = 1.0 / 3600.0
    names = []
    for tile_lat in tile_lats:
        for tile_lon in tile_lons:
            ns = "N" if tile_lat >= 0 else "S"
            ew = "E" if tile_lon >= 0 else "W"
            tile = f"{ns}{abs(tile_lat):02d}{ew}{abs(tile_lon):03d}"
            url = f"https://elevation-tiles-prod.s3.amazonaws.com/skadi/{ns}{abs(tile_lat):02d}/{tile}.hgt.gz"
            path = OUT / f"{tile}.hgt"
            if not path.exists():
                gz_path = OUT / f"{tile}.hgt.gz"
                req = urllib.request.Request(url, headers={"User-Agent": "moaketei-location-solar-test/2.0"})
                print(f"Downloading {tile} SRTM 1-arc-second DEM...")
                with urllib.request.urlopen(req, timeout=180) as response, gz_path.open("wb") as dst:
                    dst.write(response.read())
                with gzip.open(gz_path, "rb") as src, path.open("wb") as dst:
                    dst.write(src.read())
                gz_path.unlink(missing_ok=True)
            raw = np.fromfile(path, dtype=">i2")
            side = math.isqrt(raw.size)
            if side not in (1201, 3601) or side * side != raw.size:
                raise RuntimeError(f"Unexpected SRTM HGT sample count for {tile}: {raw.size}")
            dem = raw.astype(np.float32).reshape((side, side))
            spacing = 1.0 / (side - 1)
            valid = dem != -32768
            void_count = int((~valid).sum())
            if not valid.any():
                raise RuntimeError(f"DEM tile {tile} has no valid elevation samples")
            if void_count:
                nearest = distance_transform_edt(~valid, return_distances=False, return_indices=True)
                dem[~valid] = dem[tuple(axis[~valid] for axis in nearest)]
            tiles[(tile_lat, tile_lon)] = dem
            names.append(tile)
    return tiles, spacing, ",".join(names)

def bilinear(dems: dict[tuple[int, int], np.ndarray], spacing: float, lat: float, lon: float) -> float:
    tile_lat, tile_lon = math.floor(lat), math.floor(lon)
    key = (tile_lat, tile_lon)
    if key not in dems:
        raise ValueError(f"Missing DEM tile {key} for {lat:.5f},{lon:.5f}")
    dem = dems[key]
    row = (tile_lat + 1.0 - lat) / spacing
    col = (lon - tile_lon) / spacing
    if row < 0 or col < 0 or row >= dem.shape[0] - 1 or col >= dem.shape[1] - 1:
        raise ValueError(f"Requested point outside DEM tile: {lat:.5f},{lon:.5f}")
    r0, c0 = int(math.floor(row)), int(math.floor(col))
    fr, fc = row - r0, col - c0
    a = float(dem[r0, c0]) * (1 - fc) + float(dem[r0, c0 + 1]) * fc
    b = float(dem[r0 + 1, c0]) * (1 - fc) + float(dem[r0 + 1, c0 + 1]) * fc
    return a * (1 - fr) + b * fr

def destination(lat_deg: float, lon_deg: float, bearing_deg: float, distance_m: float):
    lat1, lon1, bearing = map(math.radians, (lat_deg, lon_deg, bearing_deg))
    delta = distance_m / EARTH_RADIUS_M
    lat2 = math.asin(math.sin(lat1) * math.cos(delta) +
                     math.cos(lat1) * math.sin(delta) * math.cos(bearing))
    lon2 = lon1 + math.atan2(math.sin(bearing) * math.sin(delta) * math.cos(lat1),
                             math.cos(delta) - math.sin(lat1) * math.sin(lat2))
    return math.degrees(lat2), math.degrees(lon2)


def make_horizon_profiles(dems: dict[tuple[int, int], np.ndarray], spacing: float, ground_m: float):
    # Median filtering suppresses isolated one-cell spikes; it does not classify buildings.
    smooth = {key: median_filter(dem, size=3, mode="nearest") for key, dem in dems.items()}
    distances = np.arange(MIN_RANGES_M[0], MAX_RANGE_M + STEP_M, STEP_M)
    curvature = (1.0 - REFRACTION_K) * distances**2 / (2.0 * EARTH_RADIUS_M)
    bearing_count = int(round(360.0 / BEARING_STEP_DEG))
    profiles = {r: np.full(bearing_count, -90.0, dtype=np.float32) for r in MIN_RANGES_M}
    peak_distance = np.zeros(bearing_count, dtype=np.float32)
    peak_height = np.zeros(bearing_count, dtype=np.float32)

    for bearing_index in range(bearing_count):
        bearing = bearing_index * BEARING_STEP_DEG
        heights = np.empty(distances.size, dtype=np.float32)
        for i, distance in enumerate(distances):
            lat, lon = destination(LAT, LON, bearing, float(distance))
            heights[i] = bilinear(smooth, spacing, lat, lon)
        apparent_relief = heights - (ground_m + OBSERVER_EYE_M) - curvature
        angles = np.degrees(np.arctan2(apparent_relief, distances))
        for minimum in MIN_RANGES_M:
            selected = distances >= minimum
            idx = int(np.argmax(np.where(selected, angles, -np.inf)))
            profiles[minimum][bearing_index] = angles[idx]
            if minimum == 300.0:
                peak_distance[bearing_index] = distances[idx]
                peak_height[bearing_index] = heights[idx]
    return profiles, peak_distance, peak_height


def horizon_at(profile: np.ndarray, azimuth: float) -> float:
    a = (azimuth % 360.0) / BEARING_STEP_DEG
    lo = int(math.floor(a)) % len(profile)
    frac = a - math.floor(a)
    hi = (lo + 1) % len(profile)
    return float(profile[lo] * (1.0 - frac) + profile[hi] * frac)


def solar_values(instant: datetime, altitude_m: float):
    pressure = float(pvlib.atmosphere.alt2pres(altitude_m))
    sp = pvlib.solarposition.get_solarposition(
        pd.DatetimeIndex([instant]), latitude=LAT, longitude=LON,
        altitude=altitude_m, pressure=pressure, temperature=15.0,
        method="nrel_numpy",
    )
    return float(sp["apparent_elevation"].iloc[0]), float(sp["azimuth"].iloc[0])


def sunrise_crossings(day: date, profile: np.ndarray, altitude_m: float) -> tuple[datetime, datetime]:
    """Return first limb appearance and final permanent appearance before noon.

    A mountain ridge can produce several positive/negative visibility intervals.
    The prayer-table rule described by the observer is the LAST upward crossing:
    after it, the solar upper limb remains above the directional terrain horizon.
    The 30-second scan is refined to sub-second precision with Brent's method.
    """
    midnight_utc = datetime.combine(day, time(0, 0), tzinfo=timezone.utc) - timedelta(hours=TZ_HOURS)
    sample_seconds = 5
    timestamps = pd.date_range(start=midnight_utc, periods=(12 * 3600 // sample_seconds) + 1,
                               freq=f"{sample_seconds}s")
    pressure = float(pvlib.atmosphere.alt2pres(altitude_m))
    positions = pvlib.solarposition.get_solarposition(
        timestamps, latitude=LAT, longitude=LON, altitude=altitude_m,
        pressure=pressure, temperature=15.0, method="nrel_numpy",
    )
    elevations = positions["apparent_elevation"].to_numpy(dtype=float)
    azimuths = positions["azimuth"].to_numpy(dtype=float) % 360.0
    bearings = np.arange(len(profile), dtype=float) * BEARING_STEP_DEG
    horizon = np.interp(azimuths, np.append(bearings, 360.0),
                        np.append(profile.astype(float), float(profile[0])))
    visibility = elevations + SOLAR_SEMIDIAMETER_DEG - horizon
    rising = np.flatnonzero((visibility[:-1] < 0.0) & (visibility[1:] >= 0.0))
    if rising.size == 0:
        raise RuntimeError(f"No sunrise visibility crossing found for {day}")

    def f(seconds_from_midnight: float) -> float:
        instant = midnight_utc + timedelta(seconds=seconds_from_midnight)
        elevation, azimuth = solar_values(instant, altitude_m)
        return elevation + SOLAR_SEMIDIAMETER_DEG - horizon_at(profile, azimuth)

    def refine(index: int) -> datetime:
        left = float(index * sample_seconds)
        right = float((index + 1) * sample_seconds)
        seconds = brentq(f, left, right, xtol=0.05)
        return midnight_utc + timedelta(seconds=float(seconds))

    return refine(int(rising[0])), refine(int(rising[-1]))


def crossing(day: date, profile: np.ndarray, altitude_m: float) -> datetime:
    """Return permanent sunrise, not the first transient appearance."""
    return sunrise_crossings(day, profile, altitude_m)[1]


def parse_table(path: Path) -> dict[date, str]:
    source = path.read_text(encoding="utf-8")
    result: dict[date, str] = {}
    months = re.findall(r"val\s+month(\d+)\s*=\s*arrayOf\((.*?)\n\)", source, re.S)
    if len(months) != 12:
        raise RuntimeError(f"Expected 12 month arrays, found {len(months)}")
    for month_text, body in months:
        month = int(month_text)
        vals = re.findall(r'"(\d{2}:\d{2})"', body)
        if len(vals) % 6:
            raise RuntimeError(f"Month {month} has incomplete rows")
        for day_number, offset in enumerate(range(0, len(vals), 6), start=1):
            result[date(YEAR, month, day_number)] = vals[offset + 1]
    if len(result) != 366:
        raise RuntimeError(f"Expected 366 dates, parsed {len(result)}")
    return result


def local_string(instant: datetime) -> str:
    return (instant + timedelta(hours=TZ_HOURS)).strftime("%H:%M:%S")


def calibration_features(record: dict) -> list[float]:
    """Season/geometry features for a first-site observational residual model."""
    day = date.fromisoformat(record["date"])
    doy = day.timetuple().tm_yday
    declination = math.radians(23.4392911) * math.sin(
        2.0 * math.pi * (284.0 + doy) / 365.2422
    )
    latitude = math.radians(LAT)
    cos_hour = -math.tan(latitude) * math.tan(declination)
    if cos_hour <= -1.0:
        daylight_hours = 24.0
    elif cos_hour >= 1.0:
        daylight_hours = 0.0
    else:
        daylight_hours = 24.0 * math.acos(cos_hour) / math.pi
    azimuth = math.radians(float(record["solar_azimuth_deg"]))
    horizon = float(record["horizon_300m_deg"])
    return [
        1.0, math.sin(declination), math.cos(declination),
        math.sin(2.0 * declination), math.cos(2.0 * declination),
        daylight_hours / 24.0, horizon, math.sin(azimuth), math.cos(azimuth),
    ]


def predict_observation_correction(record: dict, coefficients: list[float]) -> float:
    """Apply learned seasonal/geometric residual coefficients to a site/date feature row."""
    features = np.asarray(calibration_features(record), dtype=float)
    weights = np.asarray(coefficients, dtype=float)
    if weights.shape != features.shape:
        raise ValueError(f"Expected {features.size} calibration coefficients, got {weights.size}")
    return float(features @ weights)


def train_observation_calibration(rows: list[dict], ground_elevation_m: float | None = None) -> dict:
    """Fit observed-minus-terrain residuals; report leave-one-month-out validation."""
    feature_names = [
        "intercept", "sin_declination", "cos_declination",
        "sin_2_declination", "cos_2_declination", "daylight_fraction",
        "directional_horizon_angle_deg", "sin_sunrise_azimuth", "cos_sunrise_azimuth",
    ]
    x = np.asarray([calibration_features(row) for row in rows], dtype=float)
    y = np.asarray([float(row["table_minus_300m_seconds"]) for row in rows], dtype=float)
    months = np.asarray([date.fromisoformat(row["date"]).month for row in rows])
    cv_prediction = np.full(y.shape, np.nan, dtype=float)
    for month in range(1, 13):
        test = months == month
        train = ~test
        if int(train.sum()) < x.shape[1]:
            continue
        coefficients, *_ = np.linalg.lstsq(x[train], y[train], rcond=None)
        cv_prediction[test] = x[test] @ coefficients
    valid = np.isfinite(cv_prediction)
    if not valid.all():
        raise RuntimeError("Leave-one-month-out calibration did not predict every day")
    coefficients, *_ = np.linalg.lstsq(x, y, rcond=None)
    corrected_errors = y - cv_prediction
    baseline_mae = float(np.mean(np.abs(y)))
    calibrated_cv_mae = float(np.mean(np.abs(corrected_errors)))
    output_rows = []
    for i, row in enumerate(rows):
        output_rows.append({
            "date": row["date"],
            "observed_minus_terrain_model_seconds": round(float(y[i]), 2),
            "cross_validated_learned_correction_seconds": round(float(cv_prediction[i]), 2),
            "cross_validated_residual_after_correction_seconds": round(float(corrected_errors[i]), 2),
        })
    with (OUT / "observation_calibration_cv.csv").open("w", newline="", encoding="utf-8") as f:
        writer = csv.DictWriter(f, fieldnames=list(output_rows[0]))
        writer.writeheader()
        writer.writerows(output_rows)
    return {
        "method": "ordinary least squares; leave-one-month-out cross-validation",
        "training_site_only": {"latitude": LAT, "longitude": LON, "ground_elevation_m": ground_elevation_m},
        "training_days": int(len(rows)),
        "features": feature_names,
        "coefficients": [round(float(value), 8) for value in coefficients],
        "baseline_mae_seconds": round(baseline_mae, 2),
        "leave_one_month_out_calibrated_mae_seconds": round(calibrated_cv_mae, 2),
        "mae_improvement_seconds": round(baseline_mae - calibrated_cv_mae, 2),
        "interpretation": "A first-site seasonal/geometric residual calibration. It is not proof of global transfer; validate on independent sites before using it there.",
    }


def main():
    table_path = Path("app/src/main/kotlin/com/moakete/PrayerData.kt")
    if not table_path.exists():
        raise FileNotFoundError(table_path)
    compare_reference = os.getenv("SOLAR_COMPARE_REFERENCE_TABLE", "true").lower() in ("1", "true", "yes")
    if compare_reference:
        table = parse_table(table_path)
    else:
        start = date(YEAR, 1, 1)
        end = date(YEAR, 12, 31)
        table = {start + timedelta(days=i): "" for i in range((end - start).days + 1)}
    dems, spacing, tile = download_dem()
    dem_ground = bilinear(dems, spacing, LAT, LON)
    ground = float(GROUND_ELEVATION_OVERRIDE_M) if GROUND_ELEVATION_OVERRIDE_M else dem_ground
    print(f"Site={LAT},{LON}; supplied ground={ground:.2f}m; DEM sample={dem_ground:.2f}m; eye height={OBSERVER_EYE_M}m; tiles={tile}; year={YEAR}; timezone=UTC{TZ_HOURS:+g}")
    profiles, peak_dist, peak_height = make_horizon_profiles(dems, spacing, ground)

    with (OUT / "horizon_profile_360deg.csv").open("w", newline="", encoding="utf-8") as f:
        writer = csv.writer(f)
        writer.writerow(["bearing_deg", *[f"horizon_min{int(r)}m_deg" for r in MIN_RANGES_M],
                         "peak_distance_min300_m", "peak_elevation_m"])
        for bearing_index in range(len(peak_dist)):
            bearing = bearing_index * BEARING_STEP_DEG
            writer.writerow([round(bearing, 2), *[round(float(profiles[r][bearing_index]), 5) for r in MIN_RANGES_M],
                             round(float(peak_dist[bearing_index]), 1), round(float(peak_height[bearing_index]), 1)])

    rows = []
    flat_profile = np.zeros(int(round(360.0 / BEARING_STEP_DEG)), dtype=np.float32)
    first_to_permanent_delays = []
    for day, table_time in sorted(table.items()):
        estimates = {r: crossing(day, profiles[r], ground) for r in MIN_RANGES_M}
        first_300m, permanent_300m = sunrise_crossings(day, profiles[300.0], ground)
        flat_first, flat_sunrise = sunrise_crossings(day, flat_profile, ground)
        first_to_permanent_delays.append((permanent_300m - first_300m).total_seconds())
        _, az = solar_values(permanent_300m, ground)
        table_sec = (int(table_time[:2]) * 3600 + int(table_time[3:]) * 60) if compare_reference else None
        model_local = estimates[300.0] + timedelta(hours=TZ_HOURS)
        flat_local = flat_sunrise + timedelta(hours=TZ_HOURS)
        table_minus_model = int(round(table_sec - (model_local.hour * 3600 + model_local.minute * 60 + model_local.second))) if compare_reference else None
        table_minus_flat = int(round(table_sec - (flat_local.hour * 3600 + flat_local.minute * 60 + flat_local.second))) if compare_reference else None
        record = {
            "date": day.isoformat(),
            "table_sunrise_minute": table_time if compare_reference else "NOT_COMPARED",
            "solar_azimuth_deg": round(az, 3),
            "sunrise_flat_first_appearance": local_string(flat_first),
            "sunrise_flat_permanent": local_string(flat_sunrise),
            "sunrise_first_visibility_300m": local_string(first_300m),
            "sunrise_permanent_visibility_300m": local_string(permanent_300m),
            "first_to_permanent_delay_seconds": round((permanent_300m - first_300m).total_seconds(), 2),
            "sunrise_horizon_90m": local_string(estimates[90.0]),
            "sunrise_horizon_300m": local_string(estimates[300.0]),
            "sunrise_horizon_1000m": local_string(estimates[1000.0]),
            "table_minus_300m_seconds": table_minus_model,
            "horizon_300m_deg": round(horizon_at(profiles[300.0], az), 5),
            "terrain_minus_flat_seconds": int(round((estimates[300.0] - flat_sunrise).total_seconds())),
            "table_minus_flat_seconds": table_minus_flat,
        }
        rows.append(record)

    with (OUT / "daily_location_sunrise.csv").open("w", newline="", encoding="utf-8") as f:
        writer = csv.DictWriter(f, fieldnames=list(rows[0]))
        writer.writeheader()
        writer.writerows(rows)

    observation_calibration = train_observation_calibration(rows, ground) if compare_reference else None
    diffs = np.array([r["table_minus_300m_seconds"] for r in rows], dtype=float) if compare_reference else np.array([], dtype=float)
    abs_diffs = np.abs(diffs)
    terrain_diffs = np.array([r["terrain_minus_flat_seconds"] for r in rows], dtype=float)
    summary = {
        "model": "NREL SPA apparent solar position + 360-degree SRTM directional horizon at 0.25-degree azimuth spacing + persistent-visibility last-crossing rule",
        "coordinates": {"latitude": LAT, "longitude": LON},
        "timezone": f"UTC{TZ_HOURS:+g}",
        "calendar_mapping_year": YEAR,
        "observation_years": "unknown; no synthetic 20-year date window is assumed",
        "days_compared": len(rows),
        "reference_table_comparison_enabled": compare_reference,
        "observation_calibration": observation_calibration,
        "dem": "SRTM 1-arc-second HGT (~30m), 3x3 median filtered",
        "dem_tile": tile,
        "site_ground_elevation_m": round(ground, 2),
        "site_ground_elevation_method": "SRTM DEM bilinear interpolation at observer latitude/longitude" if not GROUND_ELEVATION_OVERRIDE_M else "explicit override",
        "site_ground_elevation_method": "SRTM DEM bilinear interpolation at observer latitude/longitude" if not GROUND_ELEVATION_OVERRIDE_M else "explicit override",
        "site_dem_sample_elevation_m": round(dem_ground, 2),
        "site_ground_elevation_source": "user-provided override" if GROUND_ELEVATION_OVERRIDE_M else "automatically sampled from SRTM DEM at observer coordinates",
        "observer_eye_height_m": OBSERVER_EYE_M,
        "horizon_directions": int(round(360.0 / BEARING_STEP_DEG)),
        "horizon_angular_step_deg": BEARING_STEP_DEG,
        "horizon_cross_track_at_45km_m": round(2 * math.pi * MAX_RANGE_M / (360.0 / BEARING_STEP_DEG), 1),
        "ray_step_m": STEP_M,
        "maximum_range_km": MAX_RANGE_M / 1000,
        "effective_earth_refraction_k": REFRACTION_K,
        "primary_near_field_exclusion_m": 300,
        "sensitivity_near_field_exclusions_m": list(MIN_RANGES_M),
        "first_sample_distance_m": STEP_M,
        "near_field_note": "The first DEM sample is 30 m from the observer; sub-cell objects and structures are not resolved by SRTM.",
        "sunrise_permanent_visibility_rule": {
            "definition": "Use the last rising crossing of the solar upper limb above the directional terrain horizon before local noon; earlier appearances followed by re-obscuration are rejected.",
            "scan_resolution_seconds": 5,
            "root_refinement": "Brent solver to 0.05-second tolerance",
            "mean_first_to_permanent_delay_seconds": round(float(np.mean(first_to_permanent_delays)), 2),
            "max_first_to_permanent_delay_seconds": round(float(np.max(first_to_permanent_delays)), 2),
            "days_with_transient_reappearance": int(np.sum(np.asarray(first_to_permanent_delays) > 1.0))
        },
        "terrain_vs_flat_model": {
            "mean_signed_terrain_minus_flat_seconds": round(float(np.mean(terrain_diffs)), 2),
            "mean_absolute_terrain_effect_seconds": round(float(np.mean(np.abs(terrain_diffs))), 2),
            "max_absolute_terrain_effect_seconds": round(float(np.max(np.abs(terrain_diffs))), 2)
        },
        "table_vs_300m_model": ({
            "mean_signed_table_minus_model_seconds": round(float(np.mean(diffs)), 2),
            "mean_absolute_error_seconds": round(float(np.mean(abs_diffs)), 2),
            "median_absolute_error_seconds": round(float(np.median(abs_diffs)), 2),
            "p95_absolute_error_seconds": round(float(np.percentile(abs_diffs, 95)), 2),
            "max_absolute_error_seconds": round(float(np.max(abs_diffs)), 2),
        } if compare_reference else None),
        "limitations": [
            "This is a location-based geometric estimate, not direct optical observation.",
            "Near-field sensitivity is reported at 30, 90, 300, 500 and 1000 m; the first DEM sample is 30 m and sub-cell objects remain unresolved.",
            "SRTM 30m data cannot reliably classify a building versus a hill or tree; no building footprints or LiDAR were used.",
            "Cloud, dust, fog and actual momentary atmospheric refraction are not observed.",
            "All one-degree SRTM tiles intersecting the configured 45km radius are loaded dynamically.",
            "The source observation years and aggregation method are undocumented; no assumed 1996-2015 date window is used.",
            "The historical table is minute-resolution and its visual observation conditions are not documented.",
            "The last-crossing rule is a terrain-DEM proxy for persistent naked-eye visibility, not an optical observation; local buildings, trees, weather and variable refraction remain unresolved."
        ],
        "validation_status": "automated computational test only; not field validated"
    }
    (OUT / "summary.json").write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    print(f"Generated {len(rows)} daily estimates and 360 horizon bearings.")


if __name__ == "__main__":
    main()
