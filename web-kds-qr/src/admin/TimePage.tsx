import { Fragment } from 'preact';
import { useEffect, useState } from 'preact/hooks';
import { formatCents } from '../shared/money';
import { Note, message, type Ctx, type NoteValue, type Store } from './common';
import { storesWith } from './nav';
import { wageText } from './staff';
import {
  addDays,
  canEditTime,
  canSetLock,
  clockText,
  dayOf,
  entryActions,
  entryPatch,
  hoursText,
  localToInstant,
  reasonField,
  saveEntry,
  timeError,
  weekError,
  weekStartFor,
  type Entry,
  type Punch,
  type Roster,
  type TimeSettings,
  type Week,
} from './time';

const enc = encodeURIComponent;

function errorText(e: unknown): string {
  return timeError(e) ?? message(e);
}

function todayIn(zone: string): string {
  return dayOf(new Date().toISOString(), zone);
}

type Tab = 'entries' | 'punches' | 'week' | 'lock';

export function TimePage({ ctx }: { ctx: Ctx }) {
  const byId = new Map<string, Store>();
  for (const s of [...storesWith('TIME_EDIT', ctx.me.grants, ctx.stores, ctx.groups), ...storesWith('REPORTS_LABOR', ctx.me.grants, ctx.stores, ctx.groups)]) byId.set(s.id, s);
  const stores = ctx.stores.filter((s) => byId.has(s.id));
  const [storeId, setStoreId] = useState(stores[0]?.id ?? '');
  const [settings, setSettings] = useState<TimeSettings | null>(null);
  const [roster, setRoster] = useState<Roster | null>(null);
  const [tab, setTab] = useState<Tab>('entries');
  const [error, setError] = useState<string | null>(null);
  useEffect(() => {
    ctx.api.request<TimeSettings>('GET', '/admin/time-settings').then(setSettings, (e: unknown) => setError(message(e)));
  }, []);
  useEffect(() => {
    let live = true;
    setRoster(null);
    if (storeId !== '') {
      ctx.api.request<Roster>('GET', `/admin/stores/${enc(storeId)}/roster`)
        .then((r) => { if (live) setRoster(r); }, () => { if (live) setRoster({ people: [], jobs: [] }); });
    }
    return () => { live = false; };
  }, [storeId]);
  const editable = storeId !== '' && canEditTime(ctx.me.grants, ctx.groups, storeId);
  const labor = storeId !== '' && storesWith('REPORTS_LABOR', ctx.me.grants, [{ id: storeId }], ctx.groups).length === 1;
  const tabs: [Tab, string, boolean][] = [
    ['entries', 'Shifts', true],
    ['punches', 'Punch review', editable],
    ['week', 'Week and overtime', labor],
    ['lock', 'Pay period lock', canSetLock(ctx.me.grants)],
  ];
  const shown = tabs.find(([t, , ok]) => t === tab && ok) ? tab : 'entries';
  if (stores.length === 0) return <><h1>Time</h1><p>You cannot see time at any store.</p></>;
  return (
    <>
      <h1>Time</h1>
      <div class="row">
        <label>Store
          <select value={storeId} onChange={(e) => setStoreId(e.currentTarget.value)}>
            {stores.map((s) => <option key={s.id} value={s.id}>{s.name}</option>)}
          </select>
        </label>
      </div>
      <div class="tabs" role="tablist">
        {tabs.filter(([, , ok]) => ok).map(([t, label]) => (
          <button key={t} type="button" role="tab" aria-selected={shown === t} class={shown === t ? 'primary' : ''} onClick={() => setTab(t)}>{label}</button>
        ))}
      </div>
      {error && <p class="error" role="alert">{error}</p>}
      {settings === null ? (!error && <p class="muted">Loading…</p>) : (
        <>
          {shown === 'entries' && <Entries key={storeId} ctx={ctx} storeId={storeId} settings={settings} roster={roster} editable={editable} />}
          {shown === 'punches' && <Punches key={storeId} ctx={ctx} storeId={storeId} settings={settings} />}
          {shown === 'week' && <WeekView key={storeId} ctx={ctx} storeId={storeId} settings={settings} />}
          {shown === 'lock' && <Lock ctx={ctx} settings={settings} onChange={setSettings} />}
        </>
      )}
    </>
  );
}

