// Back-office users and their roles. The page offers only what the server would allow; the server checks every call.

import { ApiError } from '../shared/api';
import { message } from './common';
import type { Grant } from './nav';

type Requester = { request(method: string, path: string, body?: unknown, ifMatch?: string): Promise<unknown> };
type ScopeKind = Grant['scopeKind'];
type GroupRef = { id: string; name?: string; locationIds: readonly string[] };

export type Role = { id: string; name: string; systemKey: string | null; permissions: string[] };
export type User = { id: string; email: string; displayName: string; disabled: boolean };
export type RoleGrant = { id: string; userId: string; roleId: string; role: string; scopeKind: ScopeKind; scopeId: string };

/** What the caller holds at a scope: business grants count everywhere, a group's at the group and its stores. */
export function heldAt(grants: readonly Grant[], groups: readonly GroupRef[], kind: ScopeKind, id: string): Set<string> {
  const out = new Set<string>();
  for (const g of grants) {
    const covers =
      g.scopeKind === 'MERCHANT' ||
      (g.scopeKind === kind && g.scopeId === id) ||
      (g.scopeKind === 'GROUP' && kind === 'LOCATION' && (groups.find((x) => x.id === g.scopeId)?.locationIds.includes(id) ?? false));
    if (covers) g.permissions.forEach((p) => out.add(p));
  }
  return out;
}

/** Mirrors the server: STAFF_MANAGE there, every permission of the role held there, and Owner only from an owner. */
export function grantableRoles(roles: readonly Role[], grants: readonly Grant[], isOwner: boolean, groups: readonly GroupRef[], kind: ScopeKind, id: string): Role[] {
  const held = heldAt(grants, groups, kind, id);
  if (!held.has('STAFF_MANAGE')) return [];
  return roles.filter((r) => r.permissions.every((p) => held.has(p)) && (r.systemKey !== 'OWNER' || isOwner));
}

/** Only an owner resets MFA, and never their own (they re-enroll with a current code instead). */
export function canResetMfa(me: { owner: boolean; userId: string }, target: string): boolean {
  return me.owner && me.userId !== target;
}

/** The new setup link is returned to show once; nothing here keeps it. */
export async function resetMfa(api: Requester, userId: string): Promise<string> {
  const r = (await api.request('POST', `/admin/users/${encodeURIComponent(userId)}/mfa-reset`)) as { setupLink: string };
  return r.setupLink;
}

export function scopeLabel(g: { scopeKind: ScopeKind; scopeId: string }, stores: readonly { id: string; name: string }[], groups: readonly GroupRef[]): string {
  if (g.scopeKind === 'MERCHANT') return 'Whole business';
  if (g.scopeKind === 'GROUP') return `Group: ${groups.find((x) => x.id === g.scopeId)?.name ?? 'another group'}`;
  return `Store: ${stores.find((s) => s.id === g.scopeId)?.name ?? 'another store'}`;
}

export function grantError(e: unknown): string {
  if (e instanceof ApiError) {
    if (e.status === 409) return 'They already have this role there, or the group is archived.';
    if (e.status === 403) return 'You cannot give a role with rights you do not hold there.';
  }
  return message(e);
}

export function revokeError(e: unknown): string {
  if (e instanceof ApiError) {
    if (e.status === 409) return 'A business needs at least one owner.';
    if (e.status === 403) return 'You cannot remove a role with rights you do not hold there.';
  }
  return message(e);
}

export function resetError(e: unknown): string {
  if (e instanceof ApiError) {
    if (e.status === 409) return 'Use Re-enroll on your own account instead.';
    if (e.status === 403) return 'Only an owner can reset someone’s sign-in codes.';
  }
  return message(e);
}
