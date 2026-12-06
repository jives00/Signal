import { describe, expect, it } from "vitest";
import { PlaybackLog, seconds } from "./playbackLog";

function setup() {
  let t = 1_000_000;
  const lines: string[] = [];
  const log = new PlaybackLog((l) => lines.push(l), () => t, () => "wifi");
  return { log, lines, advance: (ms: number) => { t += ms; } };
}

describe("PlaybackLog", () => {
  it("logs a stall with the download rate, its end, and a summary", () => {
    const { log, lines, advance } = setup();
    log.begin("Fox 32", "hls.js");
    advance(1500);
    log.playing();
    // 2 Mbps for 10 s: 2.5 MB.
    for (let i = 0; i < 10; i++) { advance(1000); log.loaded(250_000); }
    log.waiting();
    advance(3000);
    log.loaded(1_500_000);
    log.playing();
    advance(60_000);
    log.end();
    expect(lines[0]).toBe("Tune Fox 32 (hls.js; wifi)");
    expect(lines[1]).toBe("First frame after 1.5 s");
    expect(lines[2]).toBe("Stall: buffering 10.0 s into Fox 32, download 2.0 Mbps over 10 s, 2.0 Mbps over 60 s (wifi)");
    expect(lines[3]).toBe("Stall: resumed after 3.0 s, download during it 4.0 Mbps");
    expect(lines[4]).toBe("Playback: Fox 32 played 1 min 10 s, 1 stall (3.0 s in all), average download 0.4 Mbps (wifi)");
  });

  it("doesn't count tuning as a stall, and says nothing for a channel zapped through", () => {
    const { log, lines, advance } = setup();
    log.begin("ESPN", "Safari's own HLS");
    log.waiting();
    advance(2000);
    log.playing();
    advance(5000);
    log.end();
    expect(lines).toEqual(["Tune ESPN (Safari's own HLS; wifi)", "First frame after 2.0 s"]);
  });

  it("reads rates as unknown without fragment sizes", () => {
    const { log, lines, advance } = setup();
    log.begin("CBS 2", "Safari's own HLS");
    log.playing();
    advance(5000);
    log.waiting();
    expect(lines.at(-1)).toContain("download unknown over 10 s, unknown over 60 s");
  });

  it("formats durations like the TV", () => {
    expect(seconds(4200)).toBe("4.2 s");
    expect(seconds(125_000)).toBe("2 min 5 s");
  });
});
