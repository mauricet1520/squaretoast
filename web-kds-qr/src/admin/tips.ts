// Tip pool rules for the admin web. Tip days run in the store's own time zone. Shares come from the server in cents.

import { ApiError } from '../shared/api';
import { formatCents, sumCents } from '../shared/money';
import { storesWith, type Grant } from './nav';

type Requester = { request(method: string, path: string, body?: unknown): Promise<unknown> };
type Groups = readonly { id: string; locationIds: readonly string[] }[];

export type Basis = 'HOURS' | 'POINTS';
export type Rule = { id: string; locationId: string; basis: Basis; jobs: { jobId: string; name: string; points: number }[] };
export type Pool = {
  poolId: string | null; seq: number | null; locationId: string; date: string; policyId: string; basis: string; currency: string;
  tipsCents: number; refundedCents: number;
  members: { employeeId: string; displayName: string; seconds: number; weight: number; shareCents: number }[];
  skipped: { employeeId: string; displayName: string; reason: string }[];
  warnings: string[];
};

export function canManageTips(grants: readonly Grant[], groups: Groups, locationId: string): boolean {
  return storesWith('TIPS_MANAGE', grants, [{ id: locationId }], groups).length === 1;
}

/** The server needs points 1..1000 for every job, even on HOURS where it ignores them, so HOURS sends 1. */
export function ruleBody(basis: Basis, picks: readonly { jobId: string; points: string }[]): { body: Record<string, unknown> } | { error: string } {
  if (picks.length === 0) return { error: 'Pick at least one job that shares tips' };
  const jobs: { jobId: string; points: number }[] = [];
  for (const p of picks) {
    if (basis === 'HOURS') {
      jobs.push({ jobId: p.jobId, points: 1 });
      continue;
    }
    const points = /^\d{1,4}$/.test(p.points.trim()) ? Number(p.points.trim()) : 0;
    if (points < 1 || points > 1000) return { error: 'Points must be a whole number from 1 to 1000' };
    jobs.push({ jobId: p.jobId, points });
  }
  return { body: { basis, jobs } };
}

/** The saved rule's jobs as form picks, dropping any the page cannot show (an archived job), so a save never re-sends one unseen. */
export function rulePicks(rule: Rule | null, shown: readonly { jobId: string }[]): Record<string, string> {
  const ids = new Set(shown.map((j) => j.jobId));
  return Object.fromEntries((rule?.jobs ?? []).filter((j) => ids.has(j.jobId)).map((j) => [j.jobId, String(j.points)]));
}

/** Null when the store has no rule yet (the server answers 404). */
export async function loadRule(api: Requester, locationId: string): Promise<Rule | null> {
  try {
    return (await api.request('GET', `/admin/tip-policy?location=${encodeURIComponent(locationId)}`)) as Rule;
  } catch (e) {
    if (e instanceof ApiError && e.status === 404) return null;
    throw e;
  }
}

/** Close exactly what was previewed: a rule changed since is refused by the server. */
export function closeBody(p: Pool): { locationId: string; date: string; policyId: string } {
  return { locationId: p.locationId, date: p.date, policyId: p.policyId };
}

export function poolSummary(p: Pool): { total: string; people: number; balanced: boolean } {
  const shared = sumCents(p.members.map((m) => m.shareCents));
  return { total: formatCents(p.tipsCents, p.currency), people: p.members.length, balanced: p.members.length === 0 || shared === p.tipsCents };
}

export function ruleError(e: unknown): string | null {
  if (e instanceof ApiError && e.status === 422) {
    return 'A manager, supervisor, kitchen or untipped job cannot be in this pool, and points must be 1 to 1000.';
  }
  return null;
}

export function closeError(e: unknown): string | null {
  if (e instanceof ApiError && e.status === 409) {
    return 'The day cannot close yet: it is not over, someone is clocked in or needs review, or the rule changed. Preview again.';
  }
  return null;
}

/** Today and yesterday in the store's zone; yesterday is the usual day to close. */
export function tipDay(now: Date, zone: string): { today: string; yesterday: string } {
  const p: Record<string, string> = {};
  for (const x of new Intl.DateTimeFormat('en-US', { timeZone: zone, year: 'numeric', month: '2-digit', day: '2-digit' }).formatToParts(now)) p[x.type] = x.value;
  const today = `${p.year}-${p.month}-${p.day}`;
  const y = new Date(Date.UTC(Number(p.year), Number(p.month) - 1, Number(p.day) - 1)).toISOString().slice(0, 10);
  return { today, yesterday: y };
}
