import { useEffect, useState } from 'preact/hooks';
import { ApiError } from '../shared/api';
import { formatCents } from '../shared/money';
import { Note, message, type Ctx, type NoteValue, type Store } from './common';
import { storesWith } from './nav';
import { hoursText } from './time';
import { canManageTips, closeBody, closeError, loadRule, poolSummary, ruleBody, ruleError, rulePicks, tipDay, type Basis, type Pool, type Rule } from './tips';
import type { Roster } from './time';

const enc = encodeURIComponent;

type Tab = 'day' | 'rule' | 'history';

export function TipsPage({ ctx }: { ctx: Ctx }) {
  const ids = new Set([...storesWith('TIPS_MANAGE', ctx.me.grants, ctx.stores, ctx.groups), ...storesWith('REPORTS_LABOR', ctx.me.grants, ctx.stores, ctx.groups)].map((s) => s.id));
  const stores = ctx.stores.filter((s) => ids.has(s.id));
  const [storeId, setStoreId] = useState(stores[0]?.id ?? '');
  const [tab, setTab] = useState<Tab>('day');
  const store = stores.find((s) => s.id === storeId);
  if (store === undefined) return <><h1>Tips</h1><p>You cannot see tips at any store.</p></>;
  const manage = canManageTips(ctx.me.grants, ctx.groups, store.id);
  const tabs: [Tab, string][] = [['day', 'Close a day'], ['rule', 'Pool rule'], ['history', 'History']];
  return (
    <>
      <h1>Tips</h1>
      <div class="row">
        <label>Store
          <select value={storeId} onChange={(e) => setStoreId(e.currentTarget.value)}>
            {stores.map((s) => <option key={s.id} value={s.id}>{s.name}</option>)}
          </select>
        </label>
      </div>
      <div class="tabs" role="tablist">
        {tabs.map(([t, label]) => (
          <button key={t} type="button" role="tab" aria-selected={tab === t} class={tab === t ? 'primary' : ''} onClick={() => setTab(t)}>{label}</button>
        ))}
      </div>
      <p class="muted">Tip days run midnight to midnight in the store's time ({store.timezone}).</p>
      {tab === 'day' && <Day key={store.id} ctx={ctx} store={store} manage={manage} />}
      {tab === 'rule' && <RuleEditor key={store.id} ctx={ctx} store={store} manage={manage} />}
      {tab === 'history' && <History key={store.id} ctx={ctx} store={store} />}
    </>
  );
}

function PoolTable({ pool }: { pool: Pool }) {
  return (
    <>
      {pool.members.length === 0 ? <p class="empty">Nobody in the pool worked this day.</p> : (
        <table>
          <thead><tr><th>Person</th><th class="num">Hours</th><th class="num">Weight</th><th class="num">Share</th></tr></thead>
          <tbody>
            {pool.members.map((m) => (
              <tr key={m.employeeId}><td>{m.displayName}</td><td class="num">{hoursText(m.seconds)}</td><td class="num">{m.weight}</td><td class="num">{formatCents(m.shareCents, pool.currency)}</td></tr>
            ))}
          </tbody>
        </table>
      )}
      {pool.skipped.length > 0 && (
        <>
          <h3>Left out</h3>
          <ul>{pool.skipped.map((s) => <li key={s.employeeId}>{s.displayName}: {s.reason}</li>)}</ul>
        </>
      )}
      {pool.warnings.length > 0 && <ul class="notice">{pool.warnings.map((w) => <li key={w}>{w}</li>)}</ul>}
    </>
  );
}

