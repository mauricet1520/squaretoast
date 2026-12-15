import { useEffect, useState } from 'preact/hooks';
import { Back, Note, message, storeName, type Ctx, type NoteValue } from './common';
import {
  DAYS,
  canEditDiscount,
  createBody,
  crossesMidnight,
  discountError,
  discountPatch,
  emptyForm,
  formOf,
  saveDiscount,
  scheduleText,
  valueText,
  type Discount,
  type DiscountForm,
  type Kind,
  type ScopeKind,
} from './discounts';
import { storesWith } from './nav';

type ItemRef = { id: string; name: string; archived: boolean };
type Owner = { kind: ScopeKind; id: string; label: string };

const enc = encodeURIComponent;

export function DiscountsPage({ ctx, id }: { ctx: Ctx; id: string | undefined }) {
  return id === undefined ? <DiscountList ctx={ctx} /> : <DiscountEditor ctx={ctx} id={id} />;
}

/** Where the caller may own a new rule: the business, a group or a store where they hold MENU_EDIT. */
function owners(ctx: Ctx): Owner[] {
  const edit = ctx.me.grants.filter((g) => g.permissions.includes('MENU_EDIT'));
  const merchant = edit.some((g) => g.scopeKind === 'MERCHANT');
  const out: Owner[] = [];
  if (merchant) out.push({ kind: 'MERCHANT', id: ctx.me.merchantId, label: 'Whole business' });
  for (const gr of ctx.groups) {
    if (merchant || edit.some((g) => g.scopeKind === 'GROUP' && g.scopeId === gr.id)) {
      out.push({ kind: 'GROUP', id: gr.id, label: `Group: ${gr.name ?? 'unnamed'}` });
    }
  }
  for (const s of storesWith('MENU_EDIT', ctx.me.grants, ctx.stores, ctx.groups)) {
    out.push({ kind: 'LOCATION', id: s.id, label: `Store: ${s.name}` });
  }
  return out;
}

function ownerLabel(ctx: Ctx, d: Discount): string {
  if (d.ownerScopeKind === 'MERCHANT') return 'Whole business';
  if (d.ownerScopeKind === 'GROUP') return `Group: ${ctx.groups.find((g) => g.id === d.ownerScopeId)?.name ?? 'another group'}`;
  return `Store: ${storeName(ctx, d.ownerScopeId)}`;
}

const KIND_LABEL: Record<Kind, string> = { PCT: 'Percent off', AMOUNT: 'Amount off', OPEN_PCT: 'Cashier enters a percent', OPEN_AMOUNT: 'Cashier enters an amount' };

