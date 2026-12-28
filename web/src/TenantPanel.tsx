import { Plot } from "./Plot";
import type { Frame, TenantId } from "./types";

const ABOUT: Record<TenantId, { name: string; vehicle: string; signal: string; unit: string }> = {
  a: { name: "Customer A", vehicle: "Fixed-wing drones", signal: "", unit: "" },
  b: { name: "Customer B", vehicle: "Quadrotor", signal: "Battery voltage, last 60 seconds. A gap on the right means late data.", unit: "V" },
  c: { name: "Customer C", vehicle: "Hexarotor", signal: "Altitude, last 60 seconds. A gap on the right means late data.", unit: "m" },
};

/** The server sends 0 when nothing was measured in the last few seconds. */
const ms = (n: number) => (n === 0 ? "–" : `${Math.round(n).toLocaleString()} ms`);

export function TenantPanel({ id, frame }: { id: TenantId; frame: Frame }) {
  const about = ABOUT[id];
  const t = frame.tenants[id];
  const rows = t.chart?.data ?? [];
  const now = frame.at / 1000;
  return (
    <section className="panel">
      <h3>
        {about.name} <small>{about.vehicle}</small>
      </h3>
      <dl>
        <div>
          <dt>Query p99, last 5 s</dt>
          <dd>{ms(t.p99)}</dd>
        </div>
        <div>
          <dt>Data delay p99</dt>
          <dd>{ms(t.delay)}</dd>
        </div>
        <div>
          <dt>{id === "a" ? "Queries waiting" : "Rows written"}</dt>
          <dd>{(id === "a" ? t.queued : t.accepted).toLocaleString()}</dd>
        </div>
      </dl>
      {id === "a" ? (
        <p>
          A flies many drones at once and runs heavy analysis on them. Rows written: {t.accepted.toLocaleString()}. Rows rejected: {t.rejected.toLocaleString()}.
        </p>
      ) : (
        <Plot
          title={about.signal}
          unit={about.unit}
          band
          // The window always ends now, so a slow database shows up as a widening gap on the right.
          xRange={[now - 60, now]}
          lines={[
            { label: "low", color: "--blue" },
            { label: "high", color: "--blue" },
          ]}
          data={[rows.map((r) => Number(r[0])), rows.map((r) => r[1]), rows.map((r) => r[2])]}
        />
      )}
    </section>
  );
}
