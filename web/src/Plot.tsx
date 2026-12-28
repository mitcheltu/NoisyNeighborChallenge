import { useEffect, useRef } from "react";
import uPlot from "uplot";
import "uplot/dist/uPlot.min.css";

export interface Line {
  label: string;
  color: string; // name of a CSS variable, such as "--blue"
  dash?: number[];
}

interface Props {
  title: string;
  data: uPlot.AlignedData;
  lines: Line[];
  unit: string;
  height?: number;
  xTime?: boolean;
  xLabel?: string;
  xRange?: [number, number];
  logY?: boolean;
  /** Fill between the first two lines. */
  band?: boolean;
  /** Vertical marker at this x value. */
  markX?: number;
}

const css = (name: string) => getComputedStyle(document.documentElement).getPropertyValue(name).trim();

/** Thin wrapper around uPlot. Hovering shows a crosshair and puts exact values in the legend. */
export function Plot(props: Props) {
  const box = useRef<HTMLDivElement>(null);
  const plot = useRef<uPlot | null>(null);
  const latest = useRef(props);
  latest.current = props;
  const { lines, height = 180, xTime = true, xLabel, logY = false, band = false, unit } = props;
  const shape = JSON.stringify([lines, height, xTime, xLabel, logY, band, unit]);

  useEffect(() => {
    const el = box.current!;
    const axis = { stroke: css("--ink-2"), grid: { stroke: css("--grid"), width: 1 }, ticks: { show: false } };
    const u = new uPlot(
      {
        width: el.clientWidth,
        height,
        scales: {
          x: { time: xTime, range: (_u, min, max) => latest.current.xRange ?? [min, max] },
          y: logY ? { distr: 3 } : {},
        },
        axes: [
          { ...axis, label: xLabel },
          { ...axis, size: 60 },
        ],
        series: [
          {},
          ...lines.map((l) => ({
            label: l.label,
            stroke: css(l.color),
            width: 2,
            dash: l.dash,
            points: { show: !xTime, size: 8 },
            value: (_u: uPlot, v: number | null) => (v == null ? "–" : `${v.toFixed(1)} ${unit}`),
          })),
        ],
        bands: band ? [{ series: [2, 1], fill: css(lines[0].color) + "33" }] : [],
        hooks: {
          draw: [
            (self) => {
              const x = latest.current.markX;
              if (x === undefined) return;
              const px = self.valToPos(x, "x", true);
              const { left, top, width, height: h } = self.bbox;
              if (px < left || px > left + width) return;
              self.ctx.save();
              self.ctx.strokeStyle = css("--ink-2");
              self.ctx.setLineDash([4, 4]);
              self.ctx.beginPath();
              self.ctx.moveTo(px, top);
              self.ctx.lineTo(px, top + h);
              self.ctx.stroke();
              self.ctx.restore();
            },
          ],
        },
      },
      latest.current.data,
      el,
    );
    plot.current = u;
    const resize = new ResizeObserver(() => u.setSize({ width: el.clientWidth, height }));
    resize.observe(el);
    return () => {
      resize.disconnect();
      u.destroy();
      plot.current = null;
    };
    // `shape` stands in for the option props; data changes are applied below without a rebuild.
  }, [shape]);

  useEffect(() => {
    plot.current?.setData(props.data);
  }, [props.data, props.markX]);

  return (
    <figure>
      <figcaption>{props.title}</figcaption>
      <div ref={box} />
    </figure>
  );
}
