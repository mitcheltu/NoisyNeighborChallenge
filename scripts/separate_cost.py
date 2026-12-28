"""What one more customer costs: a new separate database, or a new name in the central one.

Separate: start a fresh ClickHouse container, create its tables, write one row and read it back. Repeated COUNT times
with all of them left running, then their idle memory is read.
Central: write one row under a customer name never seen before and read it back, through the gateway's database.
Writes results/separate-cost.csv. Needs the lab running (docker compose up -d gateway).
"""
import csv
import pathlib
import re
import subprocess
import time

COUNT = 4
IMAGE = "clickhouse/clickhouse-server:26.8"
ROOT = pathlib.Path(__file__).resolve().parent.parent
SCHEMA = (ROOT / "db/init/schema.sql").read_text(encoding="utf-8")
CONFIG = (ROOT / "db/config/small.xml").as_posix()


def docker(*args, text=None, check=True):
    done = subprocess.run(["docker", *args], input=text, capture_output=True, text=True, encoding="utf-8")
    if check and done.returncode:
        raise RuntimeError(done.stderr[-500:])
    return done.stdout.strip()


def sql(container, query, check=True):
    # The login comes from the container's own environment, so no password appears here.
    return docker("exec", "-i", container, "sh", "-c",
                  'clickhouse-client --multiquery --user "$CLICKHOUSE_USER" --password "$CLICKHOUSE_PASSWORD"',
                  text=query, check=check)


def write_and_read(container, tenant):
    out = sql(container, f"INSERT INTO readings VALUES ('{tenant}', 'live', 'v000/battery_v', now64(6), 12.5);"
                         f"SELECT count() FROM readings WHERE tenant = '{tenant}';")
    if out != "1":
        raise RuntimeError(f"expected one row for {tenant}, got {out}")


def memory_mb(container):
    value, unit = re.match(r"([\d.]+)(\w+)", docker("stats", "--no-stream", "--format", "{{.MemUsage}}", container)).groups()
    return float(value) * {"MiB": 1, "GiB": 1024}[unit]


def main():
    central = docker("compose", "--project-directory", str(ROOT), "ps", "-q", "ch-pooled")
    rows, names = [], [f"lab-cost-{i}" for i in range(1, COUNT + 1)]
    try:
        for name in names:
            start = time.perf_counter()
            docker("run", "-d", "--name", name, "--memory", "1g", "--cpuset-cpus", "0,1", "-e", "CLICKHOUSE_USER=lab",
                   "-e", "CLICKHOUSE_PASSWORD=lab", "-v", f"{CONFIG}:/etc/clickhouse-server/config.d/small.xml:ro", IMAGE)
            while sql(name, "SELECT 1", check=False) != "1":
                time.sleep(0.2)
            sql(name, SCHEMA)
            write_and_read(name, "new")
            rows.append(["separate", name[-1], round(time.perf_counter() - start, 2), ""])
        time.sleep(20)  # let start-up work settle before reading idle memory
        for row, name in zip(rows, names):
            row[3] = round(memory_mb(name))
        before = memory_mb(central)
        for i in range(1, COUNT + 1):
            start = time.perf_counter()
            write_and_read(central, f"cost{i}")
            rows.append(["central", i, round(time.perf_counter() - start, 2), ""])
        time.sleep(20)
        grown = round((memory_mb(central) - before) / COUNT)  # can be negative: caches come and go
        for row in rows[COUNT:]:
            row[3] = grown
    finally:
        docker("rm", "-f", "-v", *names, check=False)
        for table in ("readings", "readings_1s"):
            sql(central, f"ALTER TABLE {table} DROP PARTITION 'live'", check=False)
    with open(ROOT / "results/separate-cost.csv", "w", newline="", encoding="utf-8") as f:
        writer = csv.writer(f)
        writer.writerow(["kind", "customer", "seconds_until_first_query", "extra_idle_memory_mb"])
        writer.writerows(rows)
    print(*rows, sep="\n")


if __name__ == "__main__":
    main()
