import { useEffect, useRef, useState } from 'preact/hooks';
import { message, storeName, type Ctx } from './common';
import { ENTITY_KINDS, actionText, actorText, auditPath, changes, type AuditFilters, type AuditPage as Page } from './audit';
import { storesWith } from './nav';

type Settings = { timezone: string };

function when(iso: string, zone: string): string {
  return new Intl.DateTimeFormat('en-US', { timeZone: zone, dateStyle: 'medium', timeStyle: 'short' }).format(new Date(iso));
}

export function AuditPage({ ctx }: { ctx: Ctx }) {
  const stores = storesWith('AUDIT_READ', ctx.me.grants, ctx.stores, ctx.groups);
  // The business's zone when the caller may read it; otherwise the first store's, which is the same for most businesses.
  const [zone, setZone] = useState(stores[0]?.timezone ?? ctx.stores[0]?.timezone ?? 'UTC');
  const [filters, setFilters] = useState<AuditFilters>({});
  const [applied, setApplied] = useState<AuditFilters>({});
  const [page, setPage] = useState<Page | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    ctx.api.request<Settings>('GET', '/admin/time-settings').then((s) => setZone(s.timezone), () => {});
  }, []);

  // Bumped on every new search, so a Load more reply for an older search is dropped.
  const search = useRef(0);

  useEffect(() => {
    let live = true;
    search.current += 1;
    setPage(null);
    setError(null);
    ctx.api.request<Page>('GET', auditPath(applied, zone, null)).then((p) => live && setPage(p), (e: unknown) => live && setError(message(e)));
    return () => { live = false; };
  }, [applied, zone]);

  const more = async () => {
    if (page === null || page.next === null) return;
    const mine = search.current;
    setBusy(true);
    try {
      const p = await ctx.api.request<Page>('GET', auditPath(applied, zone, page.next));
      if (mine !== search.current) return;
      setPage({ events: [...page.events, ...p.events], next: p.next });
    } catch (e) {
      if (mine === search.current) setError(message(e));
    } finally {
      setBusy(false);
    }
  };

  return (
    <>
      <h1>Audit log</h1>
      <form onSubmit={(e) => { e.preventDefault(); setApplied({ ...filters }); }}>
        <label>From<input type="date" value={filters.fromDate ?? ''} onInput={(e) => setFilters({ ...filters, fromDate: e.currentTarget.value })} /></label>
        <label>To<input type="date" value={filters.toDate ?? ''} onInput={(e) => setFilters({ ...filters, toDate: e.currentTarget.value })} /></label>
        <label>Store
          <select value={filters.locationId ?? ''} onChange={(e) => setFilters({ ...filters, locationId: e.currentTarget.value })}>
            <option value="">All I can see</option>
            {stores.map((s) => <option key={s.id} value={s.id}>{s.name}</option>)}
          </select>
        </label>
        <label>What
          <select value={filters.entityKind ?? ''} onChange={(e) => setFilters({ ...filters, entityKind: e.currentTarget.value })}>
            <option value="">Everything</option>
            {ENTITY_KINDS.map((k) => <option key={k.key} value={k.key}>{k.label}</option>)}
          </select>
        </label>
        <button type="submit">Show</button>
      </form>
      <p class="muted">Times in {zone}.</p>
      {error && <p class="error" role="alert">{error}</p>}
      {page === null && !error ? <p class="muted">Loading…</p> : page !== null && (
        <>
          {page.events.length === 0 && <p class="muted">Nothing found.</p>}
          {page.events.map((e) => {
            const diff = changes(e.before, e.after);
            return (
              <details key={e.id}>
                <summary>
                  {when(e.at, zone)} · {actorText(e)} · {actionText(e.action)}{e.locationId ? ` · ${storeName(ctx, e.locationId)}` : ''}
                </summary>
                {diff.length === 0 ? <p class="muted">No details recorded.</p> : (
                  <table>
                    <thead><tr><th>Field</th><th>Before</th><th>After</th></tr></thead>
                    <tbody>
                      {diff.map((c) => <tr key={c.field}><td>{c.field}</td><td>{c.before}</td><td>{c.after}</td></tr>)}
                    </tbody>
                  </table>
                )}
              </details>
            );
          })}
          {page.next !== null && <button type="button" disabled={busy} onClick={() => void more()}>Load more</button>}
        </>
      )}
    </>
  );
}