function Entries({ ctx, storeId, settings, roster, editable }: { ctx: Ctx; storeId: string; settings: TimeSettings; roster: Roster | null; editable: boolean }) {
  const zone = settings.timezone;
  const start = weekStartFor(todayIn(zone), settings.workweekStartDow);
  const [from, setFrom] = useState(start);
  const [to, setTo] = useState(addDays(start, 6));
  const [person, setPerson] = useState('');
  const [reviewOnly, setReviewOnly] = useState(false);
  const [entries, setEntries] = useState<Entry[] | null>(null);
  const [note, setNote] = useState<NoteValue>(null);
  const [editing, setEditing] = useState<string | null>(null);
  const [adding, setAdding] = useState(false);
  const [asked, setAsked] = useState(0);
  const load = () => setAsked((n) => n + 1);
  useEffect(() => {
    let live = true;
    setNote(null);
    const q = new URLSearchParams({ location: storeId, from, to });
    if (person !== '') q.set('employee', person);
    if (reviewOnly) q.set('needsReview', 'true');
    ctx.api.request<Entry[]>('GET', `/admin/time-entries?${q.toString()}`).then(
      (rows) => { if (live) setEntries(rows); },
      (e: unknown) => { if (live) setNote({ kind: 'error', text: message(e) }); },
    );
    return () => { live = false; };
  }, [from, to, person, reviewOnly, asked]);
  const done = (text: string) => { setEditing(null); setAdding(false); load(); setNote({ kind: 'ok', text }); };
  return (
    <>
      <div class="row">
        <label>From<input type="date" value={from} onInput={(e) => setFrom(e.currentTarget.value)} /></label>
        <label>To<input type="date" value={to} onInput={(e) => setTo(e.currentTarget.value)} /></label>
        <label>Person
          <select value={person} onChange={(e) => setPerson(e.currentTarget.value)}>
            <option value="">Everyone</option>
            {(roster?.people ?? []).map((p) => <option key={p.employeeId} value={p.employeeId}>{p.displayName}</option>)}
          </select>
        </label>
        <label class="check"><input type="checkbox" checked={reviewOnly} onChange={(e) => setReviewOnly(e.currentTarget.checked)} />Needs review only</label>
      </div>
      <p class="muted">Times are in {zone}.</p>
      <Note note={note} onReload={load} />
      {entries === null ? <p class="muted">Loading…</p> : entries.length === 0 ? <p class="empty">No shifts in this range.</p> : (
        <table>
          <thead><tr><th>Day</th><th>Person</th><th>Job</th><th>In</th><th>Out</th><th class="num">Worked</th><th class="num">Wage</th><th></th></tr></thead>
          <tbody>
            {entries.map((e) => {
              const a = entryActions(e, editable, settings);
              const wage = wageText({ wageCents: e.wageCents ?? null, currency: ctx.stores.find((s) => s.id === storeId)?.currency ?? 'USD' });
              return (
                <Fragment key={e.id}>
                  <tr class={e.voided ? 'muted' : ''}>
                    <td>{dayOf(e.clockIn, zone)}</td>
                    <td>{e.displayName}</td>
                    <td>{e.jobName}</td>
                    <td>{clockText(e.clockIn, zone)}</td>
                    <td>{e.clockOut === null ? <span class="notice">Still in</span> : `${dayOf(e.clockOut, zone) === dayOf(e.clockIn, zone) ? '' : dayOf(e.clockOut, zone) + ' '}${clockText(e.clockOut, zone)}`}</td>
                    <td class="num">{hoursText(e.workedSeconds)}{e.breaks.length > 0 && <span class="muted"> ({e.breaks.length} {e.breaks.length === 1 ? 'break' : 'breaks'})</span>}</td>
                    <td class="num">{wage ?? ''}</td>
                    <td>
                      {e.voided && <span class="muted">Voided</span>}
                      {e.needsReview && !e.voided && <span class="notice" title={e.reviewReason ?? ''}>Needs review{e.reviewReason ? `: ${e.reviewReason}` : ''}</span>}
                      {e.source !== 'POS' && <span class="muted"> {e.source === 'OFFLINE' ? 'Offline' : 'Added by a manager'}</span>}
                      {a.locked && <span class="muted"> 🔒 Locked</span>}
                      {a.edit && <button type="button" class="link" onClick={() => setEditing(editing === e.id ? null : e.id)}>Edit</button>}
                    </td>
                  </tr>
                  {editing === e.id && (
                    <tr><td colSpan={8}><EntryEditor ctx={ctx} entry={e} zone={zone} roster={roster} onDone={done} onCancel={() => setEditing(null)} onReload={load} /></td></tr>
                  )}
                </Fragment>
              );
            })}
          </tbody>
        </table>
      )}
      {editable && (adding
        ? <AddShift ctx={ctx} storeId={storeId} zone={zone} roster={roster} settings={settings} onDone={done} onCancel={() => setAdding(false)} />
        : <button type="button" onClick={() => setAdding(true)}>Add a missed shift</button>)}
    </>
  );
}

