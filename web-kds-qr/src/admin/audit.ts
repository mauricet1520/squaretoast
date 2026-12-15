// Audit log reading: filters in the business's time zone, cursor paging, and before/after shown as plain text.

import { addDays, localToInstant } from './time';

export type AuditEvent = {
  id: string;
  at: string;
  action: string;
  entityKind: string;
  entityId: string | null;
  locationId: string | null;
  actor: { kind: 'USER' | 'EMPLOYEE' | 'DEVICE'; id: string; name: string | null } | null;
  approver: { id: string; name: string | null } | null;
  before: Record<string, unknown> | null;
  after: Record<string, unknown> | null;
  requestId: string | null;
};

export type AuditPage = { events: AuditEvent[]; next: string | null };

export type AuditFilters = { fromDate?: string; toDate?: string; locationId?: string; entityKind?: string; actorUserId?: string };

export const PAGE_SIZE = 50;

/** Midnight in the business zone, without the milliseconds. */
function startOf(date: string, zone: string): string | null {
  const iso = localToInstant(date, '00:00', zone);
  return iso === null ? null : iso.replace('.000Z', 'Z');
}

export function auditPath(f: AuditFilters, zone: string, cursor: string | null): string {
  const q = new URLSearchParams({ limit: String(PAGE_SIZE) });
  const from = f.fromDate ? startOf(f.fromDate, zone) : null;
  if (from !== null) q.set('from', from);
  const to = f.toDate ? startOf(addDays(f.toDate, 1), zone) : null;
  if (to !== null) q.set('to', to);
  if (f.locationId) q.set('locationId', f.locationId);
  if (f.entityKind) q.set('entityKind', f.entityKind);
  if (f.actorUserId) q.set('actorUserId', f.actorUserId);
  if (cursor !== null) q.set('before', cursor);
  return `/admin/audit?${q.toString()}`;
}

function asText(v: unknown): string {
  if (v === undefined || v === null) return '';
  return typeof v === 'string' ? v : JSON.stringify(v);
}

export type Change = { field: string; before: string; after: string };

/** The fields that differ, in the order they first appear; values as text (the page never renders them as HTML). */
export function changes(before: Record<string, unknown> | null, after: Record<string, unknown> | null): Change[] {
  const b = before ?? {};
  const a = after ?? {};
  const keys = [...new Set([...Object.keys(b), ...Object.keys(a)])];
  return keys
    .map((field) => ({ field, before: asText(b[field]), after: asText(a[field]) }))
    .filter((c) => c.before !== c.after);
}

export function actionText(action: string): string {
  const words = action.toLowerCase().split('_').join(' ');
  return words.charAt(0).toUpperCase() + words.slice(1);
}

export function actorText(e: Pick<AuditEvent, 'actor' | 'approver'>): string {
  const who =
    e.actor === null ? 'System'
    : e.actor.kind === 'USER' ? (e.actor.name ?? 'A user')
    : e.actor.kind === 'EMPLOYEE' ? `${e.actor.name ?? 'Someone'} (POS)`
    : 'A POS device';
  return e.approver === null ? who : `${who}, approved by ${e.approver.name ?? 'a manager'}`;
}

/** The kinds of things the log records, for the filter. */
export const ENTITY_KINDS: readonly { key: string; label: string }[] = [
  { key: 'catalog_item', label: 'Menu items' },
  { key: 'catalog_menu', label: 'Menus' },
  { key: 'catalog_modifier_group', label: 'Modifier groups' },
  { key: 'catalog_modifier_option', label: 'Modifier options' },
  { key: 'price_level', label: 'Price levels' },
  { key: 'publish_run', label: 'Publishes' },
  { key: 'discount', label: 'Discount rules' },
  { key: 'order_discount', label: 'Discounts on orders' },
  { key: 'order_line_void', label: 'Voided items' },
  { key: 'orders', label: 'Voided orders' },
  { key: 'employee', label: 'Staff' },
  { key: 'employee_job', label: 'Staff jobs' },
  { key: 'job', label: 'Jobs' },
  { key: 'time_entry', label: 'Time entries' },
  { key: 'tip_policy', label: 'Tip rules' },
  { key: 'role_grant', label: 'Roles' },
  { key: 'app_user', label: 'Sign-ins and logins' },
  { key: 'location', label: 'Stores' },
  { key: 'location_group', label: 'Store groups' },
];
