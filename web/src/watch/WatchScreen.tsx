import Hls, { type ErrorData } from "hls.js";
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import type { z } from "zod";
import type { ChannelRow, GroupView, GroupsView, ListsView, WatchStream } from "../schema";
import { LogBatcher, PlaybackLog } from "./playbackLog";

/** Where the screen gets its data: the web admin asks by profile, a viewer by its device key. */
export interface WatchApi {
  lists(): Promise<ListsView>;
  groups(): Promise<GroupsView>;
  channels(filter: { q?: string; source?: string; group?: string; limit: number }): Promise<ChannelRow[]>;
  channel(streamId: string): Promise<ChannelRow>;
  stream(streamId: string): Promise<z.infer<typeof WatchStream>>;
  /** Called while a channel plays. */
  playing?(): void;
  /** Called as a channel stops: changing channel, leaving the page or closing it. */
  stopped?(streamId: string): void;
  /** The viewer's playback log (playbackLog.ts): batched lines for the companion to keep. */
  log?(text: string): void;
}

// localStorage can refuse (private windows); the choice then just isn't remembered.
function stored(key: string): string | null {
  try { return localStorage.getItem(key); } catch { return null; }
}
function store(key: string, value: string) {
  try { localStorage.setItem(key, value); } catch { /* not remembered */ }
}

const clock = (at: number) => new Date(at).toLocaleTimeString([], { hour: "numeric", minute: "2-digit" });

/**
 * Watch (web-player.md): live TV in the browser, straight from the provider's HLS, so the companion
 * serves lists and URLs but never relays video. Favorites, playlists, groups and search on the left;
 * the player on the right. Up/Down change channel, F is full screen, M mutes.
 */
export default function WatchScreen({ api }: { api: WatchApi }) {
  const [lists, setLists] = useState<ListsView | null>(null);
  const [groups, setGroups] = useState<GroupView[]>([]);
  const [list, setList] = useState(() => stored("signal.watch.list") ?? "favorites");
  const [group, setGroup] = useState(() => stored("signal.watch.group") ?? "");
  const [query, setQuery] = useState("");
  const [rows, setRows] = useState<ChannelRow[] | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [playing, setPlaying] = useState<ChannelRow | null>(null);

  useEffect(() => {
    api.lists().then(setLists).catch((e: Error) => setError(e.message));
    api.groups().then((g) => setGroups(g.groups.filter((x) => !x.hidden && x.count > 0))).catch(() => undefined);
  }, [api]);

  useEffect(() => { store("signal.watch.list", list); store("signal.watch.group", group); }, [list, group]);

  // What the left column shows: a search, a list, or one group's channels.
  useEffect(() => {
    let live = true;
    const text = query.trim();
    const load = (): Promise<ChannelRow[]> | null => {
      if (text) return api.channels({ q: text, limit: 100 });
      if (list === "favorites") return lists ? Promise.resolve(lists.favorites) : null;
      if (list.startsWith("playlist:")) return lists ? Promise.resolve(lists.playlists.find((p) => p.id === list.slice(9))?.channels ?? []) : null;
      const g = groups.find((x) => `${x.sourceId}\u0000${x.name}` === group);
      return g ? api.channels({ source: g.sourceId, group: g.name, limit: 500 }) : Promise.resolve([]);
    };
    const timer = setTimeout(() => {
      load()?.then((r) => { if (live) { setRows(r.filter((c) => !c.unavailable)); setError(null); } }).catch((e: Error) => { if (live) setError(e.message); });
    }, text ? 300 : 0);
    return () => { live = false; clearTimeout(timer); };
  }, [api, list, group, query, lists, groups]);

  const step = useCallback((by: number) => {
    if (!rows?.length) return;
    const i = playing ? rows.findIndex((r) => r.streamId === playing.streamId) : -1;
    setPlaying(rows[(i + by + rows.length) % rows.length]);
  }, [rows, playing]);

  return (
    <div className="page watch">
      <div className="watch-list">
        <div className="filters">
          <select value={list} onChange={(e) => setList(e.target.value)} aria-label="List">
            <option value="favorites">Favorites</option>
            {lists?.playlists.map((p) => <option key={p.id} value={`playlist:${p.id}`}>{p.name}</option>)}
            <option value="group">Groups</option>
          </select>
          {list === "group" && (
            <select value={group} onChange={(e) => setGroup(e.target.value)} aria-label="Group">
              <option value="">Choose a group</option>
              {groups.map((g) => <option key={`${g.sourceId}\u0000${g.name}`} value={`${g.sourceId}\u0000${g.name}`}>{g.title} ({g.count})</option>)}
            </select>
          )}
          <input type="search" placeholder="Search channels" value={query} onChange={(e) => setQuery(e.target.value)} />
        </div>
        {error && <p className="error-text">{error}</p>}
        {rows && rows.length === 0 && <p className="detail">{query ? "No channels match." : list === "favorites" ? "No favorites yet. Add them on the TV or on the Channels page." : "No channels here."}</p>}
        <ul className="watch-rows">
          {rows?.map((r) => (
            <li key={r.streamId}>
              <button className={playing?.streamId === r.streamId ? "selected" : ""} onClick={() => setPlaying(r)}>
                <span className="number">{r.number}</span>
                {r.logo ? <img className="logo" src={r.logo} alt="" loading="lazy" /> : <span className="logo" />}
                <span className="grow">
                  <span className="name">{r.name}</span>
                  {r.now && <span className="detail small now">{r.now.title}</span>}
                </span>
              </button>
            </li>
          ))}
        </ul>
      </div>
      <Player channel={playing} api={api} onStep={step} />
    </div>
  );
}

