import { describe, expect, it } from 'vitest';
import { route, storesWith, visibleSections, type Grant } from './nav';

const M = 'm-1';
const g = (scopeKind: Grant['scopeKind'], scopeId: string, ...permissions: string[]): Grant => ({ scopeKind, scopeId, permissions });

describe('AdminRoutes', () => {
  it('hidesNavForMissingPermission', () => {
    expect(visibleSections([g('LOCATION', 'east', 'REPORTS_SALES')]).map((s) => s.key)).toEqual(['sales']);
    expect(visibleSections([g('MERCHANT', M, 'MENU_EDIT', 'MENU_PUBLISH')]).map((s) => s.key)).toEqual(['catalog', 'publish']);
    expect(visibleSections([])).toEqual([]);
  });

  it('storePickerListsOnlyGrantedStores', () => {
    const stores = [
      { id: 'east', name: 'East' },
      { id: 'west', name: 'West' },
      { id: 'north', name: 'North' },
    ];
    const groups = [{ id: 'coast', locationIds: ['west'] }];
    const grants = [g('LOCATION', 'east', 'REPORTS_SALES'), g('GROUP', 'coast', 'REPORTS_SALES'), g('LOCATION', 'north', 'MENU_EDIT')];
    expect(storesWith('REPORTS_SALES', grants, stores, groups).map((s) => s.id)).toEqual(['east', 'west']);
    expect(storesWith('REPORTS_SALES', [g('MERCHANT', M, 'REPORTS_SALES')], stores, groups)).toHaveLength(3);
  });

  it('unknownPathShowsNotFound', () => {
    expect(route('/admin')).toEqual({ kind: 'home' });
    expect(route('/admin/')).toEqual({ kind: 'home' });
    expect(route('/admin/sales')).toEqual({ kind: 'section', key: 'sales' });
    expect(route('/admin/catalog/abc-123')).toEqual({ kind: 'section', key: 'catalog', id: 'abc-123' });
    expect(route('/admin/nope')).toEqual({ kind: 'notFound' });
    expect(route('/admin/sales/x/y')).toEqual({ kind: 'notFound' });
  });
});
