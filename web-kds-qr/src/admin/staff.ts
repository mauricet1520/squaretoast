// Staff editing rules: versioned saves that never overwrite, wages and owner equity typed as text and kept as integers.

import { ApiError } from '../shared/api';
import { formatCents, parseCents } from '../shared/money';
import { storesWith, type Grant } from './nav';

type Requester = { request(method: string, path: string, body?: unknown, ifMatch?: string): Promise<unknown> };

export type SaveResult<T> = { kind: 'saved'; item: T } | { kind: 'conflict'; message: string };

/** PATCH with If-Match; a 412 is a conflict the user resolves by reloading. */
export async function saveVersioned<T>(api: Requester, path: string, version: number, patch: Record<string, unknown>, noun: string): Promise<SaveResult<T>> {
  try {
    return { kind: 'saved', item: (await api.request('PATCH', path, patch, String(version))) as T };
  } catch (e) {
    if (e instanceof ApiError && e.status === 412) {
      return { kind: 'conflict', message: `Someone else changed this ${noun}. Reload to see their changes.` };
    }
    throw e;
  }
}

/** Null when the server left the wage out (the caller lacks WAGE_EDIT there), so nothing is shown. */
export function wageText(job: { wageCents?: number | null; currency: string }): string | null {
  return job.wageCents === undefined || job.wageCents === null ? null : formatCents(job.wageCents, job.currency);
}

/** Mirrors the server: wages change only where the user both manages staff and holds WAGE_EDIT. */
export function canEditWage(grants: readonly Grant[], groups: readonly { id: string; locationIds: readonly string[] }[], locationId: string): boolean {
  const at = (p: string) => storesWith(p, grants, [{ id: locationId }], groups).length === 1;
  return at('STAFF_MANAGE') && at('WAGE_EDIT');
}

export function wageField(text: string): { cents: number } | { error: string } {
  const cents = parseCents(text);
  return cents === null ? { error: 'Enter a wage like 15.50' } : { cents };
}

/** "12.5" percent to 1250 basis points, parsed as text. */
export function equityField(text: string): { bps: number } | { error: string } {
  const m = /^(\d{1,3})(?:\.(\d{1,2}))?$/.exec(text.trim());
  const bps = m === null ? null : Number(m[1]) * 100 + Number((m[2] ?? '').padEnd(2, '0'));
  return bps === null || bps > 10_000 ? { error: 'Enter a percent from 0 to 100' } : { bps };
}

type OwnerFields = { displayName: string; ownerEquityBps: number; ownerActiveMgmt: boolean };

/** The server refuses owner fields from anyone but a merchant-wide staff manager, so send them only then, and only if changed. */
export function employeePatch(merchantWide: boolean, before: OwnerFields, form: OwnerFields): Record<string, unknown> {
  const patch: Record<string, unknown> = { displayName: form.displayName.trim() };
  if (merchantWide && form.ownerEquityBps !== before.ownerEquityBps) patch.ownerEquityBps = form.ownerEquityBps;
  if (merchantWide && form.ownerActiveMgmt !== before.ownerActiveMgmt) patch.ownerActiveMgmt = form.ownerActiveMgmt;
  return patch;
}

/** A store-level manager must give a new person a job at a store they manage, or the person would vanish from their view. */
export function newPersonBody(merchantWide: boolean, name: string, job: { jobId: string; locationId: string } | null): { body: Record<string, unknown> } | { error: string } {
  if (!merchantWide && job === null) {
    return { error: 'Pick a job and store for this person' };
  }
  const body: Record<string, unknown> = { displayName: name.trim() };
  if (job !== null) body.job = { ...job, wageCents: null };
  return { body };
}
