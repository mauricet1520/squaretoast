import { useEffect, useState } from 'preact/hooks';
import { formatCents } from '../shared/money';
import type { Item } from './AdminApp';
import { Note, message, type Ctx, type NoteValue } from './common';
import { storesWith } from './nav';
import { canEditLevels, clearLevelPrice, clearStorePrice, setLevelPrice, setStorePrice, type PriceResult } from './prices';

type Level = { id: string; name: string; archived: boolean };

const enc = encodeURIComponent;

function useLevels(ctx: Ctx): [Level[] | null, () => void, string | null] {
  const [levels, setLevels] = useState<Level[] | null>(null);
  const [error, setError] = useState<string | null>(null);
  const load = () => {
    ctx.api.request<Level[]>('GET', '/admin/price-levels').then(setLevels, (e: unknown) => { setLevels([]); setError(message(e)); });
  };
  useEffect(load, []);
  return [levels, load, error];
}

/** One price row: shows the current price, a field, Set and Clear. */
function PriceRow({ label, current, currency, busy, onSet, onClear }: {
  label: string; current: number | undefined; currency: string; busy: boolean;
  onSet: (text: string) => Promise<boolean>; onClear: () => void;
}) {
  const [text, setText] = useState('');
  return (
    <tr>
      <td>{label}</td>
      <td class="num">{current === undefined ? <span class="muted">Base price</span> : formatCents(current, currency)}</td>
      <td>
        <form class="row" onSubmit={(e) => { e.preventDefault(); void onSet(text).then((ok) => { if (ok) setText(''); }); }}>
          <input aria-label={`New price for ${label}`} inputMode="decimal" value={text} onInput={(e) => setText(e.currentTarget.value)} />
          <button type="submit" disabled={busy || text.trim() === ''}>Set</button>
          {current !== undefined && <button type="button" class="link" disabled={busy} onClick={onClear}>Clear</button>}
        </form>
      </td>
    </tr>
  );
}

/** Store and price-level prices inside the item editor. */
export function ItemPrices({ ctx, item, onChanged }: { ctx: Ctx; item: Item; onChanged: () => void }) {
  const stores = storesWith('PRICE_EDIT', ctx.me.grants, ctx.stores, ctx.groups);
  const [levels] = useLevels(ctx);
  const [note, setNote] = useState<NoteValue>(null);
  const [busy, setBusy] = useState(false);
  const run = async (f: () => Promise<PriceResult>): Promise<boolean> => {
    setBusy(true);
    setNote(null);
    try {
      const r = await f();
      if (r.kind === 'invalid') {
        setNote({ kind: 'error', text: r.message });
        return false;
      }
      onChanged();
      setNote({ kind: 'ok', text: 'Price saved. Publish to send it to stores.' });
      return true;
    } catch (e) {
      setNote({ kind: 'error', text: message(e) });
      return false;
    } finally {
      setBusy(false);
    }
  };
  // Stores the user cannot edit still show their price, read-only.
  const others = item.overrides.filter((o) => !stores.some((s) => s.id === o.locationId));
  const activeLevels = (levels ?? []).filter((l) => !l.archived);
  return (
    <>
      {stores.length > 0 && (
        <>
          <h2>Store prices</h2>
          <table>
            <tbody>
              {stores.map((s) => (
                <PriceRow key={s.id} label={s.name} currency={item.currency} busy={busy}
                  current={item.overrides.find((o) => o.locationId === s.id)?.priceCents}
                  onSet={(t) => run(() => setStorePrice(ctx.api, item.id, s.id, t))}
                  onClear={() => void run(() => clearStorePrice(ctx.api, item.id, s.id))} />
              ))}
            </tbody>
          </table>
        </>
      )}
      {others.length > 0 && (
        <p class="muted">{others.length} other {others.length === 1 ? 'store has' : 'stores have'} their own price.</p>
      )}
      {canEditLevels(ctx.me.grants) && activeLevels.length > 0 && (
        <>
          <h2>Price level prices</h2>
          <table>
            <tbody>
              {activeLevels.map((l) => (
                <PriceRow key={l.id} label={l.name} currency={item.currency} busy={busy}
                  current={item.levelPrices.find((p) => p.priceLevelId === l.id)?.priceCents}
                  onSet={(t) => run(() => setLevelPrice(ctx.api, item.id, l.id, t))}
                  onClear={() => void run(() => clearLevelPrice(ctx.api, item.id, l.id))} />
              ))}
            </tbody>
          </table>
        </>
      )}
      <Note note={note} />
    </>
  );
}

