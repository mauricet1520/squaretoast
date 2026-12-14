// Discount rules (B12 API): percents typed as text and sent as parts per million, amounts as integer cents. Kind,
// applies-to, comp and currency are fixed once created, as the server requires. Showing and hiding only: the server
// checks every call again.

import { ApiError } from '../shared/api';
import { formatCents, parseCents } from '../shared/money';
import { message } from './common';
import { storesWith, type Grant } from './nav';
import { saveVersioned, type SaveResult } from './staff';

type Requester = { request(method: string, path: string, body?: unknown, ifMatch?: string): Promise<unknown> };

export const FULL_PPM = 1_000_000;
export const DAYS = ['MONDAY', 'TUESDAY', 'WEDNESDAY', 'THURSDAY', 'FRIDAY', 'SATURDAY', 'SUNDAY'] as const;

export type Kind = 'PCT' | 'AMOUNT' | 'OPEN_PCT' | 'OPEN_AMOUNT';
export type ScopeKind = 'MERCHANT' | 'GROUP' | 'LOCATION';
export type Schedule = { days: string[]; start: string; end: string };

export type Discount = {
  id: string;
  name: string;
  kind: Kind;
  pctPpm: number | null;
  amountCents: number | null;
  maxPctPpm: number | null;
  maxAmountCents: number | null;
  currency: string | null;
  appliesTo: 'CHECK' | 'ITEM';
  comp: boolean;
  needsApproval: boolean;
  itemIds: string[];
  schedule: Schedule | null;
  ownerScopeKind: ScopeKind;
  ownerScopeId: string;
  version: number;
  archived: boolean;
};

export type DiscountForm = {
  name: string;
  kind: Kind;
  value: string;
  currency: string;
  appliesTo: 'CHECK' | 'ITEM';
  comp: boolean;
  needsApproval: boolean;
  itemIds: string[];
  days: string[];
  start: string;
  end: string;
};

export function emptyForm(): DiscountForm {
  return { name: '', kind: 'PCT', value: '', currency: 'USD', appliesTo: 'CHECK', comp: false, needsApproval: false, itemIds: [], days: [], start: '', end: '' };
}

const PCT_ERROR = 'Enter a percent from 0.0001 to 100';
const AMOUNT_ERROR = 'Enter an amount like 5.00';
const SCHEDULE_ERROR = 'A schedule needs days, a start and an end that differ';

/** "12.5" percent to 125000 ppm, parsed as text so no float ever reaches the server. */
export function pctField(text: string): { ppm: number } | { error: string } {
  const m = /^(\d{1,3})(?:\.(\d{1,4}))?$/.exec(text.trim());
  if (m === null) return { error: PCT_ERROR };
  const ppm = Number(m[1]) * 10_000 + Number((m[2] ?? '').padEnd(4, '0'));
  return ppm < 1 || ppm > FULL_PPM ? { error: PCT_ERROR } : { ppm };
}

export function pctText(ppm: number): string {
  const whole = Math.trunc(ppm / 10_000);
  const frac = String(ppm % 10_000).padStart(4, '0').replace(/0+$/, '');
  return frac === '' ? String(whole) : `${whole}.${frac}`;
}

function amountField(text: string): { cents: number } | { error: string } {
  const cents = parseCents(text);
  return cents === null || cents <= 0 ? { error: AMOUNT_ERROR } : { cents };
}

/** The value field's meaning for a kind: the fixed value, or the most a cashier may enter for an open kind. */
function valueBody(kind: Kind, text: string, currency: string): Record<string, unknown> | { error: string } {
  if (kind === 'PCT' || kind === 'OPEN_PCT') {
    const p = pctField(text);
    if ('error' in p) return p;
    return kind === 'PCT' ? { pctPpm: p.ppm } : { maxPctPpm: p.ppm };
  }
  const a = amountField(text);
  if ('error' in a) return a;
  return kind === 'AMOUNT' ? { amountCents: a.cents, currency } : { maxAmountCents: a.cents, currency };
}

const TIME = /^([01]\d|2[0-3]):[0-5]\d$/;

function scheduleOf(f: DiscountForm): { schedule: Schedule | null } | { error: string } {
  if (f.days.length === 0 && f.start === '' && f.end === '') return { schedule: null };
  if (f.days.length === 0 || !TIME.test(f.start) || !TIME.test(f.end) || f.start === f.end) return { error: SCHEDULE_ERROR };
  const days = DAYS.filter((d) => f.days.includes(d));
  return { schedule: { days, start: f.start, end: f.end } };
}

/** An end before the start runs past midnight into the next day, in the store's time zone. */
export function crossesMidnight(start: string, end: string): boolean {
  return end < start;
}

export function createBody(f: DiscountForm, scopeKind: ScopeKind, scopeId: string): { body: Record<string, unknown> } | { error: string } {
  const name = f.name.trim();
  if (name === '') return { error: 'Enter a name' };
  const s = scheduleOf(f);
  if ('error' in s) return s;
  const owner = { ownerScopeKind: scopeKind, ownerScopeId: scopeId };
  const sched = s.schedule === null ? {} : { schedule: s.schedule };
  if (f.comp) {
    if (f.itemIds.length === 0) return { error: 'Pick at least one item' };
    return { body: { name, kind: 'PCT', pctPpm: FULL_PPM, appliesTo: 'ITEM', comp: true, needsApproval: true, itemIds: f.itemIds, ...sched, ...owner } };
  }
  const v = valueBody(f.kind, f.value, f.currency);
  if ('error' in v) return v as { error: string };
  if (f.appliesTo === 'ITEM' && f.itemIds.length === 0) return { error: 'Pick at least one item' };
  const items = f.appliesTo === 'ITEM' ? { itemIds: f.itemIds } : {};
  return { body: { name, kind: f.kind, ...v, appliesTo: f.appliesTo, comp: false, needsApproval: f.needsApproval, ...items, ...sched, ...owner } };
}