function Day({ ctx, store, manage }: { ctx: Ctx; store: Store; manage: boolean }) {
  const [date, setDate] = useState(tipDay(new Date(), store.timezone).yesterday);
  const [pool, setPool] = useState<Pool | null>(null);
  const [note, setNote] = useState<NoteValue>(null);
  const [busy, setBusy] = useState(false);
  const [asked, setAsked] = useState(0);
  const preview = () => setAsked((n) => n + 1);
  useEffect(() => {
    let live = true;
    setBusy(true);
    setNote(null);
    setPool(null);
    ctx.api.request<Pool>('GET', `/admin/tip-pools/preview?location=${enc(store.id)}&date=${enc(date)}`).then(
      (p) => { if (live) setPool(p); },
      (e: unknown) => {
        if (live) setNote({ kind: 'error', text: e instanceof ApiError && e.status === 409 ? 'Set a pool rule for this store first, or save it again if the store changed.' : message(e) });
      },
    ).finally(() => { if (live) setBusy(false); });
    return () => { live = false; };
  }, [date, asked]);
  const close = async () => {
    if (pool === null) return;
    const s = poolSummary(pool);
    if (!window.confirm(`Close ${pool.date}: share ${s.total} among ${s.people} ${s.people === 1 ? 'person' : 'people'}? Closed shares cannot be changed.`)) return;
    setBusy(true);
    setNote(null);
    try {
      const done = await ctx.api.request<Pool>('POST', '/admin/tip-pools/close', closeBody(pool));
      setPool(done);
      setNote({ kind: 'ok', text: `Closed ${done.date}${done.seq !== null && done.seq > 1 ? ` (adjustment ${done.seq - 1})` : ''}.` });
    } catch (e) {
      setNote({ kind: 'error', text: closeError(e) ?? message(e) });
    } finally {
      setBusy(false);
    }
  };
  const s = pool === null ? null : poolSummary(pool);
  return (
    <>
      <div class="row">
        <label>Day<input type="date" value={date} onInput={(e) => setDate(e.currentTarget.value)} /></label>
        <button type="button" disabled={busy} onClick={preview}>Preview again</button>
      </div>
      <Note note={note} />
      {pool !== null && s !== null && (
        <>
          <p>
            {pool.poolId !== null ? 'Closed. ' : ''}Tips: <strong>{s.total}</strong>{pool.refundedCents > 0 && <> (refunded since close: {formatCents(pool.refundedCents, pool.currency)})</>}. Split by {pool.basis === 'POINTS' ? 'hours times points' : 'hours'}.
          </p>
          {!s.balanced && <p class="error" role="alert">Shares do not add up to the tips. Do not close; report this.</p>}
          <PoolTable pool={pool} />
          {manage && pool.poolId === null && (
            <button type="button" class="primary" disabled={busy || !s.balanced || (pool.tipsCents === 0 && pool.refundedCents === 0)} onClick={() => void close()}>Close this day</button>
          )}
        </>
      )}
    </>
  );
}

