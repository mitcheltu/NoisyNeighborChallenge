export type TenantId = "a" | "b" | "c";
export type Mode = "shared" | "fair" | "dedicated";

/** Rows are [time in seconds, lowest, highest]. ClickHouse may send the time as a string. */
export interface ChartData {
  data: [number | string, number, number][];
}

export interface TenantFrame {
  p99: number;
  delay: number;
  queued: number;
  accepted: number;
  rejected: number;
  chart: ChartData | null;
}

export interface Frame {
  phase: "idle" | "quiet" | "noisy" | "cooldown";
  variant: string;
  at: number;
  tenants: Record<TenantId, TenantFrame>;
}

export interface Stat {
  median: number | null;
  min: number | null;
  max: number | null;
}

export interface Step {
  variant: string;
  alone: Stat;
  noisy: Stat;
  interference: number | null;
  delay: Stat;
  readRows: Stat;
  noisyP99: Stat;
}

export interface Results {
  machine: string;
  noisyLoad: number;
  targetMs: number;
  runs: number;
  invalid: number;
  steps: Step[];
  sweep: { variant: Mode; load: number; p99: Stat }[];
  maxLoad: Record<Mode, number>;
}
