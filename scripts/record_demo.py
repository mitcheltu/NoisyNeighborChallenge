"""Records one live demo run per setup from the gateway's event stream into results/demo-VARIANT.csv."""
import csv
import json
import pathlib
import urllib.request

GATEWAY = "http://localhost:8080"
OUT = pathlib.Path(__file__).resolve().parent.parent / "results"


def record(variant):
    request = urllib.request.Request(f"{GATEWAY}/api/run?variant={variant}", method="POST")
    urllib.request.urlopen(request, timeout=30).close()
    rows, noisy_at = [], None
    with urllib.request.urlopen(f"{GATEWAY}/api/events", timeout=30) as stream:
        for line in stream:
            if not line.startswith(b"data: "):
                continue
            frame = json.loads(line[6:])
            if frame["phase"] == "idle" and rows:
                break
            if frame["phase"] in ("quiet", "noisy") and frame["variant"] == variant:
                if frame["phase"] == "noisy" and noisy_at is None:
                    noisy_at = frame["at"]
                t = frame["tenants"]
                rows.append([frame["at"], frame["phase"], t["a"]["p99"], t["b"]["p99"], t["c"]["p99"], t["a"]["queued"]])
    with open(OUT / f"demo-{variant}.csv", "w", newline="", encoding="utf-8") as f:
        writer = csv.writer(f)
        writer.writerow(["seconds_since_a_started", "phase", "a_p99_ms", "b_p99_ms", "c_p99_ms", "queued_queries"])
        writer.writerows([round((r[0] - noisy_at) / 1000, 1), *r[1:]] for r in rows)
    print(variant, len(rows), "frames, worst B/C p99", max(max(r[3], r[4]) for r in rows), "ms")


if __name__ == "__main__":
    for name in ("shared", "fair"):
        record(name)