function RuleEditor({ ctx, store, manage }: { ctx: Ctx; store: Store; manage: boolean }) {
  const [rule, setRule] = useState<Rule | null | undefined>(undefined);
  const [roster, setRoster] = useState<Roster | null>(null);
  const [basis, setBasis] = useState<Basis>('HOURS');
  const [picks, setPicks] = useState<Record<string, string>>({});
  const [note, setNote] = useState<NoteValue>(null);
  const [busy, setBusy] = useState(false);
  const use = (r: Rule | null, shown: Roster) => {
    setRule(r);
    setBasis(r?.basis ?? 'HOURS');
    setPicks(rulePicks(r, shown.jobs));
  };
  useEffect(() => {
    const shown = ctx.api.request<Roster>('GET', `/admin/stores/${enc(store.id)}/roster`).catch((): Roster => ({ people: [], jobs: [] }));
    Promise.all([loadRule(ctx.api, store.id), shown]).then(([r, s]) => { setRoster(s); use(r, s); }, (e: unknown) => setNote({ kind: 'error', text: message(e) }));
  }, []);
  const built = ruleBody(basis, Object.entries(picks).map(([jobId, points]) => ({ jobId, points })));
  const save = async () => {
    if ('error' in built) return;
    setBusy(true);
    setNote(null);
    try {
      use(await ctx.api.request<Rule>('PUT', `/admin/tip-policy?location=${enc(store.id)}`, built.body), roster ?? { people: [], jobs: [] });
      setNote({ kind: 'ok', text: 'Rule saved. It applies to days not closed yet.' });
    } catch (e) {
      setNote({ kind: 'error', text: ruleError(e) ?? message(e) });
    } finally {
      setBusy(false);
    }
  };
  if (rule === undefined || roster === null) return note ? <Note note={note} /> : <p class="muted">Loading…</p>;
  const names = new Map(roster.jobs.map((j) => [j.jobId, j.name]));
  if (!manage) {
    return rule === null ? <p class="empty">No rule yet.</p> : (
      <>
        <p>Split by {rule.basis === 'POINTS' ? 'hours times points' : 'hours'}.</p>
        <ul>{rule.jobs.map((j) => <li key={j.jobId}>{names.get(j.jobId) ?? j.name}{rule.basis === 'POINTS' ? ` (${j.points} points)` : ''}</li>)}</ul>
      </>
    );
  }
  return (
    <form onSubmit={(e) => { e.preventDefault(); void save(); }}>
      {rule === null && <p class="empty">No rule yet. Pick who shares tips.</p>}
      <fieldset>
        <legend>Split by</legend>
        <label class="check"><input type="radio" name="basis" checked={basis === 'HOURS'} onChange={() => setBasis('HOURS')} />Hours worked</label>
        <label class="check"><input type="radio" name="basis" checked={basis === 'POINTS'} onChange={() => setBasis('POINTS')} />Hours times job points</label>
      </fieldset>
      <fieldset>
        <legend>Jobs that share tips</legend>
        {roster.jobs.map((j) => {
          const barred = j.manager || j.supervisor;
          const on = j.jobId in picks;
          return (
            <div class="row" key={j.jobId}>
              <label class="check">
                <input type="checkbox" disabled={barred} checked={on}
                       onChange={(e) => {
                         const next = { ...picks };
                         if (e.currentTarget.checked) next[j.jobId] = '1'; else delete next[j.jobId];
                         setPicks(next);
                       }} />
                {j.name}{barred ? ' (manager or supervisor: never in a pool)' : j.boh ? ' (kitchen)' : !j.tipped ? ' (not a tipped job)' : ''}
              </label>
              {basis === 'POINTS' && on && (
                <label>Points<input inputMode="numeric" value={picks[j.jobId]} onInput={(e) => setPicks({ ...picks, [j.jobId]: e.currentTarget.value })} /></label>
              )}
            </div>
          );
        })}
      </fieldset>
      {'error' in built && Object.keys(picks).length > 0 && <p class="error">{built.error}</p>}
      <Note note={note} />
      <button type="submit" class="primary" disabled={busy || 'error' in built}>Save rule</button>
    </form>
  );
}

function History({ ctx, store }: { ctx: Ctx; store: Store }) {
  const day = tipDay(new Date(), store.timezone);
  const [from, setFrom] = useState(day.today.slice(0, 8) + '01');
  const [to, setTo] = useState(day.today);
  const [pools, setPools] = useState<Pool[] | null>(null);
  const [error, setError] = useState<string | null>(null);
  useEffect(() => {
    let live = true;
    setPools(null);
    setError(null);
    ctx.api.request<Pool[]>('GET', `/admin/tip-pools?location=${enc(store.id)}&from=${enc(from)}&to=${enc(to)}`)
      .then((p) => { if (live) setPools(p); }, (e: unknown) => { if (live) setError(message(e)); });
    return () => { live = false; };
  }, [from, to]);
  return (
    <>
      <div class="row">
        <label>From<input type="date" value={from} onInput={(e) => setFrom(e.currentTarget.value)} /></label>
        <label>To<input type="date" value={to} onInput={(e) => setTo(e.currentTarget.value)} /></label>
      </div>
      {error && <p class="error" role="alert">{error}</p>}
      {pools === null ? (!error && <p class="muted">Loading…</p>) : pools.length === 0 ? <p class="empty">No closed days in this range.</p> : pools.map((p) => (
        <details key={p.poolId ?? `${p.date}-${p.seq}`}>
          <summary>{p.date}{p.seq !== null && p.seq > 1 ? ` (adjustment ${p.seq - 1})` : ''}: {formatCents(p.tipsCents, p.currency)} among {p.members.length}</summary>
          <PoolTable pool={p} />
        </details>
      ))}
    </>
  );
}
