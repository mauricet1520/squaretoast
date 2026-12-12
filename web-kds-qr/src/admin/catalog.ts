// Catalog editing rules for the admin web: prices typed as text become integer cents, and a stale save is a
// conflict the user resolves by reloading, never a silent overwrite.

import { parseCents } from '../shared/money';
import { saveVersioned, type SaveResult } from './staff';

type Requester = { request(method: string, path: string, body?: unknown, ifMatch?: string): Promise<unknown> };

export type { SaveResult };

export function saveItem<T>(api: Requester, item: { id: string; version: number }, patch: Record<string, unknown>): Promise<SaveResult<T>> {
  return saveVersioned<T>(api, `/admin/catalog/items/${encodeURIComponent(item.id)}`, item.version, patch, 'item');
}

export function priceField(text: string): { cents: number } | { error: string } {
  const cents = parseCents(text);
  return cents === null ? { error: 'Enter a price like 12.50' } : { cents };
}