/** Why a stream didn't play, in words: the provider's refusals mostly mean the account's connection is taken. */
function describe(data: ErrorData): string {
  const code = data.response?.code;
  if (data.type === Hls.ErrorTypes.NETWORK_ERROR) {
    if (code === 0 || code === undefined) return "The provider didn't answer, or the browser blocked the request.";
    if (code === 405 || code === 404) return `The provider doesn't have this channel right now (HTTP ${code}).`;
    return `The provider refused the stream (HTTP ${code}). If a TV is watching this source, it may be using the account's only connection.`;
  }
  if (data.type === Hls.ErrorTypes.MEDIA_ERROR) return "The browser can't decode this channel's video or audio.";
  return `Playback failed (${data.details}).`;
}

function Player({ channel, api, onStep }: { channel: ChannelRow | null; api: WatchApi; onStep: (by: number) => void }) {
  const video = useRef<HTMLVideoElement>(null);
  const [status, setStatus] = useState<string | null>(null);
  const [failed, setFailed] = useState(false);
  const [note, setNote] = useState<string | null>(null);
  const [detail, setDetail] = useState<ChannelRow | null>(null);
  const [attempt, setAttempt] = useState(0);

  // The viewer's playback log: one batcher for as long as the player is on screen (WatchApi.log).
  const log = useRef<PlaybackLog | null>(null);
  useEffect(() => {
    const send = api.log;
    if (!send) return;
    const batcher = new LogBatcher((text) => send(text));
    log.current = new PlaybackLog(batcher.add);
    const flush = () => { log.current?.end(); batcher.flush(); };
    window.addEventListener("pagehide", flush);
    return () => { window.removeEventListener("pagehide", flush); log.current?.end(); log.current = null; batcher.close(); };
  }, [api]);

  // One player per channel: a channel change destroys the old one first, so the browser never holds two of the provider's connections.
  useEffect(() => {
    const el = video.current;
    if (!channel || !el) return;
    let live = true;
    let hls: Hls | null = null;
    setStatus("Tuning…"); setFailed(false); setNote(null);
    const fail = (message: string) => { if (live) { setStatus(message); setFailed(true); log.current?.error(message); } };
    const play = () => el.play().catch((e: DOMException) => {
      // Autoplay with sound needs a click on the page; the channel list is one, but a reload isn't.
      if (e.name === "NotAllowedError") { el.muted = true; el.play().catch(() => undefined); }
    });
    api.stream(channel.streamId).then((w) => {
      if (!live) return;
      if (w.headersDropped) setNote("This source sets a User-Agent or Referer, which a browser can't send, so the provider may refuse it.");
      if (!w.hls) return fail("This channel isn't HLS, and browsers only play HLS.");
      if (Hls.isSupported()) {
        hls = new Hls({ manifestLoadingMaxRetry: 1, levelLoadingMaxRetry: 2, fragLoadingMaxRetry: 2 });
        log.current?.begin(channel.name, "hls.js");
        hls.on(Hls.Events.FRAG_LOADED, (_e, data) => log.current?.loaded(data.frag.stats.loaded));
        hls.on(Hls.Events.LEVEL_SWITCHED, (_e, data) => { const l = hls?.levels[data.level]; log.current?.level(l?.height, l?.bitrate); });
        let recovered = false;
        hls.on(Hls.Events.ERROR, (_e, data) => {
          if (!data.fatal) return;
          // A decode hiccup is often recoverable once; a second one isn't.
          if (data.type === Hls.ErrorTypes.MEDIA_ERROR && !recovered) { recovered = true; hls?.recoverMediaError(); return; }
          hls?.destroy(); hls = null;
          fail(describe(data));
        });
        hls.loadSource(w.url);
        hls.attachMedia(el);
        play();
      } else if (el.canPlayType("application/vnd.apple.mpegurl")) {
        el.src = w.url; // Safari plays HLS itself.
        log.current?.begin(channel.name, "Safari's own HLS");
        play();
      } else fail("This browser can't play HLS.");
    }).catch((e: Error) => fail(e.message));
    const onPlaying = () => { if (live) { setStatus(null); log.current?.playing(); } };
    const onWaiting = () => { if (live) { setStatus("Buffering…"); log.current?.waiting(); } };
    el.addEventListener("playing", onPlaying);
    el.addEventListener("waiting", onWaiting);
    let told = false;
    const stop = () => {
      log.current?.end();
      hls?.destroy(); hls = null; el.removeAttribute("src"); el.load();
      if (!told) { told = true; api.stopped?.(channel.streamId); }
    };
    window.addEventListener("pagehide", stop);
    return () => {
      live = false;
      el.removeEventListener("playing", onPlaying);
      el.removeEventListener("waiting", onWaiting);
      window.removeEventListener("pagehide", stop);
      stop();
    };
  }, [channel, api, attempt]);

  // Now and next, refreshed each minute (the list rows from Favorites don't carry programs).
  useEffect(() => {
    if (!channel) { setDetail(null); return; }
    let live = true;
    const load = () => api.channel(channel.streamId).then((d) => { if (live) setDetail(d); }).catch(() => undefined);
    load();
    const timer = setInterval(load, 60_000);
    return () => { live = false; clearInterval(timer); };
  }, [channel, api]);

  useEffect(() => {
    if (!channel || !api.playing) return;
    const timer = setInterval(() => api.playing?.(), 30_000);
    return () => clearInterval(timer);
  }, [channel, api]);

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      const t = e.target as HTMLElement;
      if (t.tagName === "INPUT" || t.tagName === "SELECT" || t.tagName === "TEXTAREA" || e.ctrlKey || e.metaKey || e.altKey) return;
      const el = video.current;
      if (e.key === "ArrowUp" || e.key === "ArrowDown") { e.preventDefault(); onStep(e.key === "ArrowDown" ? 1 : -1); }
      else if (e.key === "f" && el) { if (document.fullscreenElement) void document.exitFullscreen(); else void el.requestFullscreen().catch(() => undefined); }
      else if (e.key === "m" && el) el.muted = !el.muted;
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [onStep]);

  const now = detail?.now;
  const next = detail?.next;
  const progress = useMemo(() => now ? Math.min(100, Math.max(0, ((Date.now() - now.start) / (now.stop - now.start)) * 100)) : 0, [now]);

  return (
    <div className="watch-player">
      <div className="watch-video">
        <video ref={video} controls playsInline />
        {!channel && <div className="watch-overlay detail">Pick a channel.</div>}
        {channel && status && (
          <div className={failed ? "watch-overlay error-text" : "watch-overlay"}>
            <p>{status}</p>
            {failed && <button onClick={() => setAttempt((a) => a + 1)}>Try again</button>}
          </div>
        )}
      </div>
      {channel && (
        <div className="watch-info">
          <div className="row">
            <span className="section-title grow">{channel.number} · {channel.name}</span>
            <button onClick={() => onStep(-1)} title="Previous channel (Up)">Previous</button>
            <button onClick={() => onStep(1)} title="Next channel (Down)">Next</button>
          </div>
          {now ? (
            <>
              <div className="row"><span className="grow">{now.title}</span><span className="detail nowrap">{clock(now.start)}–{clock(now.stop)}</span></div>
              <div className="watch-progress"><div style={{ width: `${progress}%` }} /></div>
            </>
          ) : <p className="detail">No guide information.</p>}
          {next && <p className="detail">Next: {next.title} at {clock(next.start)}</p>}
          {note && <p className="detail small">{note}</p>}
          <p className="detail small watch-keys">Up and Down change channel, F is full screen, M mutes. The browser uses one of the source's connections while it plays.</p>
        </div>
      )}
    </div>
  );
}
