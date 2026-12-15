import { describe, expect, it } from 'vitest';
import { ApiError } from '../shared/api';
import type { Grant } from './nav';
import {
  canEditTime,
  canSetLock,
  clockText,
  dayOf,
  entryPatch,
  entryActions,
  hoursText,
  localToInstant,
  reasonField,
  saveEntry,
  timeError,
  weekError,
  weekStartFor,
} from './time';

const g = (scopeKind: Grant['scopeKind'], scopeId: string, ...permissions: string[]): Grant => ({ scopeKind, scopeId, permissions });
const NY = 'America/New_York';
const entry = { id: 't1', employeeId: 'pat', clockIn: '2026-11-18T15:00:00Z', voided: false, version: 2 };

describe('Time', () => {
  it('editAndVoidHiddenWithoutTimeEdit', () => {
    const groups = [{ id: 'coast', locationIds: ['west'] }];
    expect(canEditTime([g('LOCATION', 'east', 'REPORTS_LABOR')], groups, 'east')).toBe(false);
    expect(canEditTime([g('LOCATION', 'east', 'TIME_EDIT')], groups, 'east')).toBe(true);
    expect(canEditTime([g('GROUP', 'coast', 'TIME_EDIT')], groups, 'east')).toBe(false);
    const settings = { timezone: NY, workweekStartDow: 0, timeLockedThrough: null, myEmployeeId: null };
    expect(entryActions(entry, false, settings)).toEqual({ edit: false, locked: false });
    expect(entryActions(entry, true, settings)).toEqual({ edit: true, locked: false });
  });

  it('ownEntryHasNoEdit', () => {
    const settings = { timezone: NY, workweekStartDow: 0, timeLockedThrough: null, myEmployeeId: 'pat' };
    expect(entryActions(entry, true, settings).edit).toBe(false);
    expect(entryActions({ ...entry, employeeId: 'sam' }, true, settings).edit).toBe(true);
  });

  it('lockedOrVoidedEntryHasNoEdit', () => {
    const base = { timezone: NY, workweekStartDow: 0, myEmployeeId: null };
    expect(entryActions(entry, true, { ...base, timeLockedThrough: '2026-11-18' })).toEqual({ edit: false, locked: true });
    expect(entryActions(entry, true, { ...base, timeLockedThrough: '2026-11-17' })).toEqual({ edit: true, locked: false });
    // 01:30 UTC on the 19th is still the 18th in New York, so it is locked through the 18th.
    expect(entryActions({ ...entry, clockIn: '2026-11-19T01:30:00Z' }, true, { ...base, timeLockedThrough: '2026-11-18' }).locked).toBe(true);
    expect(entryActions({ ...entry, voided: true }, true, { ...base, timeLockedThrough: null }).edit).toBe(false);
  });

  it('reasonRequiredBeforeSave', () => {
    expect(reasonField('  ')).toEqual({ error: 'Give a reason (up to 200 characters)' });
    expect(reasonField('x'.repeat(201))).toEqual({ error: 'Give a reason (up to 200 characters)' });
    expect(reasonField(' forgot to clock out ')).toEqual({ reason: 'forgot to clock out' });
  });

  it('editSendsIfMatchAndShowsReloadOn412', async () => {
    const calls: Array<{ method: string; path: string; ifMatch: string | undefined; body: unknown }> = [];
    const api = {
      async request(method: string, path: string, body?: unknown, ifMatch?: string) {
        calls.push({ method, path, ifMatch, body });
        throw new ApiError(412, null);
      },
    };
    const r = await saveEntry(api, 't1', 2, { clockOut: '2026-11-18T23:00:00Z', reason: 'left late' });
    expect(r).toEqual({ kind: 'conflict', message: 'Someone else changed this time entry. Reload to see their changes.' });
    expect(calls).toEqual([{ method: 'PATCH', path: '/admin/time-entries/t1', ifMatch: '2', body: { clockOut: '2026-11-18T23:00:00Z', reason: 'left late' } }]);
  });

  it('wageShownOnlyWhenReturned', async () => {
    const { wageText } = await import('./staff');
    expect(wageText({ currency: 'USD' })).toBeNull();
    expect(wageText({ wageCents: 1000, currency: 'USD' })).toBe('$10.00');
  });

  it('rangeUsesBusinessZone', () => {
    expect(dayOf('2026-11-19T01:30:00Z', NY)).toBe('2026-11-18');
    expect(clockText('2026-11-18T15:05:00Z', NY)).toBe('10:05');
    expect(localToInstant('2026-11-18', '10:05', NY)).toBe('2026-11-18T15:05:00.000Z');
    // Summer time: New York is UTC-4.
    expect(localToInstant('2026-07-01', '09:00', NY)).toBe('2026-07-01T13:00:00.000Z');
    expect(localToInstant('2026-11-18', '25:00', NY)).toBeNull();
    expect(localToInstant('2026-13-01', '10:00', NY)).toBeNull();
  });

  it('time errors name the likely causes', () => {
    expect(timeError(new ApiError(409, null))).toBe(
      'That clashes: the time is locked, it touches a closed tip day, it overlaps another shift, a break would fall outside it, or it was voided.',
    );
    expect(timeError(new ApiError(403, null))).toBe('You cannot change your own time, or the time of someone with more rights than you.');
    expect(timeError(new ApiError(428, null))).toBe('Reload and try again.');
  });
});

