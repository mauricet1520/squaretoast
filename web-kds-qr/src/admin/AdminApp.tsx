import { useEffect, useState } from 'preact/hooks';
import { ApiError, store } from '../shared/api';
import { formatCents } from '../shared/money';
import { priceField, saveItem } from './catalog';
import { route, storesWith, visibleSections, type Grant, type SectionKey } from './nav';
import { publishRows, salesRollupRows, salesRow, type PublishRow, type Run, type SalesReport } from './reports';
import { AdminApi, RateLimited, retryMessage } from './session';

type Me = { email: string; displayName: string; pending: boolean; grants: Grant[] };
type Store = { id: string; name: string; currency: string; timezone: string };
type Group = { id: string; locationIds: string[] };
type Ctx = { api: AdminApi; me: Me; stores: Store[]; groups: Group[]; go: (path: string) => void };

const api = new AdminApi((url, init) => window.fetch(url, init), store('session'));

function message(e: unknown): string {
  if (e instanceof RateLimited) {
    return retryMessage(e);
  }
  if (e instanceof ApiError) {
    if (e.status === 401) return 'That did not work. Check what you typed and try again.';
    if (e.status === 403) return 'You do not have permission to do that.';
    if (e.status === 404) return 'Not found. It may have been removed.';
    return `Something went wrong (${e.status}). Try again.`;
  }
  return 'Could not reach the server. Check your connection and try again.';
}

export function AdminApp() {
  const [path, setPath] = useState(window.location.pathname);
  const [state, setState] = useState(api.state);
  const [ctx, setCtx] = useState<Omit<Ctx, 'go'> | null>(null);
  const [error, setError] = useState<string | null>(null);
  // Remounts the sign-in form from the first step whenever a session (or a half-done sign-in) is lost.
  const [signInKey, setSignInKey] = useState(0);

  const go = (to: string) => {
    window.history.pushState(null, '', to);
    setPath(to);
  };

  useEffect(() => {
    const onPop = () => setPath(window.location.pathname);
    window.addEventListener('popstate', onPop);
    api.onSignedOut = () => {
      setCtx(null);
      setError(null);
      setState('signedOut');
      setSignInKey((k) => k + 1);
    };
    return () => window.removeEventListener('popstate', onPop);
  }, []);

  useEffect(() => {
    if (state !== 'signedIn' || ctx !== null) return;
    void (async () => {
      try {
        const me = await api.request<Me>('GET', '/admin/session');
        if (me.pending) {
          await api.signOut();
          return;
        }
        const stores = await api.request<Store[]>('GET', '/admin/locations');
        // Only owners and group admins may list groups; others hold store-level grants, so none are needed.
        const groups = await api.request<Group[]>('GET', '/admin/location-groups').catch(() => [] as Group[]);
        setCtx({ api, me, stores, groups });
      } catch (e) {
        setError(message(e));
      }
    })();
  }, [state, ctx]);

  if (state !== 'signedIn') {
    return <SignIn key={signInKey} expired={signInKey > 0} onDone={() => setState('signedIn')} />;
  }
  if (ctx === null) {
    return <main class="narrow">{error ? <p class="error" role="alert">{error}</p> : <p class="muted">Loading…</p>}</main>;
  }
  return <Shell ctx={{ ...ctx, go }} path={path} />;
}

