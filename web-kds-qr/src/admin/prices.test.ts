import { describe, expect, it } from 'vitest';
import type { Grant } from './nav';
import { canEditLevels, clearLevelPrice, clearStorePrice, setLevelPrice, setStorePrice } from './prices';

function recorder() {
  const calls: Array<{ method: string; path: string; body: unknown }> = [];
  const api = {
    async request(method: string, path: string, body?: unknown) {
      calls.push({ method, path, body });
      return undefined;
    },
  };
  return { calls, api };
}

describe('StorePrices', () => {
  it('overrideSetAndClear', async () => {
    const r = recorder();
    expect(await setStorePrice(r.api, 'i1', 'east', '9.50')).toEqual({ kind: 'saved' });
    expect(await clearStorePrice(r.api, 'i1', 'east')).toEqual({ kind: 'saved' });
    expect(r.calls).toEqual([
      { method: 'PUT', path: '/admin/catalog/items/i1/price-overrides/east', body: { priceCents: 950 } },
      { method: 'DELETE', path: '/admin/catalog/items/i1/price-overrides/east', body: undefined },
    ]);
  });

  it('a bad price is refused before any call', async () => {
    const r = recorder();
    expect(await setStorePrice(r.api, 'i1', 'east', '9.505')).toEqual({ kind: 'invalid', message: 'Enter a price like 12.50' });
    expect(r.calls).toEqual([]);
  });

  it('priceLevelPriceInCents', async () => {
    const r = recorder();
    await setLevelPrice(r.api, 'i1', 'happy/hour', '3.25');
    await clearLevelPrice(r.api, 'i1', 'happy/hour');
    expect(r.calls).toEqual([
      { method: 'PUT', path: '/admin/catalog/items/i1/price-levels/happy%2Fhour', body: { priceCents: 325 } },
      { method: 'DELETE', path: '/admin/catalog/items/i1/price-levels/happy%2Fhour', body: undefined },
    ]);
  });

  it('only a merchant-wide PRICE_EDIT edits the price levels themselves', () => {
    const g = (scopeKind: Grant['scopeKind'], ...permissions: string[]): Grant => ({ scopeKind, scopeId: 'x', permissions });
    expect(canEditLevels([g('LOCATION', 'PRICE_EDIT')])).toBe(false);
    expect(canEditLevels([g('MERCHANT', 'MENU_EDIT')])).toBe(false);
    expect(canEditLevels([g('MERCHANT', 'PRICE_EDIT')])).toBe(true);
  });
});