function split(iso: string | null, zone: string): { date: string; time: string } {
  return iso === null ? { date: '', time: '' } : { date: dayOf(iso, zone), time: clockText(iso, zone) };
}

function TimeFields({ label, value, set }: { label: string; value: { date: string; time: string }; set: (v: { date: string; time: string }) => void }) {
  return (
    <fieldset class="row">
      <legend>{label}</legend>
      <input type="date" aria-label={`${label} date`} value={value.date} onInput={(e) => set({ ...value, date: e.currentTarget.value })} />
      <input type="time" aria-label={`${label} time`} value={value.time} onInput={(e) => set({ ...value, time: e.currentTarget.value })} />
    </fieldset>
  );
}

function EntryEditor({ ctx, entry, zone, roster, onDone, onCancel, onReload }: {
  ctx: Ctx; entry: Entry; zone: string; roster: Roster | null; onDone: (text: string) => void; onCancel: () => void; onReload: () => void;
}) {
  const [jobId, setJobId] = useState(entry.jobId);
  const [inAt, setIn] = useState(split(entry.clockIn, zone));
  const [outAt, setOut] = useState(split(entry.clockOut, zone));
  const [reason, setReason] = useState('');
  const [note, setNote] = useState<NoteValue>(null);
  const [busy, setBusy] = useState(false);
  const jobs = roster?.people.find((p) => p.employeeId === entry.employeeId)?.jobs ?? [{ jobId: entry.jobId, name: entry.jobName }];
  const r = reasonField(reason);
  const built = entryPatch(entry, { jobId, inDate: inAt.date, inTime: inAt.time, outDate: outAt.date, outTime: outAt.time }, zone);
  const save = async () => {
    if ('error' in r || 'error' in built) return;
    const patch = { ...built.patch, reason: r.reason };
    setBusy(true);
    setNote(null);
    try {
      const res = await saveEntry(ctx.api, entry.id, entry.version, patch);
      if (res.kind === 'conflict') setNote({ kind: 'conflict', text: res.message });
      else onDone('Shift saved.');
    } catch (e) {
      setNote({ kind: 'error', text: errorText(e) });
    } finally {
      setBusy(false);
    }
  };
  const voidIt = async () => {
    if ('error' in r) return;
    if (!window.confirm(`Void this shift for ${entry.displayName}? It stays on record but no longer counts.`)) return;
    setBusy(true);
    setNote(null);
    try {
      await ctx.api.request('POST', `/admin/time-entries/${enc(entry.id)}/void`, { reason: r.reason });
      onDone('Shift voided.');
    } catch (e) {
      setNote({ kind: 'error', text: errorText(e) });
    } finally {
      setBusy(false);
    }
  };
  return (
    <form onSubmit={(e) => { e.preventDefault(); void save(); }}>
      <label>Job
        <select value={jobId} onChange={(e) => setJobId(e.currentTarget.value)}>
          {jobs.map((j) => <option key={j.jobId} value={j.jobId}>{j.name}</option>)}
        </select>
      </label>
      <TimeFields label="Clock in" value={inAt} set={setIn} />
      <TimeFields label="Clock out" value={outAt} set={setOut} />
      {'error' in built && built.error !== 'Change something first' && <p class="error">{built.error}.</p>}
      <label>Reason (required)<input required maxLength={200} value={reason} onInput={(e) => setReason(e.currentTarget.value)} /></label>
      <Note note={note} onReload={onReload} />
      <div class="row">
        <button type="submit" class="primary" disabled={busy || 'error' in r || 'error' in built}>Save</button>
        <button type="button" class="danger" disabled={busy || 'error' in r} onClick={() => void voidIt()}>Void</button>
        <button type="button" class="link" onClick={onCancel}>Cancel</button>
      </div>
    </form>
  );
}

