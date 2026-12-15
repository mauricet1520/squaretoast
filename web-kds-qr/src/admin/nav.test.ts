import { describe, expect, it } from 'vitest';
import { route, storesWith, visibleSections, type Grant } from './nav';

const M = 'm-1';
const g = (scopeKind: Grant['scopeKind'], scopeId: string, ...permissions: string[]): Grant => ({ scopeKind, scopeId, permissions });

describe('AdminRoutes', () => {
  it('hidesNavForMissingPermission', () => {
    expect(visibleSections([g('LOCATION', 'east', 'REPORTS_SALES')]).map((s) => s.key)).toEqual(['sales']);
    expect(visibleSections([g('MERCHANT', M, 'MENU_EDIT', 'MENU_PUBLISH')]).map((s) => s.key)).toEqual(['catalog', 'discounts', 'publish']);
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

  it('shows staff, jobs and price levels by permission', () => {
    expect(visibleSections([g('LOCATION', 'east', 'STAFF_MANAGE')]).map((s) => s.key)).toEqual(['staff', 'jobs', 'users']);
    expect(visibleSections([g('MERCHANT', M, 'PRICE_EDIT')]).map((s) => s.key)).toEqual(['catalog', 'prices']);
  });

  it('shows time and tips by permission', () => {
    expect(visibleSections([g('LOCATION', 'east', 'TIME_EDIT')]).map((s) => s.key)).toEqual(['time']);
    expect(visibleSections([g('LOCATION', 'east', 'TIPS_MANAGE')]).map((s) => s.key)).toEqual(['tips']);
    expect(visibleSections([g('LOCATION', 'east', 'REPORTS_LABOR')]).map((s) => s.key)).toEqual(['time', 'tips']);
    expect(route('/admin/time')).toEqual({ kind: 'section', key: 'time' });
    expect(route('/admin/tips')).toEqual({ kind: 'section', key: 'tips' });
  });

  it('the setup link page is its own route', () => {
    expect(route('/admin/setup')).toEqual({ kind: 'setup' });
    expect(route('/admin/setup/')).toEqual({ kind: 'setup' });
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

describe('B19d nav', () => {
  it('shows discounts, users and audit by permission', () => {
    const keys = (perms: string[]) => visibleSections([{ scopeKind: 'LOCATION', scopeId: 'east', permissions: perms }]).map((s) => s.key);
    expect(keys(['MENU_EDIT'])).toContain('discounts');
    expect(keys(['STAFF_MANAGE'])).toContain('users');
    expect(keys(['AUDIT_READ'])).toEqual(['audit']);
    expect(keys(['REPORTS_SALES'])).not.toContain('discounts');
    expect(route('/admin/audit')).toEqual({ kind: 'section', key: 'audit' });
  });
});

