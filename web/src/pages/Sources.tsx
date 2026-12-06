import { useCallback, useEffect, useState, type FormEvent } from "react";
import { Link } from "react-router-dom";
import {
  addEpgSource, addSource, deleteEpgSource, deleteSource, getSources, moveEpgSource, refreshSource, revealPassword, saveAccounts, setDefaultEpg,
  setSourceEnabled, setSourceProfiles, testSource, updateEpgSource, updateSource, type AccountForm, type SourceForm,
} from "../admin";
import { ago, buildGuide } from "../api";
import { profileNames, useProfiles, useToast } from "../context";
import type { EpgSourceView, SourceView, SourcesView } from "../schema";
import { useSorted } from "../sort";

const blank: SourceForm = { name: "", kind: "XTREAM", url: "", username: "", password: "", userAgent: "", referrer: "", enabled: true, liveFormat: "TS", connectionLimit: 0 };

/**
 * Sources (PLAN §4.3.18 → 2): the sources and EPG sources, shared by every device. Credentials are
 * masked, with a reveal button. Refresh results are the companion's own copy (its nightly refresh).
 */
export default function Sources() {
  const { save, say } = useToast();
  const [data, setData] = useState<SourcesView | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [editing, setEditing] = useState<{ id: string | null; form: SourceForm } | null>(null);
  const [revealed, setRevealed] = useState<Record<string, string>>({});
  const [epgForm, setEpgForm] = useState<{ name: string; url: string } | null>(null);
  const { profiles } = useProfiles();
  /** Sources per profile (PLAN §9.1): the source being edited and the profiles ticked to show it. */
  const [choosing, setChoosing] = useState<{ source: SourceView; showOn: string[] } | null>(null);
  /** Provider accounts (PLAN §9.1): the source whose extra logins are being edited. */
  const [logins, setLogins] = useState<{ source: SourceView; accounts: AccountForm[] } | null>(null);

  /** The profiles that show the source: every profile but the ones that leave it out. */
  const shownOn = (s: SourceView) => profiles.filter((p) => !s.hiddenFor.includes(p.id)).map((p) => p.id);

  function profilesLabel(s: SourceView): string {
    const on = shownOn(s);
    if (on.length === profiles.length) return profiles.length > 1 ? "All profiles" : "Shown";
    return on.length === 0 ? "No profiles" : profileNames(on, profiles);
  }

  async function saveLogins(event: FormEvent) {
    event.preventDefault();
    if (!logins) return;
    if (await save("Logins saved · TVs pick theirs in device settings", () => saveAccounts(logins.source.id, logins.accounts), load)) setLogins(null);
  }
  const setLogin = (i: number, change: Partial<AccountForm>) =>
    logins && setLogins({ ...logins, accounts: logins.accounts.map((a, j) => (j === i ? { ...a, ...change } : a)) });

  async function saveProfiles(event: FormEvent) {
    event.preventDefault();
    if (!choosing) return;
    const { source, showOn } = choosing;
    const what = showOn.length === 0 ? `${source.name} is off on every profile` : `${source.name} shows on ${profileNames(showOn, profiles)}`;
    if (await save(what, () => setSourceProfiles(source.id, showOn), load)) setChoosing(null);
  }

  const load = useCallback(() => {
    getSources().then((d) => { setData(d); setError(null); }).catch((e: Error) => setError(e.message));
  }, []);
  const busy = !!data && (data.guideBuilding || data.sources.some((s) => s.refreshing));
  useEffect(() => {
    load();
    // Faster while something refreshes.
    const timer = setInterval(load, busy ? 3_000 : 30_000);
    return () => clearInterval(timer);
  }, [load, busy]);

  /** Streams the source plays at once: the user's limit, never above the provider's (Source.connections on the TV). */
  function connections(s: SourceView): number | null {
    const own = s.connectionLimit > 0 ? s.connectionLimit : null;
    return own != null && s.providerConnections != null ? Math.min(own, s.providerConnections) : (s.providerConnections ?? own);
  }

  function edit(s: SourceView) {
    setEditing({
      id: s.id,
      form: { name: s.name, kind: s.kind === "DEMO" ? "M3U" : s.kind, url: s.url, username: s.username, password: "", userAgent: s.userAgent ?? "", referrer: s.referrer ?? "", enabled: s.enabled, liveFormat: s.liveFormat === "HLS" ? "HLS" : "TS", connectionLimit: s.connectionLimit },
    });
  }

  async function submit(event: FormEvent) {
    event.preventDefault();
    if (!editing) return;
    const ok = await save(editing.id ? "Saved · every device" : "Source added · every device loads it", () => (editing.id ? updateSource(editing.id, editing.form) : addSource(editing.form)), load);
    if (ok) setEditing(null);
  }

  async function test() {
    if (!editing) return;
    say("Testing…");
    try { say(`Connected: ${(await testSource(editing.form)).result}`); } catch (e) { say((e as Error).message, true); }
  }

  async function reveal(s: SourceView) {
    if (revealed[s.id]) { setRevealed(({ [s.id]: _, ...rest }) => rest); return; }
    try { const { password } = await revealPassword(s.id); setRevealed((r) => ({ ...r, [s.id]: password })); } catch (e) { say((e as Error).message, true); }
  }

  async function addEpg(event: FormEvent) {
    event.preventDefault();
    if (!epgForm) return;
    if (await save("EPG source added · the guide rebuilds", () => addEpgSource(epgForm.name, epgForm.url), load)) setEpgForm(null);
  }

  /** Downloads one EPG source again, or all of them, and republishes the guide. */
  function refreshGuide(epgId?: string) {
    buildGuide(epgId).then(() => { say("Refreshing the guide…"); setTimeout(load, 500); }).catch((e: Error) => say(e.message, true));
  }

  function shift(e: EpgSourceView) {
    const text = window.prompt("Time shift in minutes (negative moves programs earlier)", String(e.timeShiftMinutes));
    if (text === null) return;
    const n = Number(text);
    if (!Number.isInteger(n)) { say("Enter a whole number of minutes.", true); return; }
    save("Saved", () => updateEpgSource(e.id, { timeShiftMinutes: n }), load);
  }

  const sourceTable = useSorted(data?.sources, {
    name: (s) => s.name, kind: (s) => s.kind, login: (s) => s.username, streams: (s) => s.streams, refreshed: (s) => s.lastRefreshedAt,
  });
  const epgTable = useSorted(data?.epgSources, {
    name: (e) => e.name, guide: (e) => (e.error ? null : e.channels), shift: (e) => e.timeShiftMinutes, refreshed: (e) => e.refreshedAt,
  });

  const f = editing?.form;
  const set = (patch: Partial<SourceForm>) => setEditing((e) => (e ? { ...e, form: { ...e.form, ...patch } } : e));

  return (
    <div className="page">
      <h1>Sources</h1>
      {error && <p className="error-text">{error}</p>}

      <section className="section first">
        <div className="row heading"><h2 className="section-title">IPTV sources</h2><button onClick={() => setEditing({ id: null, form: blank })}>Add source</button></div>
        {data && data.sources.length === 0 && <p className="detail">No sources yet. Add one here or on a TV.</p>}
        {data && data.sources.length > 0 && (
          <table className="table">
            <thead><tr>{sourceTable.header("name", "Name")}{sourceTable.header("kind", "Type")}{sourceTable.header("login", "Login")}{sourceTable.header("streams", "Channels")}<th>Connections</th><th>Profiles</th>{sourceTable.header("refreshed", "Last refresh")}<th /></tr></thead>
            <tbody>
              {sourceTable.rows.map((s) => (
                <tr key={s.id} className={s.enabled ? "" : "dim"}>
                  <td>{s.name}{!s.enabled && <span className="tag">Disabled</span>}<div className="detail small">{s.url}</div></td>
                  <td>{s.kind === "XTREAM" ? "Xtream Codes" : s.kind}</td>
                  <td>
                    {s.username || "—"}
                    {s.hasPassword && <> · <span className="mono">{revealed[s.id] ?? "••••••"}</span> <button className="link" onClick={() => reveal(s)}>{revealed[s.id] ? "Hide" : "Reveal"}</button></>}
                    {s.kind === "XTREAM" && <div className="detail small">
                      {s.accounts.length === 0 && "One login "}
                      {s.accounts.map((a) => (
                        <div key={a.id}>
                          + {a.name}{a.backup && <span className="tag">Backup</span>}
                          {a.expiresAt ? ` · expires ${new Date(a.expiresAt * 1000).toLocaleDateString()}` : ""}
                          {a.status && a.status !== "Active" && <span className="tag">{a.status}</span>}
                        </div>
                      ))}
                      <button className="link" onClick={() => setLogins({ source: s, accounts: s.accounts.map((a) => ({ id: a.id, name: a.name, username: a.username, password: "", backup: a.backup })) })}>Logins</button>
                    </div>}
                  </td>
                  <td>{s.streams.toLocaleString()}</td>
                  <td>
                    {connections(s) ?? "The provider's"}
                    {s.providerConnections != null && <div className="detail small">Provider allows {s.providerConnections}{s.expiresAt ? ` · expires ${new Date(s.expiresAt * 1000).toLocaleDateString()}` : ""}</div>}
                  </td>
                  <td>
                    {profilesLabel(s)}
                    <div><button className="link" onClick={() => setChoosing({ source: s, showOn: shownOn(s) })}>Choose</button></div>
                  </td>
                  <td>
                    {s.refreshing ? "Refreshing…" : s.lastRefreshedAt ? ago(s.lastRefreshedAt) : "Never"}
                    {s.lastError && <div className="error-text small">{s.lastError}</div>}
                  </td>
                  <td className="actions">
                    <button onClick={() => { refreshSource(s.id).then(() => { say("Refreshing…"); setTimeout(load, 500); }).catch((e: Error) => say(e.message, true)); }} disabled={s.refreshing || !s.enabled}>Refresh now</button>
                    {s.kind !== "DEMO" && <button onClick={() => edit(s)}>Edit</button>}
                    <button onClick={() => save(s.enabled ? "Disabled" : "Enabled", () => setSourceEnabled(s.id, !s.enabled), load)}>{s.enabled ? "Disable" : "Enable"}</button>
                    <button onClick={() => { if (window.confirm(`Remove ${s.name}? Its channels leave every list on every device, including Favorites and playlists.`)) save("Removed", () => deleteSource(s.id), load); }}>Remove</button>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        )}

        {choosing && (
          <form className="card form" onSubmit={saveProfiles}>
            <h2>Profiles for {choosing.source.name}</h2>
            <p className="detail">TVs on a ticked profile show this source&apos;s channels, movies and series. The others leave it out and stop refreshing it. Disable turns it off on every profile.</p>
            <fieldset><legend>Show on</legend>
              {profiles.map((p) => (
                <label key={p.id} className="check">
                  <input type="checkbox" checked={choosing.showOn.includes(p.id)}
                    onChange={() => setChoosing({ ...choosing, showOn: choosing.showOn.includes(p.id) ? choosing.showOn.filter((x) => x !== p.id) : [...choosing.showOn, p.id] })} />
                  {" "}{p.name}{p.devices.length > 0 && <span className="detail small"> · {p.devices.join(", ")}</span>}
                </label>
              ))}
            </fieldset>
            <div className="row">
              <button className="primary" type="submit" disabled={[...choosing.showOn].sort().join() === shownOn(choosing.source).sort().join()}>Save</button>
              <button type="button" onClick={() => setChoosing(null)}>Cancel</button>
            </div>
          </form>
        )}

        {logins && (
          <form className="card form" onSubmit={saveLogins}>
            <h2>Logins for {logins.source.name}</h2>
            <p className="detail">
              More subscriptions to the same server, for TVs that share a profile. Each TV plays from the login chosen in its device
              settings (Devices &amp; Profiles), or {logins.source.name}&apos;s own ({logins.source.username || "its login"}) when none is. If the
              provider says that login is in use when the TV starts watching, it borrows one with a free stream. Mark another
              profile&apos;s own login <em>Backup only</em>: it&apos;s borrowed last, only while nothing plays on it, and handed back when that
              profile starts watching.
            </p>
            {logins.accounts.length === 0 && <p className="detail">No other logins yet.</p>}
            {logins.accounts.map((a, i) => (
              <div className="row" key={a.id ?? `new-${i}`}>
                <label>Name<input value={a.name} onChange={(e) => setLogin(i, { name: e.target.value })} placeholder={a.username || "Living room"} /></label>
                <label>Username<input value={a.username} onChange={(e) => setLogin(i, { username: e.target.value })} autoComplete="off" required /></label>
                <label>Password<input type="password" value={a.password} onChange={(e) => setLogin(i, { password: e.target.value })} autoComplete="new-password" placeholder={a.id ? "Unchanged" : ""} required={!a.id} /></label>
                <label className="check" title="Another profile's own login: borrowed last, and given back when that profile starts watching"><input type="checkbox" checked={!!a.backup} onChange={(e) => setLogin(i, { backup: e.target.checked })} /> Backup only</label>
                <button type="button" onClick={() => setLogins({ ...logins, accounts: logins.accounts.filter((_, j) => j !== i) })}>Remove</button>
              </div>
            ))}
            <div className="row">
              <button type="button" onClick={() => setLogins({ ...logins, accounts: [...logins.accounts, { name: "", username: "", password: "" }] })}>Add login</button>
            </div>
            <div className="row">
              <button className="primary" type="submit">Save</button>
              <button type="button" onClick={() => setLogins(null)}>Cancel</button>
            </div>
          </form>
        )}

        {f && (
          <form className="card form" onSubmit={submit}>
            <h2>{editing?.id ? "Edit source" : "Add source"}</h2>
            <label>Name<input value={f.name} onChange={(e) => set({ name: e.target.value })} required /></label>
            <label>Type
              <select value={f.kind} onChange={(e) => set({ kind: e.target.value as SourceForm["kind"] })}>
                <option value="XTREAM">Xtream Codes</option>
                <option value="M3U">M3U playlist</option>
              </select>
            </label>
            <label>{f.kind === "XTREAM" ? "Server URL" : "Playlist URL"}<input value={f.url} onChange={(e) => set({ url: e.target.value })} required placeholder={f.kind === "XTREAM" ? "http://host:8080" : "http://…/playlist.m3u"} /></label>
            {f.kind === "XTREAM" && <>
              <label>Username<input value={f.username} onChange={(e) => set({ username: e.target.value })} autoComplete="off" /></label>
              <label>Password<input type="password" value={f.password} onChange={(e) => set({ password: e.target.value })} autoComplete="new-password" placeholder={editing?.id ? "Unchanged" : ""} /></label>
              <label>Live format
                <select value={f.liveFormat} onChange={(e) => set({ liveFormat: e.target.value as "TS" | "HLS" })}>
                  <option value="TS">TS (faster zapping)</option>
                  <option value="HLS">HLS (more stable on some providers)</option>
                </select>
              </label>
            </>}
            {f.kind === "M3U" && <label>Connections allowed<input type="number" min={1} max={50} value={f.connectionLimit} onChange={(e) => set({ connectionLimit: Number(e.target.value) })} /></label>}
            {f.kind === "XTREAM" && (() => {
              // Xtream reports its own limit; this can only lower it (PLAN §4.3.15 → Connection limit). 0 is the provider's.
              const provider = data?.sources.find((s) => s.id === editing?.id)?.providerConnections ?? null;
              const max = provider ?? 6;
              return (
                <label>Connections
                  <select value={provider != null && f.connectionLimit >= provider ? 0 : f.connectionLimit} onChange={(e) => set({ connectionLimit: Number(e.target.value) })}>
                    <option value={0}>{provider != null ? `The provider's limit (${provider})` : "The provider's limit"}</option>
                    {Array.from({ length: max - 1 }, (_, i) => i + 1).map((n) => <option key={n} value={n}>{n} at a time</option>)}
                  </select>
                </label>
              );
            })()}
            <label>User agent (optional)<input value={f.userAgent} onChange={(e) => set({ userAgent: e.target.value })} /></label>
            <label>Referrer (optional)<input value={f.referrer} onChange={(e) => set({ referrer: e.target.value })} /></label>
            <div className="row">
              <button className="primary" type="submit">Save</button>
              <button type="button" onClick={test}>Test connection</button>
              <button type="button" onClick={() => setEditing(null)}>Cancel</button>
            </div>
          </form>
        )}
      </section>

      <section className="section">
        <div className="row heading"><h2 className="section-title">EPG sources</h2><button onClick={() => setEpgForm({ name: "", url: "" })}>Add EPG source</button></div>
        <p className="detail">The guide uses the default first, then the others in this order for channels the default doesn't cover.</p>
        {data && data.epgSources.length > 0 && (
          <table className="table">
            <thead><tr>{!epgTable.sorted && <th>Order</th>}{epgTable.header("name", "Name")}{epgTable.header("guide", "Guide")}{epgTable.header("shift", "Time shift")}{epgTable.header("refreshed", "Last refresh")}<th /></tr></thead>
            <tbody>
              {epgTable.rows.map((e, i) => (
                <tr key={e.id} className={e.enabled ? "" : "dim"}>
                  {!epgTable.sorted && <td className="nowrap">
                    <button className="link" disabled={i === 0} onClick={() => save("Moved", () => moveEpgSource(e.id, i - 1), load)} aria-label="Move up">↑</button>
                    <button className="link" disabled={i === data.epgSources.length - 1} onClick={() => save("Moved", () => moveEpgSource(e.id, i + 1), load)} aria-label="Move down">↓</button>
                  </td>}
                  <td>{e.name}{e.isDefault && <span className="tag">Default</span>}{!e.enabled && <span className="tag">Disabled</span>}<div className="detail small">{e.kind === "XMLTV" ? e.url : e.kind === "XTREAM" ? "The source's own xmltv.php" : "Demo"}</div></td>
                  <td>{e.error ? <span className="error-text">{e.error}</span> : `${e.channels.toLocaleString()} channels · ${e.programs.toLocaleString()} programs`}</td>
                  <td>{e.timeShiftMinutes ? `${e.timeShiftMinutes > 0 ? "+" : ""}${e.timeShiftMinutes} min` : "None"}</td>
                  <td>{e.refreshing ? "Refreshing…" : e.refreshedAt ? ago(e.refreshedAt) : "Never"}</td>
                  <td className="actions">
                    <button onClick={() => refreshGuide(e.id)} disabled={data.guideBuilding || !e.enabled}>Refresh now</button>
                    {!e.isDefault && e.enabled && <button onClick={() => save("Default EPG source set", () => setDefaultEpg(e.id), load)}>Make default</button>}
                    <button onClick={() => shift(e)}>Time shift</button>
                    {e.kind === "XMLTV" && <button onClick={() => { const name = window.prompt("Name", e.name)?.trim(); if (name) save("Renamed", () => updateEpgSource(e.id, { name }), load); }}>Rename</button>}
                    <button onClick={() => save(e.enabled ? "Disabled" : "Enabled", () => updateEpgSource(e.id, { enabled: !e.enabled }), load)}>{e.enabled ? "Disable" : "Enable"}</button>
                    {e.kind === "XMLTV" && <button onClick={() => { if (window.confirm(`Remove ${e.name}? Channels mapped to it go back to automatic.`)) save("Removed", () => deleteEpgSource(e.id), load); }}>Remove</button>}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        )}
        {data && data.epgSources.some((e) => e.enabled) && (
          <div className="row">
            <button onClick={() => refreshGuide()} disabled={data.guideBuilding}>Refresh all</button>
            <span className="detail">The guide also refreshes nightly · <Link className="inline" to="/settings/companion">schedule</Link></span>
          </div>
        )}
        {epgForm && (
          <form className="card form" onSubmit={addEpg}>
            <h2>Add EPG source</h2>
            <label>Name<input value={epgForm.name} onChange={(e) => setEpgForm({ ...epgForm, name: e.target.value })} placeholder="Guide" /></label>
            <label>XMLTV URL, plain or .gz<input value={epgForm.url} onChange={(e) => setEpgForm({ ...epgForm, url: e.target.value })} required /></label>
            <div className="row"><button className="primary" type="submit">Add</button><button type="button" onClick={() => setEpgForm(null)}>Cancel</button></div>
          </form>
        )}
      </section>
    </div>
  );
}
