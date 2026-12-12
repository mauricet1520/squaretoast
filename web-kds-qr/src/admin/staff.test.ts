import { describe, expect, it } from 'vitest';
import { ApiError } from '../shared/api';
import type { Grant } from './nav';
import { canEditWage, employeePatch, equityField, newPersonBody, saveVersioned, wageField, wageText } from './staff';

const g = (scopeKind: Grant['scopeKind'], scopeId: string, ...permissions: string[]): Grant => ({ scopeKind, scopeId, permissions });

describe('Staff', () => {
  it('conflictOn412ShowsReload', async () => {
    const calls: Array<{ method: string; path: string; ifMatch: string | undefined; body: unknown }> = [];
    const api = {
      async request(method: string, path: string, body?: unknown, ifMatch?: string) {
        calls.push({ method, path, ifMatch, body });
        throw new ApiError(412, null);
      },
    };
    const r = await saveVersioned(api, '/admin/employees/e1', 3, { displayName: 'Ana' }, 'person');
    expect(r).toEqual({ kind: 'conflict', message: 'Someone else changed this person. Reload to see their changes.' });
    expect(calls).toEqual([{ method: 'PATCH', path: '/admin/employees/e1', ifMatch: '3', body: { displayName: 'Ana' } }]);
  });

  it('wageHiddenWithoutWageEdit', () => {
    // The server leaves wageCents out when the caller lacks WAGE_EDIT at that store.
    expect(wageText({ currency: 'USD' })).toBeNull();
    expect(wageText({ wageCents: 1550, currency: 'USD' })).toBe('$15.50');

    const groups = [{ id: 'coast', locationIds: ['west'] }];
    expect(canEditWage([g('LOCATION', 'east', 'STAFF_MANAGE')], groups, 'east')).toBe(false);
    expect(canEditWage([g('LOCATION', 'east', 'STAFF_MANAGE', 'WAGE_EDIT')], groups, 'east')).toBe(true);
    expect(canEditWage([g('LOCATION', 'east', 'WAGE_EDIT')], groups, 'east')).toBe(false);
    expect(canEditWage([g('GROUP', 'coast', 'STAFF_MANAGE', 'WAGE_EDIT')], groups, 'west')).toBe(true);
    expect(canEditWage([g('GROUP', 'coast', 'STAFF_MANAGE', 'WAGE_EDIT')], groups, 'east')).toBe(false);
  });

  it('wageParsesToCentsNoFloat', () => {
    expect(wageField('15.5')).toEqual({ cents: 1550 });
    expect(wageField('7.25')).toEqual({ cents: 725 });
    expect(wageField('15.555')).toEqual({ error: 'Enter a wage like 15.50' });
    expect(wageField('')).toEqual({ error: 'Enter a wage like 15.50' });
  });

  it('owner equity is typed as a percent and stored as basis points', () => {
    expect(equityField('25')).toEqual({ bps: 2500 });
    expect(equityField('12.5')).toEqual({ bps: 1250 });
    expect(equityField('0')).toEqual({ bps: 0 });
    expect(equityField('100')).toEqual({ bps: 10000 });
    expect(equityField('101')).toEqual({ error: 'Enter a percent from 0 to 100' });
    expect(equityField('12.555')).toEqual({ error: 'Enter a percent from 0 to 100' });
  });
});

describe('Staff audit', () => {
  const before = { displayName: 'Ana', ownerEquityBps: 0, ownerActiveMgmt: false };

  it('a store manager saves only the name, never owner fields', () => {
    expect(employeePatch(false, before, { displayName: ' Ana B ', ownerEquityBps: 0, ownerActiveMgmt: false })).toEqual({ displayName: 'Ana B' });
  });

  it('an owner sends only the owner fields that changed', () => {
    expect(employeePatch(true, before, { displayName: 'Ana', ownerEquityBps: 2500, ownerActiveMgmt: false })).toEqual({ displayName: 'Ana', ownerEquityBps: 2500 });
    expect(employeePatch(true, before, { displayName: 'Ana', ownerEquityBps: 0, ownerActiveMgmt: true })).toEqual({ displayName: 'Ana', ownerActiveMgmt: true });
  });

  it('a store manager must give a new person a job and store', () => {
    expect(newPersonBody(false, 'Bo', null)).toEqual({ error: 'Pick a job and store for this person' });
    expect(newPersonBody(false, ' Bo ', { jobId: 'j1', locationId: 'east' })).toEqual({ body: { displayName: 'Bo', job: { jobId: 'j1', locationId: 'east', wageCents: null } } });
    expect(newPersonBody(true, 'Bo', null)).toEqual({ body: { displayName: 'Bo' } });
  });
});