function Fields({ form, set, items, created }: { form: DiscountForm; set: (f: DiscountForm) => void; items: ItemRef[]; created: boolean }) {
  const pct = form.kind === 'PCT' || form.kind === 'OPEN_PCT';
  const open = form.kind === 'OPEN_PCT' || form.kind === 'OPEN_AMOUNT';
  const onItems = form.comp || form.appliesTo === 'ITEM';
  const toggleDay = (d: string) => set({ ...form, days: form.days.includes(d) ? form.days.filter((x) => x !== d) : [...form.days, d] });
  const toggleItem = (i: string) => set({ ...form, itemIds: form.itemIds.includes(i) ? form.itemIds.filter((x) => x !== i) : [...form.itemIds, i] });
  return (
    <>
      <label>Name<input required maxLength={80} value={form.name} onInput={(e) => set({ ...form, name: e.currentTarget.value })} /></label>
      <label class="check">
        <input type="checkbox" checked={form.comp} disabled={created} onChange={(e) => set({ ...form, comp: e.currentTarget.checked })} />
        Comp (free item, always needs a manager)
      </label>
      {!form.comp && (
        <>
          <label>Kind
            <select value={form.kind} disabled={created} onChange={(e) => set({ ...form, kind: e.currentTarget.value as Kind })}>
              {(Object.keys(KIND_LABEL) as Kind[]).map((k) => <option key={k} value={k}>{KIND_LABEL[k]}</option>)}
            </select>
          </label>
          <label>{open ? 'Most the cashier may enter' : 'Value'} ({pct ? '%' : form.currency})
            <input inputMode="decimal" value={form.value} onInput={(e) => set({ ...form, value: e.currentTarget.value })} />
          </label>
          <label>Applies to
            <select value={form.appliesTo} disabled={created} onChange={(e) => set({ ...form, appliesTo: e.currentTarget.value as 'CHECK' | 'ITEM' })}>
              <option value="CHECK">The whole check</option>
              <option value="ITEM">Chosen items</option>
            </select>
          </label>
          <label class="check">
            <input type="checkbox" checked={form.needsApproval} onChange={(e) => set({ ...form, needsApproval: e.currentTarget.checked })} />
            Needs a manager to approve
          </label>
        </>
      )}
      {onItems && (
        <fieldset>
          <legend>Items</legend>
          {items.filter((i) => !i.archived || form.itemIds.includes(i.id)).map((i) => (
            <label key={i.id} class="check"><input type="checkbox" checked={form.itemIds.includes(i.id)} onChange={() => toggleItem(i.id)} />{i.name}</label>
          ))}
        </fieldset>
      )}
      <fieldset>
        <legend>When (store time; leave empty for any time)</legend>
        {DAYS.map((d) => (
          <label key={d} class="check"><input type="checkbox" checked={form.days.includes(d)} onChange={() => toggleDay(d)} />{d.slice(0, 1) + d.slice(1).toLowerCase()}</label>
        ))}
        <label>Starts<input type="time" value={form.start} onInput={(e) => set({ ...form, start: e.currentTarget.value })} /></label>
        <label>Ends<input type="time" value={form.end} onInput={(e) => set({ ...form, end: e.currentTarget.value })} /></label>
        {form.start !== '' && form.end !== '' && crossesMidnight(form.start, form.end) && <p class="muted">Ends the next day.</p>}
      </fieldset>
    </>
  );
}

function useItems(ctx: Ctx): ItemRef[] {
  const [items, setItems] = useState<ItemRef[]>([]);
  useEffect(() => {
    ctx.api.request<ItemRef[]>('GET', '/admin/catalog/items').then(setItems, () => setItems([]));
  }, []);
  return items;
}

