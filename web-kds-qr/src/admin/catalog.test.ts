import { describe, expect, it } from 'vitest';
import { ApiError } from '../shared/api';
import { priceField, saveItem } from './catalog';

describe('CatalogEditor', () => {
  it('showsConflictOn412', async () => {
    const calls: Array<{ method: string; path: string; ifMatch: string | undefined }> = [];
    const api = {
      async request(method: string, path: string, _body?: unknown, ifMatch?: string) {
        calls.push({ method, path, ifMatch });
        throw new ApiError(412, 'STALE');
      },
    };
    const r = await saveItem(api, { id: 'i1', version: 7 }, { name: 'Burger' });
    expect(r).toEqual({ kind: 'conflict', message: 'Someone else changed this item. Reload to see their changes.' });
    expect(calls).toEqual([{ method: 'PATCH', path: '/admin/catalog/items/i1', ifMatch: '7' }]);
  });

  it('returns the saved item when the version still matches', async () => {
    const api = { request: async () => ({ id: 'i1', version: 8, name: 'Burger' }) };
    expect(await saveItem(api, { id: 'i1', version: 7 }, { name: 'Burger' })).toEqual({ kind: 'saved', item: { id: 'i1', version: 8, name: 'Burger' } });
  });

  it('priceInputParsesToCentsNoFloat', () => {
    expect(priceField('12.30')).toEqual({ cents: 1230 });
    expect(priceField('0.29')).toEqual({ cents: 29 });
    expect(priceField(' 7 ')).toEqual({ cents: 700 });
    expect(priceField('1.005')).toEqual({ error: 'Enter a price like 12.50' });
    expect(priceField('-1')).toEqual({ error: 'Enter a price like 12.50' });
    expect(priceField('')).toEqual({ error: 'Enter a price like 12.50' });
  });
});