function AddShift({ ctx, storeId, zone, roster, settings, onDone, onCancel }: {
  ctx: Ctx; storeId: string; zone: string; roster: Roster | null; settings: TimeSettings; onDone: (text: string) => void; onCancel: () => void;
}) {
  const people = (roster?.people ?? []).filter((p) => p.employeeId !== settings.myEmployeeId);
  const [personId, setPersonId] = useState('');
  const [jobId, setJobId] = useState('');
  const [inAt, setIn] = useState({ date: todayIn(zone), time: '' });
  const [outAt, setOut] = useState({ date: todayIn(zone), time: '' });
  const [reason, setReason] = useState('');
  const [note, setNote] = useState<NoteValue>(null);
  const [busy, setBusy] = useState(false);
  const jobs = people.find((p) => p.employeeId === personId)?.jobs ?? [];
  const r = reasonField(reason);
  const clockIn = localToInstant(inAt.date, inAt.time, zone);
  const clockOut = localToInstant(outAt.date, outAt.time, zone);
  const ready = personId !== '' && jobId !== '' && clockIn !== null && clockOut !== null && !('error' in r);
  const add = async () => {
    if (!ready || 'error' in r) return;
    setBusy(true);
    setNote(null);
    try {
      await ctx.api.request('POST', '/admin/time-entries', { employeeId: personId, jobId, locationId: storeId, clockIn, clockOut, reason: r.reason });
      onDone('Shift added.');
    } catch (e) {
      setNote({ kind: 'error', text: errorText(e) });
    } finally {
      setBusy(false);
    }
  };
  return (
    <form onSubmit={(e) => { e.preventDefault(); void add(); }}>
      <h2>Add a missed shift</h2>
      <label>Person
        <select value={personId} onChange={(e) => { setPersonId(e.currentTarget.value); setJobId(''); }}>
          <option value="">Pick a person</option>
          {people.map((p) => <option key={p.employeeId} value={p.employeeId}>{p.displayName}</option>)}
        </select>
      </label>
      <label>Job
        <select value={jobId} onChange={(e) => setJobId(e.currentTarget.value)}>
          <option value="">Pick a job</option>
          {jobs.map((j) => <option key={j.jobId} value={j.jobId}>{j.name}</option>)}
        </select>
      </label>
      <TimeFields label="Clock in" value={inAt} set={setIn} />
      <TimeFields label="Clock out" value={outAt} set={setOut} />
      <label>Reason (required)<input required maxLength={200} value={reason} onInput={(e) => setReason(e.currentTarget.value)} /></label>
      <Note note={note} />
      <div class="row">
        <button type="submit" class="primary" disabled={busy || !ready}>Add shift</button>
        <button type="button" class="link" onClick={onCancel}>Cancel</button>
      </div>
    </form>
  );
}

function Punches({ ctx, storeId, settings }: { ctx: Ctx; storeId: string; settings: TimeSettings }) {
  const [punches, setPunches] = useState<Punch[] | null>(null);
  const [reasons, setReasons] = useState<Record<string, string>>({});
  const [note, setNote] = useState<NoteValue>(null);
  const load = () => {
    ctx.api.request<Punch[]>('GET', `/admin/punches?location=${enc(storeId)}`).then(setPunches, (e: unknown) => setNote({ kind: 'error', text: message(e) }));
  };
  useEffect(load, []);
  const resolve = async (p: Punch) => {
    const r = reasonField(reasons[p.id] ?? '');
    if ('error' in r) return;
    setNote(null);
    try {
      await ctx.api.request('POST', `/admin/punches/${enc(p.id)}/resolve`, { reason: r.reason });
      setNote({ kind: 'ok', text: 'Marked resolved.' });
      load();
    } catch (e) {
      setNote({ kind: 'error', text: message(e) });
    }
  };
  const kinds: Record<string, string> = { IN: 'Clock in', OUT: 'Clock out', BREAK_START: 'Break start', BREAK_END: 'Break end' };
  return (
    <>
      <p class="muted">Offline punches the server could not place. Fix the shift if needed, then mark the punch resolved.</p>
      <Note note={note} />
      {punches === null ? <p class="muted">Loading…</p> : punches.length === 0 ? <p class="empty">Nothing to review.</p> : (
        <table>
          <thead><tr><th>When</th><th>Person</th><th>Punch</th><th>Why</th><th></th></tr></thead>
          <tbody>
            {punches.map((p) => {
              const r = reasonField(reasons[p.id] ?? '');
              return (
                <tr key={p.id}>
                  <td>{dayOf(p.at, settings.timezone)} {clockText(p.at, settings.timezone)}</td>
                  <td>{p.displayName}</td>
                  <td>{kinds[p.kind] ?? p.kind}{p.applied ? '' : ' (not applied)'}</td>
                  <td>{p.reviewReason ?? ''}</td>
                  <td class="row">
                    <input aria-label="Reason" placeholder="Reason" maxLength={200} value={reasons[p.id] ?? ''} onInput={(e) => setReasons({ ...reasons, [p.id]: e.currentTarget.value })} />
                    <button type="button" disabled={'error' in r} onClick={() => void resolve(p)}>Mark resolved</button>
                  </td>
                </tr>
              );
            })}
          </tbody>
        </table>
      )}
    </>
  );
}

