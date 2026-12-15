// Time clock rules for the admin web: which rows may be edited, reasons, times in the business's zone, and plain
// messages for the server's bare error statuses. Only for showing and hiding: the server checks every call again.

import { ApiError } from '../shared/api';
import { storesWith, type Grant } from './nav';
import { saveVersioned, type SaveResult } from './staff';

type Requester = { request(method: string, path: string, body?: unknown, ifMatch?: string): Promise<unknown> };
type Groups = readonly { id: string; locationIds: readonly string[] }[];

export type TimeSettings = { timezone: string; workweekStartDow: number; timeLockedThrough: string | null; myEmployeeId: string | null };
export type Brk = { startedAt: string; endedAt: string | null; paid: boolean };
export type Entry = {
  id: string; employeeId: string; displayName: string; jobId: string; jobName: string; locationId: string;
  clockIn: string; clockOut: string | null; source: string; needsReview: boolean; reviewReason: string | null;
  voided: boolean; wageCents?: number | null; workedSeconds: number; breaks: Brk[]; version: number;
};
export type Punch = { id: string; employeeId: string; displayName: string; kind: string; at: string; applied: boolean; reviewReason: string | null };
export type PersonWeek = { employeeId: string; displayName: string; workedSeconds: number; overtimeSeconds: number; exempt: boolean; regularRateCents?: number | null; totalCents?: number | null };
export type Week = { weekStart: string; timezone: string; currency: string; people: PersonWeek[] };
export type Roster = {
  people: { employeeId: string; displayName: string; jobs: { jobId: string; name: string }[] }[];
  jobs: { jobId: string; name: string; tipped: boolean; manager: boolean; supervisor: boolean; boh: boolean }[];
};

export function canEditTime(grants: readonly Grant[], groups: Groups, locationId: string): boolean {
  return storesWith('TIME_EDIT', grants, [{ id: locationId }], groups).length === 1;
}

/** The lock is merchant-wide, so only a merchant-wide TIME_EDIT may move it. */
export function canSetLock(grants: readonly Grant[]): boolean {
  return grants.some((g) => g.scopeKind === 'MERCHANT' && g.permissions.includes('TIME_EDIT'));
}

/** No Edit on voided rows, on the caller's own time, or on time on or before the lock date (in the business's zone). */
export function entryActions(
  e: { employeeId: string; clockIn: string; voided: boolean },
  canEdit: boolean,
  s: TimeSettings,
): { edit: boolean; locked: boolean } {
  const locked = s.timeLockedThrough !== null && dayOf(e.clockIn, s.timezone) <= s.timeLockedThrough;
  return { edit: canEdit && !locked && !e.voided && e.employeeId !== s.myEmployeeId, locked };
}

export function reasonField(text: string): { reason: string } | { error: string } {
  const reason = text.trim();
  return reason === '' || reason.length > 200 ? { error: 'Give a reason (up to 200 characters)' } : { reason };
}

export function saveEntry(api: Requester, id: string, version: number, patch: Record<string, unknown>): Promise<SaveResult<unknown>> {
  return saveVersioned(api, `/admin/time-entries/${encodeURIComponent(id)}`, version, patch, 'time entry');
}

function parts(at: Date, zone: string): Record<string, string> {
  const out: Record<string, string> = {};
  const f = new Intl.DateTimeFormat('en-US', {
    timeZone: zone, year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23',
  });
  for (const p of f.formatToParts(at)) out[p.type] = p.value;
  return out;
}

/** The local calendar date of an instant in {@code zone}, as YYYY-MM-DD. */
export function dayOf(iso: string, zone: string): string {
  const p = parts(new Date(iso), zone);
  return `${p.year}-${p.month}-${p.day}`;
}

export function clockText(iso: string, zone: string): string {
  const p = parts(new Date(iso), zone);
  return `${p.hour}:${p.minute}`;
}

