// Per-store and price-level prices for one catalog item, typed as text and sent as integer cents.

import type { Grant } from './nav';
import { priceField } from './catalog';

type Requester = { request(method: string, path: string, body?: unknown): Promise<unknown> };
export type PriceResult = { kind: 'saved' } | { kind: 'invalid'; message: string };

const enc = encodeURIComponent;

async function put(api: Requester, path: string, text: string): Promise<PriceResult> {
  const p = priceField(text);
  if ('error' in p) {
    return { kind: 'invalid', message: p.error };
  }
  await api.request('PUT', path, { priceCents: p.cents });
  return { kind: 'saved' };
}

export function setStorePrice(api: Requester, itemId: string, locationId: string, text: string): Promise<PriceResult> {
  return put(api, `/admin/catalog/items/${enc(itemId)}/price-overrides/${enc(locationId)}`, text);
}

export async function clearStorePrice(api: Requester, itemId: string, locationId: string): Promise<PriceResult> {
  await api.request('DELETE', `/admin/catalog/items/${enc(itemId)}/price-overrides/${enc(locationId)}`);
  return { kind: 'saved' };
}

export function setLevelPrice(api: Requester, itemId: string, levelId: string, text: string): Promise<PriceResult> {
  return put(api, `/admin/catalog/items/${enc(itemId)}/price-levels/${enc(levelId)}`, text);
}

export async function clearLevelPrice(api: Requester, itemId: string, levelId: string): Promise<PriceResult> {
  await api.request('DELETE', `/admin/catalog/items/${enc(itemId)}/price-levels/${enc(levelId)}`);
  return { kind: 'saved' };
}

export function canEditLevels(grants: readonly Grant[]): boolean {
  return grants.some((g) => g.scopeKind === 'MERCHANT' && g.permissions.includes('PRICE_EDIT'));
}