describe('Week', () => {
  it('weekStartsOnWorkweekDay', () => {
    // 2026-11-18 is a Wednesday.
    expect(weekStartFor('2026-11-18', 0)).toBe('2026-11-15');
    expect(weekStartFor('2026-11-15', 0)).toBe('2026-11-15');
    expect(weekStartFor('2026-11-18', 1)).toBe('2026-11-16');
    expect(weekStartFor('2026-11-18', 4)).toBe('2026-11-12');
    expect(weekStartFor('2026-03-03', 0)).toBe('2026-03-01');
  });

  it('payHiddenWhenNotReturned', () => {
    expect(hoursText(8 * 3600 + 30 * 60)).toBe('8h 30m');
    expect(hoursText(45 * 60)).toBe('0h 45m');
    expect(hoursText(59)).toBe('0h 00m');
  });

  it('openEntryShowsStillClockedIn', () => {
    expect(weekError(new ApiError(409, null))).toBe('Someone is still clocked in this week. Close their shift first.');
    expect(weekError(new ApiError(422, null))).toBe('Pick a week that starts on the workweek day. Mixed currencies also cannot be added up.');
  });
});

describe('Punch', () => {
  it('resolveNeedsReason', () => {
    expect(reasonField('')).toEqual({ error: 'Give a reason (up to 200 characters)' });
  });
});

describe('Lock', () => {
  it('onlyMerchantTimeEditSees', () => {
    expect(canSetLock([g('LOCATION', 'east', 'TIME_EDIT')])).toBe(false);
    expect(canSetLock([g('GROUP', 'coast', 'TIME_EDIT')])).toBe(false);
    expect(canSetLock([g('MERCHANT', 'm', 'REPORTS_LABOR')])).toBe(false);
    expect(canSetLock([g('MERCHANT', 'm', 'TIME_EDIT')])).toBe(true);
  });
});

describe('Time audit', () => {
  it('a time in the spring-forward gap is refused, not moved', () => {
    // 2026-03-08 02:30 does not exist in New York.
    expect(localToInstant('2026-03-08', '02:30', NY)).toBeNull();
    expect(localToInstant('2026-03-08', '03:30', NY)).toBe('2026-03-08T07:30:00.000Z');
  });

  it('only changed fields are sent, seconds are kept, and an unchanged form sends nothing', () => {
    const e = { jobId: 'srv', clockIn: '2026-11-18T15:03:27Z', clockOut: '2026-11-18T23:00:41Z' };
    const same = { jobId: 'srv', inDate: '2026-11-18', inTime: '10:03', outDate: '2026-11-18', outTime: '18:00' };
    expect(entryPatch(e, same, NY)).toEqual({ error: 'Change something first' });
    expect(entryPatch(e, { ...same, jobId: 'bar' }, NY)).toEqual({ patch: { jobId: 'bar' } });
    expect(entryPatch(e, { ...same, outTime: '17:30' }, NY)).toEqual({ patch: { clockOut: '2026-11-18T22:30:00.000Z' } });
    expect(entryPatch(e, { ...same, outDate: '', outTime: '' }, NY)).toEqual({ error: 'A clock-out cannot be removed' });
    expect(entryPatch(e, { ...same, inTime: '25:00' }, NY)).toEqual({ error: 'Enter a valid date and time' });
    const open = { jobId: 'srv', clockIn: '2026-11-18T15:03:27Z', clockOut: null };
    expect(entryPatch(open, { ...same, outDate: '', outTime: '' }, NY)).toEqual({ error: 'Change something first' });
    expect(entryPatch(open, same, NY)).toEqual({ patch: { clockOut: '2026-11-18T23:00:00.000Z' } });
  });
});
