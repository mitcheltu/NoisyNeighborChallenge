import gzip
import pathlib
import tempfile
import unittest

import prepare


def topics(seconds=20, accel_hz=200, slow_hz=5):
    def column(hz, names):
        n = seconds * hz
        return {"timestamp": [5_000_000 + i * 1_000_000 // hz for i in range(n + 1)],
                **{name: [float(i) for i in range(n + 1)] for name in names}}
    return {t: column(accel_hz if t == "sensor_combined" else slow_hz, f) for t, f in prepare.FIELDS.items()}


class ExtractTest(unittest.TestCase):
    def test_takes_sorted_rows_from_the_middle(self):
        rows, problem = prepare.extract(topics(), seconds=10)
        self.assertIsNone(problem)
        offsets = [r[1] for r in rows]
        self.assertEqual(offsets, sorted(offsets))
        self.assertGreaterEqual(offsets[0], 0)
        self.assertLess(offsets[-1], 10_000_000)
        self.assertEqual(sum(r[0] == "accel_x" for r in rows), 2000)
        self.assertEqual(rows[0], ("accel_x", 0, "1000"))

    def test_skips_nan_and_repeated_timestamps(self):
        t = topics()
        t["sensor_combined"]["accelerometer_m_s2[0]"][2000] = float("nan")
        t["sensor_combined"]["timestamp"][2002] = t["sensor_combined"]["timestamp"][2001]
        rows, _ = prepare.extract(t, seconds=10)
        self.assertEqual(sum(r[0] == "accel_x" for r in rows), 1998)
        self.assertEqual(len({(r[0], r[1]) for r in rows}), len(rows))

    def test_explains_rejections(self):
        no_battery = topics()
        del no_battery["battery_status"]
        self.assertEqual(prepare.extract(no_battery, 10), (None, "battery_status lacks timestamp"))
        self.assertEqual(prepare.extract(topics(accel_hz=20), 10), (None, "accelerometer logged at only 20 Hz"))
        self.assertEqual(prepare.extract(topics(seconds=5), 10), (None, "too short"))

    def test_writes_what_the_java_loader_reads(self):
        with tempfile.TemporaryDirectory() as folder:
            path = pathlib.Path(folder) / "a.csv.gz"
            prepare.write([("accel_x", 0, "1.5")], path)
            self.assertEqual(gzip.open(path, "rt", newline="").read(), "series,offset_us,value\naccel_x,0,1.5\n")

    def test_candidates_filter_and_repeat(self):
        good = [{"log_id": str(i), "mav_type": "Quadrotor", "rating": "good", "duration_s": 500} for i in range(9)]
        bad = [dict(good[0], rating=""), dict(good[0], duration_s=100), dict(good[0], mav_type="VTOL Standard")]
        picked = prepare.candidates(good + bad, "Quadrotor")
        self.assertEqual(len(picked), 9)
        self.assertEqual(picked, prepare.candidates(bad + good[::-1], "Quadrotor"))


if __name__ == "__main__":
    unittest.main()