function WeekView({ ctx, storeId, settings }: { ctx: Ctx; storeId: string; settings: TimeSettings }) {
  const [start, setStart] = useState(weekStartFor(todayIn(settings.timezone), settings.workweekStartDow));
  const [week, setWeek] = useState<Week | null>(null);
  const [error, setError] = useState<string | null>(null);
  useEffect(() => {
    let live = true;
    setWeek(null);
    setError(null);
    ctx.api.request<Week>('GET', `/admin/labor/week?location=${enc(storeId)}&weekStart=${enc(start)}`)
      .then((w) => { if (live) setWeek(w); }, (e: unknown) => { if (live) setError(weekError(e) ?? message(e)); });
    return () => { live = false; };
  }, [start]);
  const pick = (d: string) => { if (/^\d{4}-\d{2}-\d{2}$/.test(d)) setStart(weekStartFor(d, settings.workweekStartDow)); };
  return (
    <>
      <div class="row">
        <button type="button" onClick={() => setStart(addDays(start, -7))}>← Earlier</button>
        <label>Week of<input type="date" value={start} onInput={(e) => pick(e.currentTarget.value)} /></label>
        <button type="button" onClick={() => setStart(addDays(start, 7))}>Later →</button>
      </div>
      <p class="muted">{start} to {addDays(start, 6)}. Hours at all stores add up. Pay excludes bonuses and service charges.</p>
      {error && <p class="error" role="alert">{error}</p>}
      {week === null ? (!error && <p class="muted">Loading…</p>) : week.people.length === 0 ? <p class="empty">No hours this week.</p> : (
        <table>
          <thead><tr><th>Person</th><th class="num">Hours</th><th class="num">Overtime</th><th class="num">Regular rate</th><th class="num">Pay</th></tr></thead>
          <tbody>
            {week.people.map((p) => (
              <tr key={p.employeeId}>
                <td>{p.displayName}{p.exempt && <span class="muted"> (exempt)</span>}</td>
                <td class="num">{hoursText(p.workedSeconds)}</td>
                <td class="num">{p.overtimeSeconds > 0 ? <span class="notice">{hoursText(p.overtimeSeconds)}</span> : hoursText(0)}</td>
                <td class="num">{p.regularRateCents == null ? '' : formatCents(p.regularRateCents, week.currency)}</td>
                <td class="num">{p.totalCents == null ? '' : formatCents(p.totalCents, week.currency)}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
    </>
  );
}

function Lock({ ctx, settings, onChange }: { ctx: Ctx; settings: TimeSettings; onChange: (s: TimeSettings) => void }) {
  const [date, setDate] = useState(settings.timeLockedThrough ?? '');
  const [note, setNote] = useState<NoteValue>(null);
  const [busy, setBusy] = useState(false);
  const set = async (value: string | null) => {
    const ask = value === null
      ? 'Remove the pay period lock? Managers can then change any past shift again.'
      : `Lock all shifts on or before ${value}? Nobody can change them after this.`;
    if (!window.confirm(ask)) return;
    setBusy(true);
    setNote(null);
    try {
      const r = await ctx.api.request<{ timeLockedThrough: string | null }>('PATCH', '/admin/time-settings', { timeLockedThrough: value });
      onChange({ ...settings, timeLockedThrough: r.timeLockedThrough });
      setNote({ kind: 'ok', text: value === null ? 'Lock removed.' : `Locked through ${value}.` });
    } catch (e) {
      setNote({ kind: 'error', text: message(e) });
    } finally {
      setBusy(false);
    }
  };
  return (
    <>
      <p>{settings.timeLockedThrough === null ? 'No pay period is locked.' : `Shifts on or before ${settings.timeLockedThrough} are locked.`}</p>
      <div class="row">
        <label>Lock through<input type="date" value={date} onInput={(e) => setDate(e.currentTarget.value)} /></label>
        <button type="button" class="primary" disabled={busy || date === ''} onClick={() => void set(date)}>Set lock</button>
        {settings.timeLockedThrough !== null && <button type="button" disabled={busy} onClick={() => void set(null)}>Remove lock</button>}
      </div>
      <Note note={note} />
    </>
  );
}
