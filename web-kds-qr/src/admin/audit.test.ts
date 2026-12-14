import { describe, expect, it } from 'vitest';
import { actionText, actorText, auditPath, changes, type AuditEvent } from './audit';

const NY = 'America/New_York';

describe('Audit', () => {
  it('loadMoreUsesCursor', () => {
    expect(auditPath({}, NY, null)).toBe('/admin/audit?limit=50');
    expect(auditPath({}, NY, 'abc_-')).toBe('/admin/audit?limit=50&before=abc_-');
    const p = auditPath({ fromDate: '2026-11-18', toDate: '2026-11-18', locationId: 'east', entityKind: 'discount', actorUserId: 'u1' }, NY, null);
    const q = new URLSearchParams(p.split('?')[1]);
    // Whole days in the business zone: midnight New York is 05:00 UTC in November; "to" is the next midnight.
    expect(q.get('from')).toBe('2026-11-18T05:00:00Z');
    expect(q.get('to')).toBe('2026-11-19T05:00:00Z');
    expect(q.get('locationId')).toBe('east');
    expect(q.get('entityKind')).toBe('discount');
    expect(q.get('actorUserId')).toBe('u1');
  });

  it('changedFieldsListed', () => {
    expect(changes({ name: 'Cook', wage: 1200, same: 1 }, { name: 'Line cook', wage: 1200, same: 1, added: true })).toEqual([
      { field: 'name', before: 'Cook', after: 'Line cook' },
      { field: 'added', before: '', after: 'true' },
    ]);
    expect(changes(null, { role: 'GM' })).toEqual([{ field: 'role', before: '', after: 'GM' }]);
    expect(changes({ role: 'GM' }, null)).toEqual([{ field: 'role', before: 'GM', after: '' }]);
    expect(changes({ items: ['a'] }, { items: ['a', 'b'] })).toEqual([{ field: 'items', before: '["a"]', after: '["a","b"]' }]);
  });

  it('valuesRenderedAsText', () => {
    const c = changes(null, { name: '<img src=x onerror=alert(1)>' });
    expect(c[0]?.after).toBe('<img src=x onerror=alert(1)>');
    expect(typeof c[0]?.after).toBe('string');
  });

  it('actionAndActorInPlainWords', () => {
    expect(actionText('PRICE_OVERRIDE_SET')).toBe('Price override set');
    const e = (actor: AuditEvent['actor']): AuditEvent => ({ id: '1', at: '2026-11-18T15:00:00Z', action: 'X', entityKind: 'k', entityId: null, locationId: null, actor, approver: null, before: null, after: null, requestId: null });
    expect(actorText(e({ kind: 'USER', id: 'u', name: 'Ana' }))).toBe('Ana');
    expect(actorText(e({ kind: 'EMPLOYEE', id: 'p', name: 'Lee' }))).toBe('Lee (POS)');
    expect(actorText(e({ kind: 'DEVICE', id: 'd', name: null }))).toBe('A POS device');
    expect(actorText(e(null))).toBe('System');
    expect(actorText({ ...e({ kind: 'USER', id: 'u', name: 'Ana' }), approver: { id: 'b', name: 'Bo' } })).toBe('Ana, approved by Bo');
  });
});