function SignIn({ onDone, expired }: { onDone: () => void; expired: boolean }) {
  const [step, setStep] = useState<'password' | 'mfa' | 'enroll'>(api.state === 'mfa' || api.state === 'enroll' ? api.state : 'password');
  const [email, setEmail] = useState('');
  const [password, setPassword] = useState('');
  const [code, setCode] = useState('');
  const [recovery, setRecovery] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const run = async (f: () => Promise<void>) => {
    setBusy(true);
    setError(null);
    try {
      await f();
    } catch (e) {
      setError(message(e));
    } finally {
      setBusy(false);
    }
  };

  const err = error ? <p class="error" role="alert">{error}</p> : null;

  if (step === 'password') {
    return (
      <main class="narrow">
        <h1>Back office sign in</h1>
        {expired && <p class="notice" role="status">You were signed out. Sign in again to continue.</p>}
        <form onSubmit={(e) => { e.preventDefault(); void run(async () => { setStep(await api.login(email, password)); setPassword(''); }); }}>
          <label>Email<input type="email" autocomplete="username" required value={email} onInput={(e) => setEmail(e.currentTarget.value)} /></label>
          <label>Password<input type="password" autocomplete="current-password" required value={password} onInput={(e) => setPassword(e.currentTarget.value)} /></label>
          {err}
          <button type="submit" disabled={busy}>Next</button>
        </form>
      </main>
    );
  }
  if (step === 'enroll') {
    // The server lets a password-only session do nothing but the code step, so a first sign-in code is set up
    // only through the setup link an owner sends (B1c). The pending session is ended so it cannot linger.
    return (
      <main class="narrow">
        <h1>Your account is not set up yet</h1>
        <p>Every back-office account needs a sign-in code from an authenticator app. Ask an owner to send you a setup link, then open it to finish.</p>
        <button type="button" onClick={() => void api.signOut()}>Back to sign in</button>
      </main>
    );
  }
  return (
    <main class="narrow">
      <h1>Enter your code</h1>
      <form onSubmit={(e) => { e.preventDefault(); void run(async () => { await api.verify(code.trim(), recovery); onDone(); }); }}>
        <label>{recovery ? 'Recovery code' : '6-digit code'}
          <input autocomplete="one-time-code" inputMode={recovery ? 'text' : 'numeric'} required value={code} onInput={(e) => setCode(e.currentTarget.value)} />
        </label>
        {err}
        <button type="submit" disabled={busy}>Sign in</button>
      </form>
      <button type="button" class="link" onClick={() => { setRecovery(!recovery); setCode(''); }}>
        {recovery ? 'Use the code from my app' : 'Use a recovery code'}
      </button>
    </main>
  );
}

function Shell({ ctx, path }: { ctx: Ctx; path: string }) {
  const sections = visibleSections(ctx.me.grants);
  const r = route(path);
  const active: SectionKey | null = r.kind === 'section' ? r.key : null;
  let body;
  if (r.kind === 'notFound' || (r.kind === 'section' && !sections.some((s) => s.key === r.key))) {
    body = <p>Page not found.</p>;
  } else if (r.kind === 'home') {
    body = sections.length === 0
      ? <p>Your account has no back-office access yet. Ask an owner to give you a role.</p>
      : <p>Choose a section.</p>;
  } else if (r.key === 'catalog') {
    body = r.id ? <ItemEditor ctx={ctx} id={r.id} /> : <ItemList ctx={ctx} />;
  } else if (r.key === 'publish') {
    body = <Publish ctx={ctx} />;
  } else {
    body = <Sales ctx={ctx} />;
  }
  return (
    <div class="admin">
      <nav class="admin-nav" aria-label="Back office">
        <strong>SquareToast</strong>
        {sections.map((s) => (
          <a key={s.key} href={`/admin/${s.key}`} aria-current={active === s.key ? 'page' : undefined}
             onClick={(e) => { e.preventDefault(); ctx.go(`/admin/${s.key}`); }}>{s.label}</a>
        ))}
        <span class="muted">{ctx.me.displayName}</span>
        <button type="button" class="link" onClick={() => void ctx.api.signOut()}>Sign out</button>
      </nav>
      <main class="admin-main">{body}</main>
    </div>
  );
}

type Item = { id: string; name: string; basePriceCents: number; currency: string; version: number; archived: boolean; overrides: { locationId: string; priceCents: number }[] };

