// Catalog editing rules for the admin web: prices typed as text become integer cents, and a stale save is a
// conflict the user resolves by reloading, never a silent overwrite.

import { ApiError } from '../shared/api';
import { parseCents } from '../shared/money';

type Requester = { request(method: string, path: string, body?: unknown, ifMatch?: string): Promise<unknown> };

export type SaveResult<T> = { kind: 'saved'; item: T } | { kind: 'conflict'; message: string };

export async function saveItem<T>(api: Requester, item: { id: string; version: number }, patch: Record<string, unknown>): Promise<SaveResult<T>> {
  try {
    const saved = (await api.request('PATCH', `/admin/catalog/items/${encodeURIComponent(item.id)}`, patch, String(item.version))) as T;
    return { kind: 'saved', item: saved };
  } catch (e) {
    if (e instanceof ApiError && e.status === 412) {
      return { kind: 'conflict', message: 'Someone else changed this item. Reload to see their changes.' };
    }
    throw e;
  }
}

export function priceField(text: string): { cents: number } | { error: string } {
  const cents = parseCents(text);
  return cents === null ? { error: 'Enter a price like 12.50' } : { cents };
}