/** Price levels (for example "Airport" or "Happy hour") and which store uses which. */
export function PriceLevelsPage({ ctx }: { ctx: Ctx }) {
  const [levels, reload, loadError] = useLevels(ctx);
  const stores = storesWith('PRICE_EDIT', ctx.me.grants, ctx.stores, ctx.groups);
  const editable = canEditLevels(ctx.me.grants);
  const [name, setName] = useState('');
  const [picked, setPicked] = useState<Record<string, string>>({});
  const [note, setNote] = useState<NoteValue>(null);
  const [busy, setBusy] = useState(false);
  const act = async (f: () => Promise<void>, ok: string) => {
    setBusy(true);
    setNote(null);
    try {
      await f();
      reload();
      setNote({ kind: 'ok', text: ok });
    } catch (e) {
      setNote({ kind: 'error', text: message(e) });
    } finally {
      setBusy(false);
    }
  };
  const active = (levels ?? []).filter((l) => !l.archived);
  return (
    <>
      <h1>Price levels</h1>
      <p>A price level is a second price list, such as "Airport". Set its prices in each menu item, then give it to stores here.</p>
      {loadError && <p class="error" role="alert">{loadError}</p>}
      {levels === null ? <p class="muted">Loading…</p> : (
        <table>
          <tbody>
            {active.map((l) => (
              <LevelRow key={l.id} level={l} editable={editable} busy={busy}
                onRename={(n) => void act(async () => { await ctx.api.request('PATCH', `/admin/price-levels/${enc(l.id)}`, { name: n }); }, 'Renamed.')}
                onArchive={() => {
                  if (!window.confirm(`Archive ${l.name}? Stores using it go back to base prices.`)) return;
                  void act(async () => { await ctx.api.request('POST', `/admin/price-levels/${enc(l.id)}/archive`); }, 'Archived.');
                }} />
            ))}
          </tbody>
        </table>
      )}
      {levels !== null && active.length === 0 && <p class="empty">No price levels yet.</p>}
      {editable && (
        <form class="row" onSubmit={(e) => { e.preventDefault(); void act(async () => { await ctx.api.request('POST', '/admin/price-levels', { name: name.trim() }); setName(''); }, 'Added.'); }}>
          <label>New level<input required maxLength={80} value={name} onInput={(e) => setName(e.currentTarget.value)} /></label>
          <button type="submit" disabled={busy || name.trim() === ''}>Add</button>
        </form>
      )}
      {stores.length > 0 && active.length > 0 && (
        <>
          <h2>Stores</h2>
          <table>
            <tbody>
              {stores.map((s) => (
                <tr key={s.id}>
                  <td>{s.name}</td>
                  <td>
                    <select aria-label={`Price level for ${s.name}`} value={picked[s.id] ?? ''} onChange={(e) => setPicked({ ...picked, [s.id]: e.currentTarget.value })}>
                      <option value="">Choose a level…</option>
                      {active.map((l) => <option key={l.id} value={l.id}>{l.name}</option>)}
                    </select>
                    <button type="button" disabled={busy || !picked[s.id]} onClick={() => void act(async () => {
                      await ctx.api.request('PUT', `/admin/locations/${enc(s.id)}/price-level/${enc(picked[s.id] ?? '')}`);
                    }, `${s.name} now uses that level.`)}>Use</button>
                    <button type="button" class="link" disabled={busy} onClick={() => void act(async () => {
                      await ctx.api.request('DELETE', `/admin/locations/${enc(s.id)}/price-level`);
                    }, `${s.name} uses base prices.`)}>Use base prices</button>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </>
      )}
      <Note note={note} />
    </>
  );
}

function LevelRow({ level, editable, busy, onRename, onArchive }: {
  level: Level; editable: boolean; busy: boolean; onRename: (name: string) => void; onArchive: () => void;
}) {
  const [editing, setEditing] = useState(false);
  const [name, setName] = useState(level.name);
  return (
    <tr>
      <td>
        {editing
          ? <form class="row" onSubmit={(e) => { e.preventDefault(); onRename(name.trim()); setEditing(false); }}>
              <input aria-label="Level name" required maxLength={80} value={name} onInput={(e) => setName(e.currentTarget.value)} />
              <button type="submit" disabled={busy || name.trim() === ''}>Save</button>
            </form>
          : level.name}
      </td>
      <td>
        {editable && !editing && <button type="button" class="link" onClick={() => setEditing(true)}>Rename</button>}
        {editable && <button type="button" class="link" disabled={busy} onClick={onArchive}>Archive</button>}
      </td>
    </tr>
  );
}
