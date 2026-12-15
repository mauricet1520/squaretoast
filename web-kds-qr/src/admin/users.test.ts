import { describe, expect, it } from 'vitest';
import { ApiError } from '../shared/api';
import type { Grant } from './nav';
import { canResetMfa, grantError, grantableRoles, heldAt, resetMfa, revokeError, scopeLabel, type Role } from './users';

const g = (scopeKind: Grant['scopeKind'], scopeId: string, ...permissions: string[]): Grant => ({ scopeKind, scopeId, permissions });
const groups = [{ id: 'coast', name: 'Coast', locationIds: ['west'] }];
const stores = [{ id: 'east', name: 'East St' }, { id: 'west', name: 'West Ave' }];
const roles: Role[] = [
  { id: 'r-owner', name: 'Owner', systemKey: 'OWNER', permissions: ['MENU_EDIT', 'STAFF_MANAGE', 'AUDIT_READ', 'WAGE_EDIT'] },
  { id: 'r-gm', name: 'GM', systemKey: 'GM', permissions: ['MENU_EDIT', 'STAFF_MANAGE', 'WAGE_EDIT'] },
  { id: 'r-lead', name: 'Shift lead', systemKey: 'SHIFT_LEAD', permissions: ['VOID', 'TIME_EDIT'] },
  { id: 'r-staff', name: 'Staff', systemKey: 'STAFF', permissions: [] },
];

describe('Users', () => {
  it('offersOnlyRolesCallerHolds', () => {
    const gm = [g('LOCATION', 'east', 'MENU_EDIT', 'STAFF_MANAGE', 'WAGE_EDIT', 'VOID', 'TIME_EDIT')];
    expect(grantableRoles(roles, gm, false, groups, 'LOCATION', 'east').map((r) => r.id)).toEqual(['r-gm', 'r-lead', 'r-staff']);
    expect(grantableRoles(roles, gm, false, groups, 'LOCATION', 'west')).toEqual([]);
    expect(grantableRoles(roles, [g('LOCATION', 'east', 'VOID', 'TIME_EDIT')], false, groups, 'LOCATION', 'east')).toEqual([]);
    const regional = [g('GROUP', 'coast', 'STAFF_MANAGE', 'VOID', 'TIME_EDIT')];
    expect(grantableRoles(roles, regional, false, groups, 'LOCATION', 'west').map((r) => r.id)).toEqual(['r-lead', 'r-staff']);
    expect(heldAt(regional, groups, 'LOCATION', 'west')).toEqual(new Set(['STAFF_MANAGE', 'VOID', 'TIME_EDIT']));
    expect(heldAt(regional, groups, 'MERCHANT', 'm')).toEqual(new Set());
  });

  it('ownerOnlyOfferedToOwner', () => {
    const all = [g('MERCHANT', 'm', 'MENU_EDIT', 'STAFF_MANAGE', 'AUDIT_READ', 'WAGE_EDIT', 'VOID', 'TIME_EDIT')];
    expect(grantableRoles(roles, all, false, groups, 'MERCHANT', 'm').map((r) => r.id)).not.toContain('r-owner');
    expect(grantableRoles(roles, all, true, groups, 'MERCHANT', 'm').map((r) => r.id)).toContain('r-owner');
  });

  it('mfaResetOnlyForOwnerNotSelf', () => {
    expect(canResetMfa({ owner: true, userId: 'me' }, 'pat')).toBe(true);
    expect(canResetMfa({ owner: true, userId: 'me' }, 'me')).toBe(false);
    expect(canResetMfa({ owner: false, userId: 'me' }, 'pat')).toBe(false);
  });

  it('lastOwnerShowsMessage', () => {
    expect(revokeError(new ApiError(409, null))).toBe('A business needs at least one owner.');
    expect(grantError(new ApiError(409, null))).toBe('They already have this role there, or the group is archived.');
    expect(grantError(new ApiError(403, null))).toBe('You cannot give a role with rights you do not hold there.');
  });

  it('mfaResetLinkShownOnceNotStored', async () => {
    const calls: Array<{ method: string; path: string }> = [];
    const api = {
      async request(method: string, path: string) {
        calls.push({ method, path });
        return { setupLink: 'https://x/admin/setup#t=abc' };
      },
    };
    const before = JSON.stringify({ ...localStorage });
    expect(await resetMfa(api, 'pat')).toBe('https://x/admin/setup#t=abc');
    expect(calls).toEqual([{ method: 'POST', path: '/admin/users/pat/mfa-reset' }]);
    expect(JSON.stringify({ ...localStorage })).toBe(before);
    expect(JSON.stringify({ ...sessionStorage })).not.toContain('abc');
  });

  it('scopeLabelNamesStoresAndGroups', () => {
    expect(scopeLabel({ scopeKind: 'MERCHANT', scopeId: 'm' }, stores, groups)).toBe('Whole business');
    expect(scopeLabel({ scopeKind: 'GROUP', scopeId: 'coast' }, stores, groups)).toBe('Group: Coast');
    expect(scopeLabel({ scopeKind: 'LOCATION', scopeId: 'west' }, stores, groups)).toBe('Store: West Ave');
    expect(scopeLabel({ scopeKind: 'LOCATION', scopeId: 'gone' }, stores, groups)).toBe('Store: another store');
  });
});
