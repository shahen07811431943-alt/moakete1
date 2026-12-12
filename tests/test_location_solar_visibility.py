import importlib.util
import unittest
from datetime import date, timedelta
from pathlib import Path

MODULE_PATH = Path("tools/location_solar_visibility.py")
SPEC = importlib.util.spec_from_file_location("solar_visibility", MODULE_PATH)
solar = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(solar)


class ObservationCalibrationTests(unittest.TestCase):
    def test_features_encode_season_and_local_horizon(self):
        row = {
            "date": "2024-06-21",
            "solar_azimuth_deg": 60.0,
            "horizon_300m_deg": 1.25,
        }
        features = solar.calibration_features(row)
        self.assertEqual(len(features), 9)
        self.assertEqual(features[0], 1.0)
        self.assertGreater(features[5], 0.0)
        self.assertLessEqual(features[5], 1.0)

    def test_leave_one_month_out_training_emits_report(self):
        rows = []
        start = date(2024, 1, 1)
        for offset in range(366):
            day = start + timedelta(days=offset)
            if day.year != 2024:
                continue
            rows.append({
                "date": day.isoformat(),
                "solar_azimuth_deg": 90.0 + 20.0,
                "horizon_300m_deg": 0.5,
                "table_minus_300m_seconds": 25.0,
            })
        result = solar.train_observation_calibration(rows)
        self.assertEqual(result["training_days"], 366)
        self.assertEqual(result["method"], "ordinary least squares; leave-one-month-out cross-validation")
        self.assertIn("leave_one_month_out_calibrated_mae_seconds", result)
        self.assertTrue((solar.OUT / "observation_calibration_cv.csv").exists())


if __name__ == "__main__":
    unittest.main()
