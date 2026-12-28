import { useEffect, useState } from "react";
import type { Frame } from "./types";

const KEEP = 130; // a little over one full run at two frames a second

/** Recent frames from the server, oldest first. The browser reconnects by itself after a dropped connection. */
export function useFrames() {
  const [frames, setFrames] = useState<Frame[]>([]);
  const [connected, setConnected] = useState(false);
  useEffect(() => {
    const source = new EventSource("/api/events");
    source.onopen = () => setConnected(true);
    source.onerror = () => setConnected(false);
    source.onmessage = (event) => {
      const frame: Frame = JSON.parse(event.data);
      setFrames((old) => {
        const last = old[old.length - 1];
        const newRun = frame.phase === "quiet" && last?.phase !== "quiet";
        return newRun ? [frame] : [...old, frame].slice(-KEEP);
      });
    };
    return () => source.close();
  }, []);
  return { frames, connected };
}
