import { useEffect, useState } from "react";
import { Plot } from "./Plot";
import type { Mode, Results, Stat } from "./types";

const STEP_NAMES: Record<string, string> = {
  shared: "Shared (baseline)",
  rollups: "+ min/max summaries",
  ingest: "+ write queue per customer",
  fair: "+ fair query slots",
  dedicated: "+ dedicated database for A",
};
const MODES: { id: Mode; label: string; color: string; dash?: number[] }[] = [
  { id: "shared", label: "Shared", color: "--blue" },
  { id: "fair", label: "Fair", color: "--orange", dash: [8, 4] },
  { id: "dedicated", label: "Dedicated", color: "--aqua", dash: [2, 4] },
];

const num = (n: number | null) => (n === null ? "–" : Math.round(n).toLocaleString());
const range = (s: Stat) => `${num(s.min)}–${num(s.max)}`;

export function ResultsView() {
  const [results, setResults] = useState<Results | null>(null);
  const [failed, setFailed] = useState(false);
  useEffect(() => {
    fetch("/results.json")
      .then((r) => (r.ok ? r.json() : Promise.reject(new Error(String(r.status)))))
      .then(setResults)
      .catch(() => setFailed(true));
  }, []);
  if (failed) return <p>Benchmark results could not be loaded.</p>;
  if (!results) return <p>Loading results…</p>;

  const loads = [...new Set(results.sweep.map((s) => s.load))].sort((x, y) => x - y);
  const p99 = (mode: Mode, load: number) =>
    results.sweep.find((s) => s.variant === mode && s.load === load)?.p99.median ?? null;

  return (
    <>
      <p>
        Recorded, not live: {results.runs} runs on {results.machine}, {results.invalid} excluded as invalid. Values are
        medians.
      </p>
      <div className="scroll">
        <table>
          <thead>
            <tr>
              <th>Setup</th>
              <th>B/C p99 alone (ms)</th>
              <th>B/C p99 with A at {results.noisyLoad}x (ms)</th>
              <th>Range (ms)</th>
              <th>Interference</th>
              <th>Data delay p99 (ms)</th>
              <th>Rows read per query</th>
              <th>A p99 (ms)</th>
            </tr>
          </thead>
          <tbody>
            {results.steps.map((s) => (
              <tr key={s.variant}>
                <th>{STEP_NAMES[s.variant] ?? s.variant}</th>
                <td>{num(s.alone.median)}</td>
                <td>{num(s.noisy.median)}</td>
                <td>{range(s.noisy)}</td>
                <td>{s.interference === null ? "–" : `${s.interference.toFixed(1)}x`}</td>
                <td>{num(s.delay.median)}</td>
                <td>{num(s.readRows.median)}</td>
                <td>{num(s.noisyP99.median)}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      <Plot
        title="B/C query p99 as customer A grows (ms, log scale)"
        unit="ms"
        height={300}
        xTime={false}
        xLabel="Vehicles customer A flies at once"
        logY
        lines={[
          ...MODES.map(({ label, color, dash }) => ({ label, color, dash })),
          { label: `Target`, color: "--ink-2", dash: [2, 2] },
        ]}
        data={[loads, ...MODES.map((m) => loads.map((l) => p99(m.id, l))), loads.map(() => results.targetMs)]}
      />
      <ul>
        {MODES.map((m) => (
          <li key={m.id}>
            {m.label}:{" "}
            {results.maxLoad[m.id] === 0
              ? `missed the ${results.targetMs} ms target at every tested load`
              : `stayed within ${results.targetMs} ms up to ${results.maxLoad[m.id]}x, the highest tested load that did`}
          </li>
        ))}
      </ul>
    </>
  );
}
