import { useMemo, useState } from "react";
import { Plot } from "./Plot";
import { ResultsView } from "./ResultsView";
import { TenantPanel } from "./TenantPanel";
import type { Mode } from "./types";
import { useFrames } from "./useFrames";

const MODES: { id: Mode; label: string; about: string }[] = [
  { id: "shared", label: "Shared", about: "Everyone uses one database, first come, first served." },
  { id: "fair", label: "Fair", about: "Same database, with separate queues and a cap on each customer's share." },
  { id: "dedicated", label: "Dedicated", about: "A gets its own database, using half of the same hardware." },
];
const PHASES = {
  idle: "Ready",
  quiet: "Everyone is quiet",
  noisy: "Customer A is running a big test",
  cooldown: "Finishing",
};

export function App() {
  const { frames, connected } = useFrames();
  const [mode, setMode] = useState<Mode>("shared");
  const [error, setError] = useState("");
  const frame = frames[frames.length - 1];

  const latency = useMemo<[number[], number[], number[]]>(
    () => [
      frames.map((f) => f.at / 1000),
      frames.map((f) => f.tenants.b.p99),
      frames.map((f) => f.tenants.c.p99),
    ],
    [frames],
  );
  const noisyAt = frames.find((f) => f.phase === "noisy")?.at;

  async function start() {
    setError("");
    const response = await fetch(`/api/run?variant=${mode}`, { method: "POST" }).catch(() => null);
    if (!response?.ok) {
      setError(response?.status === 409 ? "Someone else's run is in progress. You are watching it." : "Could not start.");
    }
  }

  return (
    <main>
      <header>
        <h1>Noisy Neighbor Lab</h1>
        <p>
          Three customers share one telemetry database. One of them starts a big test. What happens to the others, and
          what fixes it?
        </p>
      </header>

      <h2>Try it</h2>
      <fieldset>
        <legend>Setup</legend>
        {MODES.map((m) => (
          <label key={m.id}>
            <input type="radio" name="mode" checked={mode === m.id} onChange={() => setMode(m.id)} />
            <span>
              <strong>{m.label}.</strong> {m.about}
            </span>
          </label>
        ))}
      </fieldset>
      <button onClick={start} disabled={!connected || frame?.phase !== "idle"}>
        Start customer A's big test
      </button>
      <p role="status">
        {error || (connected && frame ? `${PHASES[frame.phase]}. Setup: ${frame.variant}.` : "Connecting…")}
      </p>

      {frame && (
        <>
          <div className="panels">
            <TenantPanel id="a" frame={frame} />
            <TenantPanel id="b" frame={frame} />
            <TenantPanel id="c" frame={frame} />
          </div>
          <Plot
            title="Query p99 for the quiet customers (ms). The dashed line marks the start of A's test."
            unit="ms"
            lines={[
              { label: "Customer B", color: "--blue" },
              { label: "Customer C", color: "--orange", dash: [8, 4] },
            ]}
            data={latency}
            markX={noisyAt === undefined ? undefined : noisyAt / 1000}
          />
        </>
      )}
      <p>
        The live demo is small and shares its server with the load generator, so treat it as an illustration. The
        numbers to trust are below.
      </p>

      <h2>Benchmark results</h2>
      <ResultsView />

      <h2>What is real</h2>
      <p>
        The sensor readings are real flights from PX4 Flight Review (CC-BY). The database, the queries and the slowdowns
        are real. The customers, the six hours of history made by repeating each flight, and the size of A's fleet are
        simulated.
      </p>
    </main>
  );
}
