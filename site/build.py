"""Builds docs/index.html from results/*.csv and site/template.html. Every number on the page comes from those files.

Claims made in words are checked here too: if a new benchmark contradicts one, the build stops.
"""
import csv
import html
import json
import math
import os
import pathlib
import re
import shutil
from statistics import median

ROOT = pathlib.Path(__file__).resolve().parent.parent
RESULTS = pathlib.Path(os.environ.get("LAB_RESULTS", ROOT / "results"))
DOCS = ROOT / "docs"
CLIENTS = [3, 6, 12, 24]
# Where each line's name goes: x value, height in ms, text anchor.
GROWTH_LABELS = {"basic": [16.5, 7900, "middle"], "fixed": [18, 0, "middle"]}
DEMO_LABELS = {"basic": [17, 7600, "end"], "fixed": [17, 0, "middle"]}
STEPS = [
    ("shared", "Basic shared database", "One queue for everybody. Every chart reads every raw reading."),
    ("rollups", "+ Summaries", "Store the lowest and highest value for each second. Wide charts read {rows_after} rows a query instead of {rows_before}, and spikes still show."),
    ("ingest", "+ A write queue per customer", "A backlog of one customer's incoming data cannot hold up anyone else's. No backlog built up in this test, so it made no measurable difference."),
    ("fair", "+ Fair scheduling", "Customers take turns, and nobody may use more than half of the query slots. This is what rescues the slower machines: the worst result drops from {worst_rollups} with summaries alone to {worst_fair}."),
    ("dedicated", "Compare: a separate database for A", "Same total hardware, split in two. B and C are isolated, but A gets only half of it: A's own p99 is {a_dedicated}, against {a_fair} with fair scheduling."),
]


def rows(name):
    with open(RESULTS / name, newline="", encoding="utf-8") as f:
        return list(csv.DictReader(f))


def time_text(ms):
    return f"{ms / 1000:.1f}".removesuffix(".0") + " s" if ms >= 1000 else f"{ms:.0f} ms"


def log_position(ms):
    """Percent across a log scale from 10 ms to 10 s, the axis drawn above the steps."""
    return min(100.0, max(0.0, math.log10(ms / 10) / 3 * 100))


def claim(ok, text):
    if not ok:
        raise SystemExit(f"The data no longer supports this claim: {text}")