function ItemList({ ctx }: { ctx: Ctx }) {
  const [items, setItems] = useState<Item[] | null>(null);
  const [q, setQ] = useState('');
  const [error, setError] = useState<string | null>(null);
  useEffect(() => {
    ctx.api.request<Item[]>('GET', '/admin/catalog/items').then(setItems, (e: unknown) => setError(message(e)));
  }, []);
  const shown = (items ?? []).filter((i) => i.name.toLowerCase().includes(q.trim().toLowerCase()));
  return (
    <>
      <h1>Menu items</h1>
      <label>Search<input type="search" value={q} onInput={(e) => setQ(e.currentTarget.value)} /></label>
      {error && <p class="error" role="alert">{error}</p>}
      {items === null && !error ? <p class="muted">Loading…</p> : (
        <table>
          <thead><tr><th>Name</th><th class="num">Base price</th></tr></thead>
          <tbody>
            {shown.map((i) => (
              <tr key={i.id}>
                <td><a href={`/admin/catalog/${i.id}`} onClick={(e) => { e.preventDefault(); ctx.go(`/admin/catalog/${i.id}`); }}>{i.name}</a></td>
                <td class="num">{formatCents(i.basePriceCents, i.currency)}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {items !== null && shown.length === 0 && <p class="empty">No items match.</p>}
    </>
  );
}

function ItemEditor({ ctx, id }: { ctx: Ctx; id: string }) {
  const [item, setItem] = useState<Item | null>(null);
  const [name, setName] = useState('');
  const [price, setPrice] = useState('');
  const [note, setNote] = useState<{ kind: 'ok' | 'error' | 'conflict'; text: string } | null>(null);
  const [busy, setBusy] = useState(false);

  const load = () => {
    setNote(null);
    ctx.api.request<Item>('GET', `/admin/catalog/items/${encodeURIComponent(id)}`).then((i) => {
      setItem(i);
      setName(i.name);
      setPrice(centsText(i.basePriceCents));
    }, (e: unknown) => setNote({ kind: 'error', text: message(e) }));
  };
  useEffect(load, [id]);

  if (item === null) {
    return note ? <p class="error" role="alert">{note.text}</p> : <p class="muted">Loading…</p>;
  }
  const parsed = priceField(price);
  const save = async () => {
    if ('error' in parsed) return;
    setBusy(true);
    try {
      const r = await saveItem<Item>(ctx.api, item, { name: name.trim(), basePriceCents: parsed.cents });
      if (r.kind === 'conflict') {
        setNote({ kind: 'conflict', text: r.message });
      } else {
        setItem(r.item);
        setNote({ kind: 'ok', text: 'Saved. Publish to send it to stores.' });
      }
    } catch (e) {
      setNote({ kind: 'error', text: message(e) });
    } finally {
      setBusy(false);
    }
  };
  return (
    <>
      <p><a href="/admin/catalog" onClick={(e) => { e.preventDefault(); ctx.go('/admin/catalog'); }}>← Menu items</a></p>
      <h1>{item.name}</h1>
      {item.archived && <p class="notice">This item is archived and cannot be changed.</p>}
      <form onSubmit={(e) => { e.preventDefault(); void save(); }}>
        <fieldset disabled={item.archived || busy}>
          <label>Name<input required maxLength={120} value={name} onInput={(e) => setName(e.currentTarget.value)} /></label>
          <label>Base price ({item.currency})<input inputMode="decimal" value={price} aria-invalid={'error' in parsed} onInput={(e) => setPrice(e.currentTarget.value)} /></label>
          {'error' in parsed && <p class="error">{parsed.error}</p>}
          <button type="submit" class="primary" disabled={'error' in parsed || name.trim() === ''}>Save</button>
        </fieldset>
      </form>
      {note && (
        <p class={note.kind === 'ok' ? 'ok' : 'error'} role={note.kind === 'ok' ? 'status' : 'alert'}>
          {note.text} {note.kind === 'conflict' && <button type="button" class="link" onClick={load}>Reload</button>}
        </p>
      )}
      {item.overrides.length > 0 && (
        <>
          <h2>Store prices</h2>
          <table>
            <tbody>
              {item.overrides.map((o) => (
                <tr key={o.locationId}>
                  <td>{ctx.stores.find((s) => s.id === o.locationId)?.name ?? 'Another store'}</td>
                  <td class="num">{formatCents(o.priceCents, item.currency)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </>
      )}
    </>
  );
}

function centsText(cents: number): string {
  return `${Math.trunc(cents / 100)}.${String(cents % 100).padStart(2, '0')}`;
}

function StorePicker({ stores, picked, onChange }: { stores: Store[]; picked: Set<string>; onChange: (s: Set<string>) => void }) {
  if (stores.length === 0) {
    return <p class="empty">You have no stores with this permission.</p>;
  }
  return (
    <fieldset class="picker">
      <legend>Stores</legend>
      {stores.map((s) => (
        <label key={s.id}>
          <input type="checkbox" checked={picked.has(s.id)} onChange={(e) => {
            const next = new Set(picked);
            if (e.currentTarget.checked) next.add(s.id); else next.delete(s.id);
            onChange(next);
          }} />
          {s.name}
        </label>
      ))}
    </fieldset>
  );
}

type Preview = { locationId: string; catalogVersion: number; added: number; changed: number; deactivated: number };

function Publish({ ctx }: { ctx: Ctx }) {
  const stores = storesWith('MENU_PUBLISH', ctx.me.grants, ctx.stores, ctx.groups);
  const [picked, setPicked] = useState<Set<string>>(new Set());
  const [previews, setPreviews] = useState<Preview[] | null>(null);
  const [rows, setRows] = useState<PublishRow[] | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const step = async (f: () => Promise<void>) => {
    setBusy(true);
    setError(null);
    try {
      await f();
    } catch (e) {
      setError(e instanceof ApiError && e.status === 412 ? 'The catalog changed since the preview. Preview again.' : message(e));
    } finally {
      setBusy(false);
    }
  };
  const ids = [...picked];
  const version = previews?.[0]?.catalogVersion;
  return (
    <>
      <h1>Publish menu</h1>
      <p>Send saved catalog changes to stores. Their POS and QR menus update right away.</p>
      <StorePicker stores={stores} picked={picked} onChange={(s) => { setPicked(s); setPreviews(null); setRows(null); }} />
      <button type="button" disabled={busy || ids.length === 0} onClick={() => void step(async () => {
        setRows(null);
        setPreviews(await Promise.all(ids.map((id) => ctx.api.request<Preview>('GET', `/admin/catalog/publish/preview?locationId=${encodeURIComponent(id)}`))));
      })}>Preview changes</button>
      {previews && (
        <>
          <table>
            <thead><tr><th>Store</th><th class="num">Added</th><th class="num">Changed</th><th class="num">Removed</th></tr></thead>
            <tbody>
              {previews.map((p) => (
                <tr key={p.locationId}>
                  <td>{ctx.stores.find((s) => s.id === p.locationId)?.name}</td>
                  <td class="num">{p.added}</td><td class="num">{p.changed}</td><td class="num">{p.deactivated}</td>
                </tr>
              ))}
            </tbody>
          </table>
          <button type="button" class="primary" disabled={busy || version === undefined} onClick={() => void step(async () => {
            const result = await ctx.api.request<{ runs: Run[] }>('POST', '/admin/catalog/publish', { locationIds: ids, catalogVersion: version });
            setRows(publishRows(ctx.stores, result));
            setPreviews(null);
          })}>Publish to {ids.length} {ids.length === 1 ? 'store' : 'stores'}</button>
        </>
      )}
      {error && <p class="error" role="alert">{error}</p>}
      {rows && (
        <table aria-label="Publish result">
          <tbody>{rows.map((r) => <tr key={r.name}><td>{r.name}</td><td>{r.status}</td><td>{r.detail}</td></tr>)}</tbody>
        </table>
      )}
    </>
  );
}

function today(timezone: string | undefined): string {
  // en-CA formats as YYYY-MM-DD.
  return new Intl.DateTimeFormat('en-CA', { timeZone: timezone ?? 'UTC', year: 'numeric', month: '2-digit', day: '2-digit' }).format(new Date());
}

function Sales({ ctx }: { ctx: Ctx }) {
  const stores = storesWith('REPORTS_SALES', ctx.me.grants, ctx.stores, ctx.groups);
  const [picked, setPicked] = useState<Set<string>>(new Set(stores.map((s) => s.id)));
  const [from, setFrom] = useState(today(stores[0]?.timezone));
  const [to, setTo] = useState(today(stores[0]?.timezone));
  const [report, setReport] = useState<SalesReport | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const run = async () => {
    setBusy(true);
    setError(null);
    try {
      const q = new URLSearchParams({ locations: [...picked].join(','), from, to });
      setReport(await ctx.api.request<SalesReport>('GET', `/admin/reports/sales?${q.toString()}`));
    } catch (e) {
      setError(e instanceof ApiError && e.status === 400 ? 'Pick at least one store and a range of 92 days or less.' : message(e));
    } finally {
      setBusy(false);
    }
  };
  return (
    <>
      <h1>Sales</h1>
      <StorePicker stores={stores} picked={picked} onChange={setPicked} />
      <div class="row">
        <label>From<input type="date" value={from} onInput={(e) => setFrom(e.currentTarget.value)} /></label>
        <label>To<input type="date" value={to} onInput={(e) => setTo(e.currentTarget.value)} /></label>
      </div>
      <button type="button" class="primary" disabled={busy || picked.size === 0} onClick={() => void run()}>Show sales</button>
      {error && <p class="error" role="alert">{error}</p>}
      {report && (
        <table>
          <thead><tr><th></th><th class="num">Net sales</th><th class="num">Tax</th><th class="num">Tips</th><th class="num">Collected</th><th class="num">Orders</th></tr></thead>
          <tbody>
            {report.stores.map((s) => {
              const r = salesRow(s.currency, s.total);
              return <tr key={s.locationId}><td>{s.name}</td><td class="num">{r.net}</td><td class="num">{r.tax}</td><td class="num">{r.tips}</td><td class="num">{r.collected}</td><td class="num">{r.orders}</td></tr>;
            })}
            {salesRollupRows(report).map((r) => (
              <tr key={r.currency} class="total"><td>All stores ({r.currency})</td><td class="num">{r.net}</td><td class="num">{r.tax}</td><td class="num">{r.tips}</td><td class="num">{r.collected}</td><td class="num">{r.orders}</td></tr>
            ))}
          </tbody>
        </table>
      )}
    </>
  );
}