export function formOf(d: Discount): DiscountForm {
  const value =
    d.kind === 'PCT' ? pctText(d.pctPpm ?? 0)
    : d.kind === 'OPEN_PCT' ? pctText(d.maxPctPpm ?? 0)
    : d.kind === 'AMOUNT' ? centsInput(d.amountCents ?? 0)
    : centsInput(d.maxAmountCents ?? 0);
  return {
    name: d.name, kind: d.kind, value, currency: d.currency ?? 'USD', appliesTo: d.appliesTo, comp: d.comp, needsApproval: d.needsApproval,
    itemIds: [...d.itemIds], days: d.schedule?.days ?? [], start: d.schedule?.start ?? '', end: d.schedule?.end ?? '',
  };
}

function centsInput(cents: number): string {
  return `${Math.trunc(cents / 100)}.${String(cents % 100).padStart(2, '0')}`;
}

function sameSet(a: readonly string[], b: readonly string[]): boolean {
  return a.length === b.length && [...a].sort().join('\n') === [...b].sort().join('\n');
}

/**
 * Only what changed among the fields the server lets an edit change. Kind, applies-to, comp and currency are fixed
 * after create, so a form change to them is ignored here; a comp's value and approval are fixed too.
 */
export function discountPatch(d: Discount, f: DiscountForm): { patch: Record<string, unknown> } | { error: string } {
  const patch: Record<string, unknown> = {};
  const name = f.name.trim();
  if (name === '') return { error: 'Enter a name' };
  if (name !== d.name) patch.name = name;
  if (!d.comp) {
    // Compared as parsed numbers, so "20.0" for 20% or "5" for 5.00 is no change.
    const v = valueBody(d.kind, f.value, d.currency ?? 'USD');
    if ('error' in v) return v as { error: string };
    for (const [k, val] of Object.entries(v)) {
      if (k !== 'currency' && val !== d[k as keyof Discount]) patch[k] = val;
    }
    if (f.needsApproval !== d.needsApproval) patch.needsApproval = f.needsApproval;
  }
  if (d.appliesTo === 'ITEM' && !sameSet(f.itemIds, d.itemIds)) {
    if (f.itemIds.length === 0) return { error: 'Pick at least one item' };
    patch.itemIds = f.itemIds;
  }
  const s = scheduleOf(f);
  if ('error' in s) return s;
  const old = d.schedule;
  if (s.schedule === null && old !== null) {
    return { error: 'A schedule cannot be removed. Archive this discount and add a new one.' };
  }
  if (s.schedule !== null && (old === null || !sameSet(s.schedule.days, old.days) || s.schedule.start !== old.start || s.schedule.end !== old.end)) {
    patch.schedule = s.schedule;
  }
  return Object.keys(patch).length === 0 ? { error: 'Change something first' } : { patch };
}

export function saveDiscount(api: Requester, d: Discount, patch: Record<string, unknown>): Promise<SaveResult<Discount>> {
  return saveVersioned<Discount>(api, `/admin/discounts/${d.id}`, d.version, patch, 'discount');
}

/** Mirrors the server: MENU_EDIT at the rule's owner scope; an archived rule is frozen. */
export function canEditDiscount(grants: readonly Grant[], groups: readonly { id: string; locationIds: readonly string[] }[], d: Pick<Discount, 'ownerScopeKind' | 'ownerScopeId' | 'archived'>): boolean {
  if (d.archived) return false;
  const edit = grants.filter((g) => g.permissions.includes('MENU_EDIT'));
  if (edit.some((g) => g.scopeKind === 'MERCHANT')) return true;
  if (d.ownerScopeKind === 'GROUP') return edit.some((g) => g.scopeKind === 'GROUP' && g.scopeId === d.ownerScopeId);
  if (d.ownerScopeKind === 'LOCATION') return storesWith('MENU_EDIT', grants, [{ id: d.ownerScopeId }], groups).length === 1;
  return false;
}

export function valueText(d: Discount): string {
  if (d.comp) return 'Comp (100%)';
  const cur = d.currency ?? 'USD';
  switch (d.kind) {
    case 'PCT': return `${pctText(d.pctPpm ?? 0)}% off`;
    case 'AMOUNT': return `${formatCents(d.amountCents ?? 0, cur)} off`;
    case 'OPEN_PCT': return `Cashier enters up to ${pctText(d.maxPctPpm ?? 0)}%`;
    default: return `Cashier enters up to ${formatCents(d.maxAmountCents ?? 0, cur)}`;
  }
}

export function scheduleText(s: Schedule | null): string {
  if (s === null) return 'Any time';
  const days = s.days.map((d) => d.slice(0, 1) + d.slice(1, 3).toLowerCase()).join(', ');
  return `${days} ${s.start}–${s.end}${crossesMidnight(s.start, s.end) ? ' (next day)' : ''}`;
}

export function discountError(e: unknown): string {
  if (e instanceof ApiError) {
    if (e.status === 400) return 'Check the values and try again.';
    if (e.status === 422) return 'An item or the currency does not fit this store.';
    if (e.status === 409) return 'This discount was archived, or its group was. Reload.';
    if (e.status === 428) return 'Reload and try again.';
  }
  return message(e);
}