/** A local date and HH:MM in {@code zone} to an ISO instant, or null if invalid. Uses the offset in force at that time. */
export function localToInstant(date: string, time: string, zone: string): string | null {
  const d = /^(\d{4})-(\d{2})-(\d{2})$/.exec(date);
  const t = /^(\d{2}):(\d{2})$/.exec(time);
  if (d === null || t === null) return null;
  const [y, mo, da, h, mi] = [Number(d[1]), Number(d[2]), Number(d[3]), Number(t[1]), Number(t[2])];
  if (mo < 1 || mo > 12 || da < 1 || da > 31 || h > 23 || mi > 59) return null;
  const wanted = Date.UTC(y, mo - 1, da, h, mi);
  if (new Date(wanted).getUTCDate() !== da) return null;
  let guess = wanted;
  for (let i = 0; i < 3; i++) {
    const p = parts(new Date(guess), zone);
    const seen = Date.UTC(Number(p.year), Number(p.month) - 1, Number(p.day), Number(p.hour), Number(p.minute));
    guess += wanted - seen;
  }
  const iso = new Date(guess).toISOString();
  // A time skipped by a clock change (02:30 on a spring-forward day) does not exist: refuse it rather than move it.
  return dayOf(iso, zone) === date && clockText(iso, zone) === time ? iso : null;
}

export type EntryForm = { jobId: string; inDate: string; inTime: string; outDate: string; outTime: string };

/**
 * Only what the manager changed. Times are compared as shown (to the minute), so an untouched time keeps its seconds.
 * The server reads a missing clock-out as "unchanged", so clearing one is refused here instead of silently ignored.
 */
export function entryPatch(
  e: { jobId: string; clockIn: string; clockOut: string | null },
  f: EntryForm,
  zone: string,
): { patch: Record<string, unknown> } | { error: string } {
  const patch: Record<string, unknown> = {};
  if (f.jobId !== e.jobId) patch.jobId = f.jobId;
  if (f.inDate !== dayOf(e.clockIn, zone) || f.inTime !== clockText(e.clockIn, zone)) {
    const at = localToInstant(f.inDate, f.inTime, zone);
    if (at === null) return { error: 'Enter a valid date and time' };
    patch.clockIn = at;
  }
  const outEmpty = f.outDate === '' && f.outTime === '';
  if (outEmpty && e.clockOut !== null) return { error: 'A clock-out cannot be removed' };
  if (!outEmpty && (e.clockOut === null || f.outDate !== dayOf(e.clockOut, zone) || f.outTime !== clockText(e.clockOut, zone))) {
    const at = localToInstant(f.outDate, f.outTime, zone);
    if (at === null) return { error: 'Enter a valid date and time' };
    patch.clockOut = at;
  }
  return Object.keys(patch).length === 0 ? { error: 'Change something first' } : { patch };
}

/** Monday 2026-11-16 → the start of its workweek; dow 0 is Sunday, as the server counts. */
export function weekStartFor(date: string, dow: number): string {
  const [y, m, d] = date.split('-').map(Number) as [number, number, number];
  const at = new Date(Date.UTC(y, m - 1, d));
  const back = (at.getUTCDay() - dow + 7) % 7;
  return new Date(at.getTime() - back * 86_400_000).toISOString().slice(0, 10);
}

export function addDays(date: string, days: number): string {
  const [y, m, d] = date.split('-').map(Number) as [number, number, number];
  return new Date(Date.UTC(y, m - 1, d + days)).toISOString().slice(0, 10);
}

export function hoursText(seconds: number): string {
  const minutes = Math.floor(seconds / 60);
  return `${Math.floor(minutes / 60)}h ${String(minutes % 60).padStart(2, '0')}m`;
}

export function timeError(e: unknown): string | null {
  if (!(e instanceof ApiError)) return null;
  if (e.status === 409) {
    return 'That clashes: the time is locked, it touches a closed tip day, it overlaps another shift, a break would fall outside it, or it was voided.';
  }
  if (e.status === 403) return 'You cannot change your own time, or the time of someone with more rights than you.';
  if (e.status === 428) return 'Reload and try again.';
  if (e.status === 422) return 'Check the times: clock-out must be after clock-in, and the person must hold that job here.';
  return null;
}

export function weekError(e: unknown): string | null {
  if (!(e instanceof ApiError)) return null;
  if (e.status === 409) return 'Someone is still clocked in this week. Close their shift first.';
  if (e.status === 422) return 'Pick a week that starts on the workweek day. Mixed currencies also cannot be added up.';
  return null;
}