function DiscountList({ ctx }: { ctx: Ctx }) {
  const [rules, setRules] = useState<Discount[] | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [search, setSearch] = useState('');
  const [form, setForm] = useState<DiscountForm>(emptyForm());
  const places = owners(ctx);
  const [owner, setOwner] = useState(0);
  const [busy, setBusy] = useState(false);
  const items = useItems(ctx);
  useEffect(() => {
    ctx.api.request<Discount[]>('GET', '/admin/discounts').then(setRules, (e: unknown) => setError(message(e)));
  }, []);
  const place = places[owner];
  const store = place?.kind === 'LOCATION' ? ctx.stores.find((s) => s.id === place.id) : undefined;
  const withCurrency = { ...form, currency: store?.currency ?? ctx.stores[0]?.currency ?? 'USD' };
  const built = place === undefined ? { error: 'Pick where this discount applies' } : createBody(withCurrency, place.kind, place.id);
  const add = async () => {
    if ('error' in built) return;
    setBusy(true);
    setError(null);
    try {
      const r = await ctx.api.request<{ id: string }>('POST', '/admin/discounts', built.body);
      ctx.go(`/admin/discounts/${r.id}`);
    } catch (e) {
      setError(discountError(e));
    } finally {
      setBusy(false);
    }
  };
  const go = (id: string) => (e: Event) => { e.preventDefault(); ctx.go(`/admin/discounts/${id}`); };
  const q = search.trim().toLowerCase();
  const shown = (rules ?? []).filter((r) => q === '' || r.name.toLowerCase().includes(q));
  return (
    <>
      <h1>Discounts</h1>
      {error && <p class="error" role="alert">{error}</p>}
      <label>Search<input value={search} onInput={(e) => setSearch(e.currentTarget.value)} /></label>
      {rules === null && !error ? <p class="muted">Loading…</p> : (
        <table>
          <thead><tr><th>Name</th><th>Value</th><th>When</th><th>Where</th><th>Approval</th></tr></thead>
          <tbody>
            {shown.map((r) => (
              <tr key={r.id}>
                <td><a href={`/admin/discounts/${r.id}`} onClick={go(r.id)}>{r.name}</a></td>
                <td>{valueText(r)}</td>
                <td>{scheduleText(r.schedule)}</td>
                <td>{ownerLabel(ctx, r)}</td>
                <td>{r.needsApproval ? 'Manager' : 'No'}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {places.length > 0 && (
        <>
          <h2>Add a discount</h2>
          <form onSubmit={(e) => { e.preventDefault(); void add(); }}>
            <fieldset disabled={busy}>
              <label>Where it applies
                <select value={owner} onChange={(e) => setOwner(Number(e.currentTarget.value))}>
                  {places.map((p, i) => <option key={`${p.kind}:${p.id}`} value={i}>{p.label}</option>)}
                </select>
              </label>
              <Fields form={form} set={setForm} items={items} created={false} />
              {'error' in built && form.name !== '' && <p class="error">{built.error}</p>}
              <button type="submit" class="primary" disabled={'error' in built}>Add discount</button>
            </fieldset>
          </form>
        </>
      )}
    </>
  );
}

function DiscountEditor({ ctx, id }: { ctx: Ctx; id: string }) {
  const [rule, setRule] = useState<Discount | null>(null);
  const [form, setForm] = useState<DiscountForm | null>(null);
  const [note, setNote] = useState<NoteValue>(null);
  const [busy, setBusy] = useState(false);
  const items = useItems(ctx);
  const load = () => {
    let live = true;
    setNote(null);
    ctx.api.request<Discount>('GET', `/admin/discounts/${enc(id)}`).then((d) => {
      if (!live) return;
      setRule(d);
      setForm(formOf(d));
    }, (e: unknown) => live && setNote({ kind: 'error', text: discountError(e) }));
    return () => { live = false; };
  };
  useEffect(load, [id]);
  if (rule === null || form === null) {
    return note ? <p class="error" role="alert">{note.text}</p> : <p class="muted">Loading…</p>;
  }
  const editable = canEditDiscount(ctx.me.grants, ctx.groups, rule);
  const built = discountPatch(rule, form);
  const act = async (f: () => Promise<void>) => {
    setBusy(true);
    setNote(null);
    try {
      await f();
    } catch (e) {
      setNote({ kind: 'error', text: discountError(e) });
    } finally {
      setBusy(false);
    }
  };
  const save = () => act(async () => {
    if ('error' in built) return;
    const r = await saveDiscount(ctx.api, rule, built.patch);
    if (r.kind === 'conflict') {
      setNote({ kind: 'conflict', text: r.message });
    } else {
      setRule(r.item);
      setForm(formOf(r.item));
      setNote({ kind: 'ok', text: 'Saved. The POS uses it from now on.' });
    }
  });
  const archive = () => {
    if (!window.confirm(`Archive the ${rule.name} discount? The POS stops offering it. Past checks keep it.`)) return;
    void act(async () => {
      await ctx.api.request('POST', `/admin/discounts/${enc(id)}/archive`);
      ctx.go('/admin/discounts');
    });
  };
  return (
    <>
      <Back ctx={ctx} to="/admin/discounts" label="Discounts" />
      <h1>{rule.name}</h1>
      <p class="muted">{ownerLabel(ctx, rule)} · {valueText(rule)}</p>
      <form onSubmit={(e) => { e.preventDefault(); void save(); }}>
        <fieldset disabled={!editable || busy}>
          <Fields form={form} set={setForm} items={items} created={true} />
          {'error' in built && built.error !== 'Change something first' && <p class="error">{built.error}</p>}
          {editable && <button type="submit" class="primary" disabled={'error' in built}>Save</button>}
        </fieldset>
      </form>
      <Note note={note} onReload={() => void load()} />
      {editable && <button type="button" class="danger" disabled={busy} onClick={archive}>Archive</button>}
    </>
  );
}