def main():
    runs, moves, cost = rows("runs-full.csv"), rows("moves-full.csv"), rows("separate-cost.csv")
    good = [r for r in runs if not r["problem"]]
    bad = [r for r in runs if r["problem"]]

    def values(phase, variant, load, column="quiet_p99_ms"):
        found = [float(r[column]) for r in good if (r["phase"], r["variant"], int(r["load"])) == (phase, variant, load)]
        claim(len(found) >= 3, f"at least 3 valid runs for {phase} {variant} {load}")
        return found

    noisy = max(int(r["load"]) for r in runs if r["phase"] == "steps")
    growth = {k: [[n, median(v), min(v), max(v)] for n in CLIENTS for v in [values("clients", variant, n)]]
              for k, variant in (("basic", "shared"), ("fixed", "fair"))}
    basic, fixed = growth["basic"][-1][1], growth["fixed"][-1][1]
    claim(basic > 5 * growth["basic"][0][1], "the basic setup slows down as customers are added")
    claim(fixed < 1000, "the techniques keep the largest customer count under a second")

    step = {v: values("steps", v, noisy) for v, _, _ in STEPS}
    text = {"rows_before": f"{median(values('steps', 'shared', noisy, 'quiet_rows_read_per_query')):,.0f}",
            "rows_after": f"{median(values('steps', 'rollups', noisy, 'quiet_rows_read_per_query')):,.0f}",
            "a_dedicated": time_text(median(values("steps", "dedicated", noisy, "a_p99_ms"))),
            "a_fair": time_text(median(values("steps", "fair", noisy, "a_p99_ms")))}
    claim(median(values("steps", "dedicated", noisy, "a_p99_ms")) > median(values("steps", "fair", noisy, "a_p99_ms")),
          "A is slower with its own half of the hardware")
    failed = {v: sum(int(r["quiet_failed_queries"]) for r in good if r["variant"] == v) for v, _, _ in STEPS}
    claim(not any(failed[v] for v in failed if v != "shared"), "no query failed once summaries were on")
    claim(max(step["fair"]) < max(step["rollups"]) / 3, "fair scheduling fixes the worst machines")
    claim(max(step["ingest"]) > max(step["rollups"]) / 2, "write queues alone made no measurable difference")
    text |= {"worst_rollups": time_text(max(step["rollups"])), "worst_fair": time_text(max(step["fair"]))}
    steps = "".join(
        f'<li><div><h3>{name}</h3><p>{about.format(**text)}</p></div><div><div class="strip{" basic" if v == "shared" else ""}" role="img" '
        f'aria-label="{len(step[v])} machines, from {time_text(min(step[v]))} to {time_text(max(step[v]))}">'
        + "".join(f'<i style="left:{log_position(x):.2f}%"></i>' for x in step[v])
        + f'<b style="left:{log_position(median(step[v])):.2f}%"></b></div>'
        f'<p class="note"><strong>{time_text(median(step[v]))}</strong> median, {time_text(max(step[v]))} on the slowest machine. '
        f'Without A: {time_text(median(values("steps", v, 0)))}.</p></div></li>' for v, name, about in STEPS)

    demo = {}
    for k, variant in (("basic", "shared"), ("fixed", "fair")):
        demo[k] = [[float(r["seconds_since_a_started"]), max(float(r["b_p99_ms"]), float(r["c_p99_ms"]))]
                   for r in rows(f"demo-{variant}.csv") if -7 <= float(r["seconds_since_a_started"]) <= 29]

    ok_moves = {m: [r for r in moves if r["method"] == m and not r["problem"]] for m in ("careful", "bulk")}
    claim(all(len(v) >= 3 for v in ok_moves.values()), "at least 3 valid moves of each kind")
    lost = sum(abs(int(r["rows_separate"]) - int(r["rows_central"])) for r in moves)
    claim(lost == 0 and all(r["checksums_match"] == "true" for r in moves), "no move lost or changed a row")
    mid = {m: {c: median(float(r[c]) for r in v) for c in v[0] if c not in ("method", "checksums_match", "problem")}
           for m, v in ok_moves.items()}
    move_rows = "".join(f'<tr><td>{label}</td><td class="n">{show(mid["careful"])}</td><td class="n">{show(mid["bulk"])}</td></tr>' for label, show in (
        ("Other customers' p99 before", lambda m: time_text(m["others_p99_before_ms"])),
        ("Other customers' p99 during the move", lambda m: time_text(m["others_p99_during_ms"])),
        ("Time taken", lambda m: f"{m['move_seconds']:.0f} s"),
        ("Rows copied", lambda m: f"{m['rows_copied']:,.0f}"),
        ("Rows lost or changed", lambda m: "0"),
        ("Failed queries", lambda m: f"{m['failed_queries']:.0f}")))
    claim(mid["careful"]["others_p99_during_ms"] < mid["bulk"]["others_p99_during_ms"], "the careful move disturbs others less")
    claim(all(c["others_p99_during_ms"] and float(c["others_p99_during_ms"]) < float(b["others_p99_during_ms"]) for c in ok_moves["careful"]
              for b in ok_moves["bulk"] if b["repeat"] == c["repeat"]), "it did so on every machine")
    claim(max(max(p[1] for p in demo["fixed"]), max(step["fair"])) < 100, "B and C stay under a tenth of a second with the techniques")

    def cost_of(kind, column):
        return median(float(r[column]) for r in cost if r["kind"] == kind)

    biggest = [r for r in good if (r["phase"], r["variant"], int(r["load"])) == ("clients", "shared", CLIENTS[-1])]
    central_mb = cost_of("central", "extra_idle_memory_mb")
    reasons = html.escape("; ".join(sorted({p for r in bad for p in r["problem"].split("; ")})))
    validity = (f"{len(runs)} runs, {len(bad)} left out: {reasons}. They are marked in the file." if bad
                else f"{len(runs)} runs, none left out. A run would have been if the load generator fell more than 50 ms behind, or if any row went missing.")
    fill = {
        "headline": "One busy customer can slow down everyone else",
        "growth_alt": f"Basic shared database: p99 rises from {time_text(growth['basic'][0][1])} with {CLIENTS[0]} customers to {time_text(basic)} with {CLIENTS[-1]}. With techniques: {time_text(growth['fixed'][0][1])} to {time_text(fixed)}.",
        "demo_alt": f"After customer A starts, p99 for B and C reaches {time_text(max(p[1] for p in demo['basic']))} on the basic setup and at most {time_text(max(p[1] for p in demo['fixed']))} with the techniques.",
        "failed_share": f"{sum(int(r['quiet_failed_queries']) for r in biggest) / sum(int(r['quiet_queries']) for r in biggest) * 100:.0f}%",
        "rows_fold": f"{median(values('steps', 'shared', noisy, 'quiet_rows_read_per_query')) / median(values('steps', 'rollups', noisy, 'quiet_rows_read_per_query')):.0f}",
        "worst_rollups": text["worst_rollups"], "worst_fair": text["worst_fair"],
        "tame_queries": f"{sum(int(r['quiet_queries']) for r in good if r['variant'] == 'fair'):,}",
        "max_clients": str(CLIENTS[-1]), "basic_max": time_text(basic), "fixed_max": time_text(fixed),
        "lost_rows": str(lost), "moved_rows": f"{mid['careful']['rows_copied'] / 1e6:.0f} million", "moves": str(len(moves)),
        "separate_mb": f"{cost_of('separate', 'extra_idle_memory_mb'):.0f}",
        "separate_seconds": f"{cost_of('separate', 'seconds_until_first_query'):.1f}",
        "central_seconds": f"{cost_of('central', 'seconds_until_first_query'):.1f}",
        "central_mb": f"{central_mb:.0f} MB" if central_mb >= 1 else "too small to measure",
        "cost_n": str(sum(r["kind"] == "separate" for r in cost)), "noisy_load": str(noisy),
        "repeats": str(max(int(r["repeat"]) for r in runs) + 1), "repeats_move": str(len(ok_moves["careful"])), "steps": steps,
        "move_rows": move_rows, "move_note": NOTES["move_note"], "step_note": NOTES["step_note"], "lessons": "".join(f"<li>{x.format(best_basic=time_text(growth['basic'][-1][2]))}</li>" for x in NOTES["lessons"]),
        "total_rows": NOTES["total_rows"], "machine": NOTES["machine"], "validity": validity,
        "run_url": re.search(r"https://\S+/actions/runs/\d+", (RESULTS / "source.txt").read_text(encoding="utf-8"))[0],
        "growth_table": '<table><thead><tr><th>Customers</th><th class="n">Basic: median (range)</th><th class="n">With techniques: median (range)</th></tr></thead><tbody>'
                        + "".join(f'<tr><td>{b[0]}</td>' + "".join(f'<td class="n">{time_text(p[1])} ({time_text(p[2])} to {time_text(p[3])})</td>' for p in (b, f)) + "</tr>"
                                  for b, f in zip(growth["basic"], growth["fixed"])) + "</tbody></table>",
        "json": json.dumps({"clients": CLIENTS,
                            "growth": [{"key": k, "label": GROWTH_LABELS[k], "points": v} for k, v in growth.items()],
                            "demo": [{"key": k, "label": DEMO_LABELS[k], "points": v} for k, v in demo.items()]}, separators=(",", ":")),
    }
    page = re.sub(r"\{\{(\w+)\}\}", lambda m: fill[m[1]], (ROOT / "site/template.html").read_text(encoding="utf-8"))
    (DOCS / "data").mkdir(parents=True, exist_ok=True)
    (DOCS / "index.html").write_text(page, encoding="utf-8", newline="\n")
    (DOCS / ".nojekyll").touch()
    for source, target in (("runs-full.csv", "runs.csv"), ("moves-full.csv", "moves.csv"), ("separate-cost.csv", "separate-cost.csv"),
                           ("demo-shared.csv", "demo-shared.csv"), ("demo-fair.csv", "demo-fair.csv")):
        shutil.copyfile(RESULTS / source, DOCS / "data" / target)
    for key in ("headline", "basic_max", "fixed_max", "failed_share", "tame_queries", "move_note", "separate_mb", "validity"):
        print(f"{key}: {fill[key]}")


NOTES = json.loads((ROOT / "site/notes.json").read_text(encoding="utf-8"))

if __name__ == "__main__":
    main()
