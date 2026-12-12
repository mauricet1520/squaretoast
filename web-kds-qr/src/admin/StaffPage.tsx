import { useEffect, useRef, useState } from 'preact/hooks';
import { Back, Note, centsText, message, storeName, type Ctx, type NoteValue } from './common';
import { canEditJobs } from './jobs';
import { storesWith } from './nav';
import { PinReveal } from './pin';
import { canEditWage, employeePatch, equityField, newPersonBody, saveVersioned, wageField, wageText } from './staff';

type JobAssignment = { id: string; jobId: string; jobName: string; locationId: string; wageCents?: number; currency: string; wageNeedsReview: boolean; version: number };
type Employee = { id: string; displayName: string; ownerEquityBps: number; ownerActiveMgmt: boolean; hasPin: boolean; version: number; jobs: JobAssignment[]; otherStores: number };
type Job = { id: string; name: string; defaultWageCents: number; defaultWageCurrency: string };

const enc = encodeURIComponent;

export function StaffPage({ ctx, id }: { ctx: Ctx; id: string | undefined }) {
  return id === undefined ? <StaffList ctx={ctx} /> : <StaffEditor ctx={ctx} id={id} />;
}

function StaffList({ ctx }: { ctx: Ctx }) {
  const [people, setPeople] = useState<Employee[] | null>(null);
  const [q, setQ] = useState('');
  const [name, setName] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const merchantWide = canEditJobs(ctx.me.grants);
  const stores = storesWith('STAFF_MANAGE', ctx.me.grants, ctx.stores, ctx.groups);
  const [jobs, setJobs] = useState<Job[]>([]);
  const [jobId, setJobId] = useState('');
  const [storeId, setStoreId] = useState(stores[0]?.id ?? '');
  useEffect(() => {
    ctx.api.request<Employee[]>('GET', '/admin/employees').then(setPeople, (e: unknown) => setError(message(e)));
    ctx.api.request<Job[]>('GET', '/admin/jobs').then(setJobs, () => setJobs([]));
  }, []);
  const built = newPersonBody(merchantWide, name, jobId !== '' && storeId !== '' ? { jobId, locationId: storeId } : null);
  const shown = (people ?? []).filter((p) => p.displayName.toLowerCase().includes(q.trim().toLowerCase()));
  const add = async () => {
    setBusy(true);
    setError(null);
    try {
      if ('error' in built) return;
      const r = await ctx.api.request<{ id: string }>('POST', '/admin/employees', built.body);
      ctx.go(`/admin/staff/${r.id}`);
    } catch (e) {
      setError(message(e));
    } finally {
      setBusy(false);
    }
  };
  return (
    <>
      <h1>Staff</h1>
      <label>Search<input type="search" value={q} onInput={(e) => setQ(e.currentTarget.value)} /></label>
      {error && <p class="error" role="alert">{error}</p>}
      {people === null && !error ? <p class="muted">Loading…</p> : (
        <table>
          <thead><tr><th>Name</th><th>Jobs</th><th>POS PIN</th></tr></thead>
          <tbody>
            {shown.map((p) => (
              <tr key={p.id}>
                <td><a href={`/admin/staff/${p.id}`} onClick={(e) => { e.preventDefault(); ctx.go(`/admin/staff/${p.id}`); }}>{p.displayName}</a></td>
                <td>{p.jobs.map((j) => `${j.jobName} (${storeName(ctx, j.locationId)})`).join(', ') || '—'}</td>
                <td>{p.hasPin ? 'Set' : 'None'}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {people !== null && shown.length === 0 && <p class="empty">No staff match.</p>}
      <h2>Add a person</h2>
      <form class="row" onSubmit={(e) => { e.preventDefault(); void add(); }}>
        <label>Name<input required maxLength={100} value={name} onInput={(e) => setName(e.currentTarget.value)} /></label>
        <label>Job{merchantWide ? ' (optional)' : ''}<select value={jobId} onChange={(e) => setJobId(e.currentTarget.value)}>
          <option value="">{merchantWide ? 'None yet' : 'Choose…'}</option>
          {jobs.map((j) => <option key={j.id} value={j.id}>{j.name}</option>)}
        </select></label>
        <label>Store<select value={storeId} onChange={(e) => setStoreId(e.currentTarget.value)}>
          {stores.map((st) => <option key={st.id} value={st.id}>{st.name}</option>)}
        </select></label>
        <button type="submit" disabled={busy || name.trim() === '' || 'error' in built}>Add</button>
      </form>
    </>
  );
}

function StaffEditor({ ctx, id }: { ctx: Ctx; id: string }) {
  const [person, setPerson] = useState<Employee | null>(null);
  const [name, setName] = useState('');
  const [equity, setEquity] = useState('0');
  const [activeMgmt, setActiveMgmt] = useState(false);
  const [note, setNote] = useState<NoteValue>(null);
  const [busy, setBusy] = useState(false);
  const [, setTick] = useState(0);
  const pin = useRef(new PinReveal(ctx.api, () => setTick((t) => t + 1)));
  // The PIN must not outlive the page: drop it when the user leaves.
  useEffect(() => () => pin.current.close(), []);

  const load = () => {
    setNote(null);
    ctx.api.request<Employee>('GET', `/admin/employees/${enc(id)}`).then((p) => {
      setPerson(p);
      setName(p.displayName);
      setEquity(centsText(p.ownerEquityBps));
      setActiveMgmt(p.ownerActiveMgmt);
    }, (e: unknown) => setNote({ kind: 'error', text: message(e) }));
  };
  useEffect(load, [id]);

  const act = async (f: () => Promise<void>) => {
    setBusy(true);
    setNote(null);
    try {
      await f();
    } catch (e) {
      setNote({ kind: 'error', text: message(e) });
    } finally {
      setBusy(false);
    }
  };

  if (person === null) {
    return note ? <p class="error" role="alert">{note.text}</p> : <p class="muted">Loading…</p>;
  }
  const merchantWide = canEditJobs(ctx.me.grants);
  const eq = equityField(equity);
  const save = () => act(async () => {
    if ('error' in eq) return;
    const r = await saveVersioned(ctx.api, `/admin/employees/${enc(id)}`, person.version,
      employeePatch(merchantWide, person, { displayName: name, ownerEquityBps: eq.bps, ownerActiveMgmt: activeMgmt }), 'person');
    if (r.kind === 'conflict') {
      setNote({ kind: 'conflict', text: r.message });
    } else {
      load();
      setNote({ kind: 'ok', text: 'Saved.' });
    }
  });
  const archive = () => {
    if (!window.confirm(`Archive ${person.displayName}? They can no longer sign in to the POS.`)) return;
    void act(async () => {
      await ctx.api.request('POST', `/admin/employees/${enc(id)}/archive`);
      ctx.go('/admin/staff');
    });
  };
  const resetPin = () => {
    if (!window.confirm(`Reset the POS PIN for ${person.displayName}? Their old PIN stops working right away.`)) return;
    void pin.current.reset(id).then(load);
  };
  const p = pin.current;
  return (
    <>
      <Back ctx={ctx} to="/admin/staff" label="Staff" />
      <h1>{person.displayName}</h1>
      <form onSubmit={(e) => { e.preventDefault(); void save(); }}>
        <fieldset disabled={busy}>
          <label>Name<input required maxLength={100} value={name} onInput={(e) => setName(e.currentTarget.value)} /></label>
          {merchantWide && (
            <>
              <label>Ownership (%)<input inputMode="decimal" value={equity} aria-invalid={'error' in eq} onInput={(e) => setEquity(e.currentTarget.value)} /></label>
              {'error' in eq && <p class="error">{eq.error}</p>}
              <label class="check"><input type="checkbox" checked={activeMgmt} onChange={(e) => setActiveMgmt(e.currentTarget.checked)} />Owner who actively manages (kept out of tip pools)</label>
            </>
          )}
          <button type="submit" class="primary" disabled={'error' in eq || name.trim() === ''}>Save</button>
        </fieldset>
      </form>
      <Note note={note} onReload={load} />

      <h2>POS PIN</h2>
      <p>{person.hasPin ? 'This person has a PIN.' : 'No PIN yet.'} A new PIN is shown once. Give it to them in person.</p>
      <button type="button" disabled={p.busy} onClick={resetPin}>{person.hasPin ? 'Reset PIN' : 'Make a PIN'}</button>
      {p.error && <p class="error" role="alert">{p.error}</p>}
      {p.pin !== null && (
        <div class="dialog" role="dialog" aria-modal="true" aria-labelledby="pin-title">
          <h2 id="pin-title">New PIN for {person.displayName}</h2>
          <p class="pin" aria-live="polite">{p.pin}</p>
          <p>This PIN will not be shown again.</p>
          <button type="button" class="primary" onClick={() => p.close()}>Done</button>
        </div>
      )}

      <Jobs ctx={ctx} person={person} onChanged={load} />

      <h2>Archive</h2>
      <button type="button" class="danger" disabled={busy} onClick={archive}>Archive this person</button>
    </>
  );
}

function Jobs({ ctx, person, onChanged }: { ctx: Ctx; person: Employee; onChanged: () => void }) {
  const [jobs, setJobs] = useState<Job[]>([]);
  const stores = storesWith('STAFF_MANAGE', ctx.me.grants, ctx.stores, ctx.groups);
  const [jobId, setJobId] = useState('');
  const [storeId, setStoreId] = useState(stores[0]?.id ?? '');
  const [wage, setWage] = useState('');
  const [note, setNote] = useState<NoteValue>(null);
  const [busy, setBusy] = useState(false);
  useEffect(() => {
    ctx.api.request<Job[]>('GET', '/admin/jobs').then(setJobs, () => setJobs([]));
  }, []);

  const act = async (f: () => Promise<void>) => {
    setBusy(true);
    setNote(null);
    try {
      await f();
      onChanged();
    } catch (e) {
      setNote({ kind: 'error', text: message(e) });
    } finally {
      setBusy(false);
    }
  };
  const wageAllowed = storeId !== '' && canEditWage(ctx.me.grants, ctx.groups, storeId);
  const w = wage.trim() === '' ? null : wageField(wage);
  const add = () => act(async () => {
    if (w !== null && 'error' in w) return;
    await ctx.api.request('POST', `/admin/employees/${enc(person.id)}/jobs`,
      { jobId, locationId: storeId, wageCents: wageAllowed && w !== null ? w.cents : null });
    setWage('');
  });
  return (
    <>
      <h2>Jobs</h2>
      {person.otherStores > 0 && <p class="muted">Also works at {person.otherStores} {person.otherStores === 1 ? 'store' : 'stores'} you cannot see.</p>}
      {person.jobs.length === 0 ? <p class="empty">No jobs yet.</p> : (
        <table>
          <thead><tr><th>Job</th><th>Store</th><th class="num">Wage</th><th></th></tr></thead>
          <tbody>
            {person.jobs.map((j) => <JobRow key={j.id} ctx={ctx} person={person} job={j} busy={busy} act={act} onConflict={(text) => setNote({ kind: 'conflict', text })} />)}
          </tbody>
        </table>
      )}
      <Note note={note} onReload={onChanged} />
      {stores.length > 0 && jobs.length > 0 && (
        <form class="row" onSubmit={(e) => { e.preventDefault(); void add(); }}>
          <label>Job<select required value={jobId} onChange={(e) => setJobId(e.currentTarget.value)}>
            <option value="">Choose…</option>
            {jobs.map((j) => <option key={j.id} value={j.id}>{j.name}</option>)}
          </select></label>
          <label>Store<select required value={storeId} onChange={(e) => setStoreId(e.currentTarget.value)}>
            {stores.map((s) => <option key={s.id} value={s.id}>{s.name}</option>)}
          </select></label>
          {wageAllowed && <label>Wage (blank = job default)<input inputMode="decimal" value={wage} aria-invalid={w !== null && 'error' in w} onInput={(e) => setWage(e.currentTarget.value)} /></label>}
          {w !== null && 'error' in w && <p class="error">{w.error}</p>}
          <button type="submit" disabled={busy || jobId === '' || (w !== null && 'error' in w)}>Add job</button>
        </form>
      )}
    </>
  );
}

function JobRow({ ctx, person, job, busy, act, onConflict }: {
  ctx: Ctx; person: Employee; job: JobAssignment; busy: boolean;
  act: (f: () => Promise<void>) => Promise<void>; onConflict: (text: string) => void;
}) {
  const [editing, setEditing] = useState(false);
  const [wage, setWage] = useState(job.wageCents === undefined ? '' : centsText(job.wageCents));
  const shown = wageText(job);
  const editable = shown !== null && canEditWage(ctx.me.grants, ctx.groups, job.locationId);
  const w = wageField(wage);
  const path = `/admin/employees/${enc(person.id)}/jobs/${enc(job.id)}`;
  const save = () => act(async () => {
    if ('error' in w) return;
    const r = await saveVersioned(ctx.api, path, job.version, { wageCents: w.cents }, 'job');
    if (r.kind === 'conflict') onConflict(r.message);
    setEditing(false);
  });
  const end = () => {
    if (!window.confirm(`End ${job.jobName} at ${storeName(ctx, job.locationId)} for ${person.displayName}?`)) return;
    void act(async () => { await ctx.api.request('POST', `${path}/end`); });
  };
  return (
    <tr>
      <td>{job.jobName}{job.wageNeedsReview && <span class="notice"> Check wage</span>}</td>
      <td>{storeName(ctx, job.locationId)}</td>
      <td class="num">
        {editing
          ? <form class="row" onSubmit={(e) => { e.preventDefault(); void save(); }}>
              <input aria-label="Wage" inputMode="decimal" value={wage} aria-invalid={'error' in w} onInput={(e) => setWage(e.currentTarget.value)} />
              <button type="submit" disabled={busy || 'error' in w}>Save</button>
            </form>
          : (shown ?? '—')}
      </td>
      <td>
        {editable && !editing && <button type="button" class="link" onClick={() => { setWage(job.wageCents === undefined ? '' : centsText(job.wageCents)); setEditing(true); }}>Change wage</button>}
        <button type="button" class="link" disabled={busy} onClick={end}>End</button>
      </td>
    </tr>
  );
}
