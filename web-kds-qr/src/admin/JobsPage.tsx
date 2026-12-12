import { useEffect, useState } from 'preact/hooks';
import { formatCents } from '../shared/money';
import { Back, Note, centsText, message, type Ctx, type NoteValue } from './common';
import { canEditJobs, jobBody, type JobForm } from './jobs';
import { saveVersioned } from './staff';

type Job = { id: string; name: string; tipped: boolean; isManager: boolean; isSupervisor: boolean; boh: boolean; defaultWageCents: number; defaultWageCurrency: string; archived: boolean; version: number };

const enc = encodeURIComponent;

export function JobsPage({ ctx, id }: { ctx: Ctx; id: string | undefined }) {
  return id === undefined ? <JobList ctx={ctx} /> : <JobEditor ctx={ctx} id={id} />;
}

function blank(currency: string): JobForm {
  return { name: '', tipped: false, isManager: false, isSupervisor: false, boh: false, wage: '', currency };
}

function JobFields({ form, set }: { form: JobForm; set: (f: JobForm) => void }) {
  const box = (key: 'tipped' | 'isManager' | 'isSupervisor' | 'boh', label: string) => (
    <label class="check"><input type="checkbox" checked={form[key]} onChange={(e) => set({ ...form, [key]: e.currentTarget.checked })} />{label}</label>
  );
  return (
    <>
      <label>Name<input required maxLength={80} value={form.name} onInput={(e) => set({ ...form, name: e.currentTarget.value })} /></label>
      <label>Default wage ({form.currency})<input inputMode="decimal" value={form.wage} onInput={(e) => set({ ...form, wage: e.currentTarget.value })} /></label>
      {box('tipped', 'Gets tips')}
      {box('isManager', 'Manager (never in a tip pool)')}
      {box('isSupervisor', 'Supervisor (never in a tip pool)')}
      {box('boh', 'Kitchen (back of house)')}
    </>
  );
}

function JobList({ ctx }: { ctx: Ctx }) {
  const [jobs, setJobs] = useState<Job[] | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [form, setForm] = useState(blank(ctx.stores[0]?.currency ?? 'USD'));
  const [busy, setBusy] = useState(false);
  const editable = canEditJobs(ctx.me.grants);
  useEffect(() => {
    ctx.api.request<Job[]>('GET', '/admin/jobs').then(setJobs, (e: unknown) => setError(message(e)));
  }, []);
  const built = jobBody(form);
  const add = async () => {
    if ('error' in built) return;
    setBusy(true);
    setError(null);
    try {
      const r = await ctx.api.request<{ id: string }>('POST', '/admin/jobs', built.body);
      ctx.go(`/admin/jobs/${r.id}`);
    } catch (e) {
      setError(message(e));
    } finally {
      setBusy(false);
    }
  };
  const go = (id: string) => (e: Event) => { e.preventDefault(); ctx.go(`/admin/jobs/${id}`); };
  return (
    <>
      <h1>Jobs</h1>
      {error && <p class="error" role="alert">{error}</p>}
      {jobs === null && !error ? <p class="muted">Loading…</p> : (
        <table>
          <thead><tr><th>Job</th><th>Tips</th><th class="num">Default wage</th></tr></thead>
          <tbody>
            {(jobs ?? []).map((j) => (
              <tr key={j.id}>
                <td>{editable ? <a href={`/admin/jobs/${j.id}`} onClick={go(j.id)}>{j.name}</a> : j.name}</td>
                <td>{j.tipped ? 'Yes' : 'No'}</td>
                <td class="num">{formatCents(j.defaultWageCents, j.defaultWageCurrency)}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {editable && (
        <>
          <h2>Add a job</h2>
          <form onSubmit={(e) => { e.preventDefault(); void add(); }}>
            <fieldset disabled={busy}>
              <JobFields form={form} set={setForm} />
              {'error' in built && form.name !== '' && <p class="error">{built.error}</p>}
              <button type="submit" class="primary" disabled={'error' in built}>Add job</button>
            </fieldset>
          </form>
        </>
      )}
    </>
  );
}

function JobEditor({ ctx, id }: { ctx: Ctx; id: string }) {
  const [job, setJob] = useState<Job | null>(null);
  const [form, setForm] = useState<JobForm | null>(null);
  const [note, setNote] = useState<NoteValue>(null);
  const [busy, setBusy] = useState(false);
  const editable = canEditJobs(ctx.me.grants);

  const load = () => {
    setNote(null);
    ctx.api.request<Job>('GET', `/admin/jobs/${enc(id)}`).then((j) => {
      setJob(j);
      setForm({ name: j.name, tipped: j.tipped, isManager: j.isManager, isSupervisor: j.isSupervisor, boh: j.boh, wage: centsText(j.defaultWageCents), currency: j.defaultWageCurrency });
    }, (e: unknown) => setNote({ kind: 'error', text: message(e) }));
  };
  useEffect(load, [id]);

  if (job === null || form === null) {
    return note ? <p class="error" role="alert">{note.text}</p> : <p class="muted">Loading…</p>;
  }
  const built = jobBody(form);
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
  const save = () => act(async () => {
    if ('error' in built) return;
    const r = await saveVersioned<Job>(ctx.api, `/admin/jobs/${enc(id)}`, job.version, built.body, 'job');
    if (r.kind === 'conflict') {
      setNote({ kind: 'conflict', text: r.message });
    } else {
      setJob(r.item);
      setNote({ kind: 'ok', text: 'Saved.' });
    }
  });
  const archive = () => {
    if (!window.confirm(`Archive the ${job.name} job? People keep their past shifts, but it cannot be given to anyone new.`)) return;
    void act(async () => {
      await ctx.api.request('POST', `/admin/jobs/${enc(id)}/archive`);
      ctx.go('/admin/jobs');
    });
  };
  return (
    <>
      <Back ctx={ctx} to="/admin/jobs" label="Jobs" />
      <h1>{job.name}</h1>
      <form onSubmit={(e) => { e.preventDefault(); void save(); }}>
        <fieldset disabled={!editable || job.archived || busy}>
          <JobFields form={form} set={setForm} />
          {'error' in built && <p class="error">{built.error}</p>}
          <button type="submit" class="primary" disabled={'error' in built}>Save</button>
        </fieldset>
      </form>
      <Note note={note} onReload={load} />
      {editable && !job.archived && <button type="button" class="danger" disabled={busy} onClick={archive}>Archive this job</button>}
    </>
  );
}
