// The viewer's playback log (web-player.md → Logs): the same Stall:/Playback: lines a TV's Send logs
// carries, so buffering on a phone can be traced. Lines are batched and sent to the companion, which
// keeps them in the device's log file. Pure bookkeeping here; WatchScreen feeds it the events.

/** One stream's bookkeeping. [now] and [network] are injectable for tests. */
export class PlaybackLog {
  private samples: { at: number; bytes: number }[] = [];
  private bytes = 0;
  private startedAt = 0;
  private playingSince = 0;
  private playedMs = 0;
  private stallStartedAt = 0;
  private bytesAtStall = 0;
  private stalledMs = 0;
  private stalls = 0;
  private label: string | null = null;

  constructor(
    private readonly write: (line: string) => void,
    private readonly now: () => number = Date.now,
    private readonly network: () => string = describeNetwork,
  ) {}

  /** A channel starts: [engine] is how the browser plays it (hls.js, or Safari's own). */
  begin(label: string, engine: string) {
    this.end();
    this.label = label;
    this.startedAt = this.now();
    this.write(`Tune ${label} (${engine}; ${this.network()})`);
  }

  /** hls.js loaded a fragment of [bytes]; Safari's own player doesn't say, so its rates read "unknown". */
  loaded(bytes: number) {
    this.bytes += bytes;
    const t = this.now();
    this.samples.push({ at: t, bytes: this.bytes });
    while (this.samples.length > 0 && t - this.samples[0].at > 70_000) this.samples.shift();
  }

  playing() {
    const t = this.now();
    if (this.stallStartedAt) {
      const ms = t - this.stallStartedAt;
      this.stalledMs += ms;
      this.write(`Stall: resumed after ${seconds(ms)}, download during it ${mbps(this.bytes - this.bytesAtStall, ms)}`);
      this.stallStartedAt = 0;
    } else if (!this.playingSince && !this.playedMs && this.startedAt) {
      this.write(`First frame after ${seconds(t - this.startedAt)}`);
    }
    if (!this.playingSince) this.playingSince = t;
  }

  /** The video element is waiting for data. Before the first frame that's tuning, not a stall. */
  waiting() {
    if (!this.label || !this.playingSince || this.stallStartedAt) return;
    const t = this.now();
    this.playedMs += t - this.playingSince;
    this.playingSince = 0;
    this.stalls++;
    this.stallStartedAt = t;
    this.bytesAtStall = this.bytes;
    this.write(`Stall: buffering ${seconds(this.playedMs)} into ${this.label}, download ${this.rate(10_000)} over 10 s, ${this.rate(60_000)} over 60 s (${this.network()})`);
  }

  /** hls.js switched quality. */
  level(height: number | undefined, bitrate: number | undefined) {
    this.write(`Quality: ${height ? `${height}p` : "unknown size"}${bitrate ? `, ${(bitrate / 1_000_000).toFixed(1)} Mbps` : ""}`);
  }

  error(message: string) {
    this.write(`Player error: ${message} (${this.network()})`);
  }

  /** The channel stops: a summary when it played a minute or stalled. */
  end() {
    if (!this.label) return;
    const t = this.now();
    if (this.stallStartedAt) this.stalledMs += t - this.stallStartedAt;
    if (this.playingSince) this.playedMs += t - this.playingSince;
    if (this.playedMs >= 60_000 || this.stalls > 0) {
      const s = this.stalls;
      this.write(`Playback: ${this.label} played ${seconds(this.playedMs)}, ${s} stall${s === 1 ? "" : "s"}` +
        `${s > 0 ? ` (${seconds(this.stalledMs)} in all)` : ""}, average download ${mbps(this.bytes, this.playedMs + this.stalledMs)} (${this.network()})`);
    }
    this.label = null;
    this.samples = []; this.bytes = 0; this.startedAt = 0;
    this.playingSince = 0; this.playedMs = 0; this.stallStartedAt = 0; this.stalledMs = 0; this.stalls = 0;
  }

  private rate(windowMs: number): string {
    const t = this.now();
    const from = this.samples.find((s) => t - s.at <= windowMs);
    return from ? mbps(this.bytes - from.bytes, t - from.at) : "unknown";
  }
}

export const seconds = (ms: number) =>
  ms < 60_000 ? `${(ms / 1000).toFixed(1)} s` : `${Math.floor(ms / 60_000)} min ${Math.floor((ms % 60_000) / 1000)} s`;

const mbps = (bytes: number, ms: number) => (ms <= 0 || bytes <= 0 ? "unknown" : `${((bytes * 8) / ms / 1000).toFixed(1)} Mbps`);

/** What the browser says about its connection; Safari says nothing, so it's often "network unknown". */
function describeNetwork(): string {
  const c = (navigator as Navigator & { connection?: { type?: string; effectiveType?: string; downlink?: number } }).connection;
  if (!c) return navigator.onLine ? "network unknown" : "offline";
  const parts = [c.type, c.effectiveType && `${c.effectiveType} class`, c.downlink && `~${c.downlink} Mbps`].filter(Boolean);
  return parts.length ? parts.join(", ") : "network unknown";
}

/** Batches timestamped lines and hands them to [send] every [everyMs], and at once on [flush]. */
export class LogBatcher {
  private lines: string[] = [];
  private timer: ReturnType<typeof setInterval> | null = null;

  constructor(private readonly send: (text: string) => void, everyMs = 30_000) {
    this.timer = setInterval(() => this.flush(), everyMs);
  }

  add = (line: string) => {
    this.lines.push(`${new Date().toISOString()} ${line}`);
    if (this.lines.length >= 200) this.flush();
  };

  flush() {
    if (this.lines.length === 0) return;
    const text = this.lines.join("\n");
    this.lines = [];
    this.send(text);
  }

  close() {
    this.flush();
    if (this.timer) clearInterval(this.timer);
    this.timer = null;
  }
}
