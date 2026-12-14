import { describe, expect, it } from 'vitest';
import { ApiError } from '../shared/api';
import type { Grant } from './nav';
import {
  canEditDiscount,
  createBody,
  crossesMidnight,
  discountError,
  discountPatch,
  emptyForm,
  formOf,
  pctField,
  saveDiscount,
  type Discount,
} from './discounts';

const g = (scopeKind: Grant['scopeKind'], scopeId: string, ...permissions: string[]): Grant => ({ scopeKind, scopeId, permissions });
const groups = [{ id: 'coast', locationIds: ['west'] }];
const rule: Discount = {
  id: 'd1', name: 'Happy hour', kind: 'PCT', pctPpm: 200000, amountCents: null, maxPctPpm: null, maxAmountCents: null,
  currency: null, appliesTo: 'CHECK', comp: false, needsApproval: false, itemIds: [],
  schedule: { days: ['MONDAY', 'FRIDAY'], start: '16:00', end: '18:00' }, ownerScopeKind: 'LOCATION', ownerScopeId: 'east',
  version: 3, archived: false,
};

describe('Discounts', () => {
  it('percentSentAsPpmAmountAsCents', () => {
    expect(pctField('20')).toEqual({ ppm: 200000 });
    expect(pctField('12.5')).toEqual({ ppm: 125000 });
    expect(pctField('0.0001')).toEqual({ ppm: 1 });
    expect(pctField('0')).toEqual({ error: 'Enter a percent from 0.0001 to 100' });
    expect(pctField('100.5')).toEqual({ error: 'Enter a percent from 0.0001 to 100' });
    expect(pctField('1e2')).toEqual({ error: 'Enter a percent from 0.0001 to 100' });
    const pct = createBody({ ...emptyForm(), name: ' Happy ', kind: 'PCT', value: '20' }, 'LOCATION', 'east');
    expect(pct).toEqual({ body: expect.objectContaining({ name: 'Happy', kind: 'PCT', pctPpm: 200000, appliesTo: 'CHECK', ownerScopeKind: 'LOCATION', ownerScopeId: 'east' }) });
    expect('body' in pct && 'amountCents' in pct.body).toBe(false);
    const amt = createBody({ ...emptyForm(), name: 'Five off', kind: 'AMOUNT', value: '5.10' }, 'MERCHANT', 'm');
    expect(amt).toEqual({ body: expect.objectContaining({ kind: 'AMOUNT', amountCents: 510, currency: 'USD' }) });
    const open = createBody({ ...emptyForm(), name: 'Open', kind: 'OPEN_AMOUNT', value: '20' }, 'MERCHANT', 'm');
    expect(open).toEqual({ body: expect.objectContaining({ kind: 'OPEN_AMOUNT', maxAmountCents: 2000 }) });
    expect(createBody({ ...emptyForm(), name: 'Bad', kind: 'AMOUNT', value: '5.5.5' }, 'MERCHANT', 'm')).toEqual({ error: 'Enter an amount like 5.00' });
    expect(createBody({ ...emptyForm(), name: '  ', kind: 'PCT', value: '5' }, 'MERCHANT', 'm')).toEqual({ error: 'Enter a name' });
  });

  it('editSendsOnlyChangedWithIfMatch', async () => {
    expect(discountPatch(rule, formOf(rule))).toEqual({ error: 'Change something first' });
    expect(discountPatch(rule, { ...formOf(rule), value: '25' })).toEqual({ patch: { pctPpm: 250000 } });
    expect(discountPatch(rule, { ...formOf(rule), name: 'Late', needsApproval: true })).toEqual({ patch: { name: 'Late', needsApproval: true } });
    expect(discountPatch(rule, { ...formOf(rule), end: '19:00' })).toEqual({ patch: { schedule: { days: ['MONDAY', 'FRIDAY'], start: '16:00', end: '19:00' } } });
    const calls: Array<{ method: string; path: string; ifMatch: string | undefined; body: unknown }> = [];
    const api = {
      async request(method: string, path: string, body?: unknown, ifMatch?: string) {
        calls.push({ method, path, ifMatch, body });
        if (calls.length === 2) throw new ApiError(412, null);
        return { ...rule, pctPpm: 250000, version: 4 };
      },
    };
    expect(await saveDiscount(api, rule, { pctPpm: 250000 })).toEqual({ kind: 'saved', item: expect.objectContaining({ version: 4 }) });
    expect(calls[0]).toEqual({ method: 'PATCH', path: '/admin/discounts/d1', ifMatch: '3', body: { pctPpm: 250000 } });
    expect(await saveDiscount(api, rule, { pctPpm: 250000 })).toEqual({ kind: 'conflict', message: 'Someone else changed this discount. Reload to see their changes.' });
  });

  it('fixedFieldsLockedAfterCreate', () => {
    const changedKind = discountPatch(rule, { ...formOf(rule), kind: 'AMOUNT', appliesTo: 'ITEM', comp: true });
    expect(changedKind).toEqual({ error: 'Change something first' });
  });

  it('compForcesFullItemAndApproval', () => {
    const c = createBody({ ...emptyForm(), name: 'Comp', comp: true, kind: 'AMOUNT', value: '3', appliesTo: 'CHECK', needsApproval: false, itemIds: ['i1'] }, 'MERCHANT', 'm');
    expect(c).toEqual({ body: expect.objectContaining({ comp: true, kind: 'PCT', pctPpm: 1000000, appliesTo: 'ITEM', needsApproval: true, itemIds: ['i1'] }) });
    expect('body' in c && 'amountCents' in c.body).toBe(false);
    expect(createBody({ ...emptyForm(), name: 'Comp', comp: true, itemIds: [] }, 'MERCHANT', 'm')).toEqual({ error: 'Pick at least one item' });
  });

  it('scheduleCrossesMidnight', () => {
    expect(crossesMidnight('22:00', '02:00')).toBe(true);
    expect(crossesMidnight('16:00', '18:00')).toBe(false);
    const s = createBody({ ...emptyForm(), name: 'Late', kind: 'PCT', value: '10', days: ['FRIDAY', 'SATURDAY'], start: '22:00', end: '02:00' }, 'MERCHANT', 'm');
    expect(s).toEqual({ body: expect.objectContaining({ schedule: { days: ['FRIDAY', 'SATURDAY'], start: '22:00', end: '02:00' } }) });
    const any = createBody({ ...emptyForm(), name: 'Any', kind: 'PCT', value: '10' }, 'MERCHANT', 'm');
    expect('body' in any && 'schedule' in any.body).toBe(false);
    expect(createBody({ ...emptyForm(), name: 'Half', kind: 'PCT', value: '10', days: ['MONDAY'], start: '', end: '' }, 'MERCHANT', 'm'))
      .toEqual({ error: 'A schedule needs days, a start and an end that differ' });
    expect(createBody({ ...emptyForm(), name: 'Same', kind: 'PCT', value: '10', days: ['MONDAY'], start: '10:00', end: '10:00' }, 'MERCHANT', 'm'))
      .toEqual({ error: 'A schedule needs days, a start and an end that differ' });
  });

  it('editHiddenWithoutMenuEditAtOwner', () => {
    expect(canEditDiscount([g('LOCATION', 'east', 'MENU_EDIT')], groups, rule)).toBe(true);
    expect(canEditDiscount([g('LOCATION', 'west', 'MENU_EDIT')], groups, rule)).toBe(false);
    expect(canEditDiscount([g('LOCATION', 'east', 'REPORTS_SALES')], groups, rule)).toBe(false);
    const groupRule = { ...rule, ownerScopeKind: 'GROUP' as const, ownerScopeId: 'coast' };
    expect(canEditDiscount([g('LOCATION', 'west', 'MENU_EDIT')], groups, groupRule)).toBe(false);
    expect(canEditDiscount([g('GROUP', 'coast', 'MENU_EDIT')], groups, groupRule)).toBe(true);
    const bizRule = { ...rule, ownerScopeKind: 'MERCHANT' as const, ownerScopeId: 'm' };
    expect(canEditDiscount([g('GROUP', 'coast', 'MENU_EDIT')], groups, bizRule)).toBe(false);
    expect(canEditDiscount([g('MERCHANT', 'm', 'MENU_EDIT')], groups, bizRule)).toBe(true);
    expect(canEditDiscount([g('MERCHANT', 'm', 'MENU_EDIT')], groups, { ...bizRule, archived: true })).toBe(false);
  });

  it('errorsByStatus', () => {
    expect(discountError(new ApiError(400, null))).toBe('Check the values and try again.');
    expect(discountError(new ApiError(422, null))).toBe('An item or the currency does not fit this store.');
    expect(discountError(new ApiError(409, null))).toBe('This discount was archived, or its group was. Reload.');
    expect(discountError(new ApiError(428, null))).toBe('Reload and try again.');
  });

  it('sameValueTypedDifferentlyIsNoChange', () => {
    expect(discountPatch(rule, { ...formOf(rule), value: '20.0' })).toEqual({ error: 'Change something first' });
    const amt = { ...rule, kind: 'AMOUNT' as const, pctPpm: null, amountCents: 500, currency: 'USD' };
    expect(discountPatch(amt, { ...formOf(amt), value: '5' })).toEqual({ error: 'Change something first' });
    expect(discountPatch(amt, { ...formOf(amt), value: '5.25' })).toEqual({ patch: { amountCents: 525 } });
  });
});
