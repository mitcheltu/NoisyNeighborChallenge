"""Downloads three real PX4 flights and writes them as small replay files.

Usage: python prepare.py            (needs: pip install pyulog)

Logs come from https://review.px4.io and are licensed CC-BY. No position data is kept.
"""
import csv
import gzip
import json
import pathlib
import random
import tempfile
import time
import urllib.request

INDEX_URL = "https://review.px4.io/dbinfo"
OUT = pathlib.Path(__file__).parent / "flights"
VEHICLES = {"a": "Fixed Wing", "b": "Quadrotor", "c": "Hexarotor"}
SECONDS = 300
MIN_ACCEL_HZ = 100
DELAY_SECONDS = 6  # the delay PX4's own download script uses, to respect the server's rate limit
MAX_TRIES = 25

# topic -> {field in the log: series name}
FIELDS = {
    "sensor_combined": {
        "accelerometer_m_s2[0]": "accel_x",
        "accelerometer_m_s2[1]": "accel_y",
        "accelerometer_m_s2[2]": "accel_z",
    },
    "battery_status": {"voltage_v": "battery_v"},
    "actuator_outputs": {f"output[{i}]": f"motor_{i + 1}" for i in range(4)},
    "vehicle_air_data": {"baro_alt_meter": "altitude_m"},
}


def get(url):
    with urllib.request.urlopen(url, timeout=120) as response:
        body = response.read()
    return gzip.decompress(body) if body[:2] == b"\x1f\x8b" else body


def candidates(index, mav_type, seed=1):
    """Well-rated flights of one vehicle type, long enough to skip takeoff, in a repeatable random order."""
    found = [e for e in index
             if e.get("mav_type") == mav_type and e.get("rating") in ("good", "great")
             and SECONDS + 60 <= e.get("duration_s", 0) <= 3600]
    found.sort(key=lambda e: e["log_id"])
    random.Random(seed).shuffle(found)
    return found


def extract(topics, seconds=SECONDS):
    """topics maps a topic name to its columns, including 'timestamp' in microseconds.

    Returns (rows, None) or (None, reason). Rows are (series, offset_us, value) sorted by offset.
    """
    for topic, fields in FIELDS.items():
        missing = [f for f in ("timestamp", *fields) if f not in topics.get(topic, {})]
        if missing:
            return None, f"{topic} lacks {missing[0]}"
    stamps = topics["sensor_combined"]["timestamp"]
    if len(stamps) < 2:
        return None, "no accelerometer data"
    # Take the middle of the flight: the start and end are usually the vehicle sitting on the ground.
    start = max(int(stamps[0]), (int(stamps[0]) + int(stamps[-1])) // 2 - seconds * 500_000)
    end = start + seconds * 1_000_000
    if int(stamps[-1]) < end:
        return None, "too short"

    rows, seen = [], set()
    for topic, fields in FIELDS.items():
        columns = topics[topic]
        for i, stamp in enumerate(columns["timestamp"]):
            stamp = int(stamp)
            if not start <= stamp < end:
                continue
            for field, series in fields.items():
                value = float(columns[field][i])
                key = (series, stamp)
                if value - value != 0 or key in seen:  # NaN, infinity or a repeated timestamp
                    continue
                seen.add(key)
                rows.append((series, stamp - start, f"{value:.6g}"))
    rows.sort(key=lambda r: (r[1], r[0]))

    counts = {}
    for series, _, _ in rows:
        counts[series] = counts.get(series, 0) + 1
    for fields in FIELDS.values():
        for series in fields.values():
            if counts.get(series, 0) < seconds:
                return None, f"{series} has under one reading per second"
    if counts["accel_x"] < MIN_ACCEL_HZ * seconds:
        return None, f"accelerometer logged at only {counts['accel_x'] / seconds:.0f} Hz"
    return rows, None


def write(rows, path):
    with gzip.open(path, "wt", newline="", encoding="utf-8") as f:
        out = csv.writer(f, lineterminator="\n")
        out.writerow(("series", "offset_us", "value"))
        out.writerows(rows)


def read_log(body):
    from pyulog import ULog

    with tempfile.TemporaryDirectory() as folder:
        path = pathlib.Path(folder) / "log.ulg"
        path.write_bytes(body)
        log = ULog(str(path), list(FIELDS))
    topics = {}
    for data in log.data_list:
        if data.multi_id == 0:
            topics[data.name] = data.data
    return topics


def main():
    OUT.mkdir(exist_ok=True)
    print("fetching the log index")
    index = json.loads(get(INDEX_URL))
    credits = ["# Flight data", "", "Real flights from [PX4 Flight Review](https://review.px4.io), licensed CC-BY.",
               f"Changes: {SECONDS} seconds cut from the middle, position data dropped, nine signals kept.", "",
               "| Customer | Vehicle | Log | Accelerometer |", "|---|---|---|---|"]
    for tenant, mav_type in VEHICLES.items():
        for entry in candidates(index, mav_type)[:MAX_TRIES]:
            time.sleep(DELAY_SECONDS)
            try:
                rows, problem = extract(read_log(get(entry["download_url"])))
            except Exception as e:  # corrupt or missing logs are common; try the next one
                rows, problem = None, repr(e)
            if problem:
                print(f"{tenant}: skipped {entry['log_id']}: {problem}")
                continue
            write(rows, OUT / f"{tenant}.csv.gz")
            hz = sum(r[0] == "accel_x" for r in rows) / SECONDS
            print(f"{tenant}: {mav_type} {entry['log_id']}, {len(rows)} rows, {hz:.0f} Hz")
            credits.append(f"| {tenant.upper()} | {mav_type} | "
                           f"[{entry['log_id']}](https://review.px4.io/plot_app?log={entry['log_id']}) | {hz:.0f} Hz |")
            break
        else:
            raise SystemExit(f"no usable {mav_type} log in {MAX_TRIES} tries; raise MAX_TRIES or change the seed")
    (OUT / "CREDITS.md").write_text("\n".join(credits) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
