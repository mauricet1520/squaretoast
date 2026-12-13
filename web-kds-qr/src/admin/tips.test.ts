import { describe, expect, it } from 'vitest';
import { ApiError } from '../shared/api';
import type { Grant } from './nav';
import { canManageTips, closeBody, closeError, loadRule, poolSummary, ruleBody, ruleError, rulePicks, tipDay } from './tips';

const g = (scopeKind: Grant['scopeKind'], scopeId: string, ...permissions: string[]): Grant => ({ scopeKind, scopeId, permissions });

const preview = {
  poolId: null,
  seq: null,
  locationId: 'east',
  date: '2026-11-16',
  policyId: 'p1',
  basis: 'HOURS',
  currency: 'USD',
  tipsCents: 10001,
  refundedCents: 0,
  members: [
    { employeeId: 'a', displayName: 'Ana', seconds: 3600, weight: 3600, shareCents: 3334 },
    { employeeId: 'b', displayName: 'Bo', seconds: 7200, weight: 7200, shareCents: 6667 },
  ],
  skipped: [{ employeeId: 'c', displayName: 'Cy', reason: 'holds a manager or supervisor job here' }],
  warnings: [],
};

describe('Tips', () => {
  it('ruleSaveHiddenWithoutTipsManage', () => {
    const groups = [{ id: 'coast', locationIds: ['west'] }];
    expect(canManageTips([g('LOCATION', 'east', 'REPORTS_LABOR')], groups, 'east')).toBe(false);
    expect(canManageTips([g('LOCATION', 'east', 'TIPS_MANAGE')], groups, 'east')).toBe(true);
    expect(canManageTips([g('GROUP', 'coast', 'TIPS_MANAGE')], groups, 'west')).toBe(true);
    expect(canManageTips([g('GROUP', 'coast', 'TIPS_MANAGE')], groups, 'east')).toBe(false);
  });

  it('hoursBasisSendsPointsOne', () => {
    expect(ruleBody('HOURS', [{ jobId: 'j1', points: '' }, { jobId: 'j2', points: '7' }])).toEqual({
      body: { basis: 'HOURS', jobs: [{ jobId: 'j1', points: 1 }, { jobId: 'j2', points: 1 }] },
    });
    expect(ruleBody('POINTS', [{ jobId: 'j1', points: '10' }, { jobId: 'j2', points: '5' }])).toEqual({
      body: { basis: 'POINTS', jobs: [{ jobId: 'j1', points: 10 }, { jobId: 'j2', points: 5 }] },
    });
    expect(ruleBody('POINTS', [{ jobId: 'j1', points: '0' }])).toEqual({ error: 'Points must be a whole number from 1 to 1000' });
    expect(ruleBody('POINTS', [{ jobId: 'j1', points: '1001' }])).toEqual({ error: 'Points must be a whole number from 1 to 1000' });
    expect(ruleBody('POINTS', [{ jobId: 'j1', points: '2.5' }])).toEqual({ error: 'Points must be a whole number from 1 to 1000' });
    expect(ruleBody('HOURS', [])).toEqual({ error: 'Pick at least one job that shares tips' });
    expect(ruleError(new ApiError(422, null))).toBe('A manager, supervisor, kitchen or untipped job cannot be in this pool, and points must be 1 to 1000.');
  });

  it('noRuleShowsNoRuleYet', async () => {
    const missing = { async request(): Promise<unknown> { throw new ApiError(404, null); } };
    expect(await loadRule(missing, 'east')).toBeNull();
    const rule = { id: 'p1', locationId: 'east', basis: 'HOURS', jobs: [] };
    const paths: string[] = [];
    const found = { async request(_m: string, path: string): Promise<unknown> { paths.push(path); return rule; } };
    expect(await loadRule(found, 'east')).toEqual(rule);
    expect(paths).toEqual(['/admin/tip-policy?location=east']);
    const broken = { async request(): Promise<unknown> { throw new ApiError(500, null); } };
    await expect(loadRule(broken, 'east')).rejects.toBeInstanceOf(ApiError);
  });

  it('closeSendsPreviewedPolicyId', () => {
    expect(closeBody(preview)).toEqual({ locationId: 'east', date: '2026-11-16', policyId: 'p1' });
    expect(closeError(new ApiError(409, null))).toBe(
      'The day cannot close yet: it is not over, someone is clocked in or needs review, or the rule changed. Preview again.',
    );
  });

  it('sharesSumToTipsInCents', () => {
    expect(poolSummary(preview)).toEqual({ total: '$100.01', people: 2, balanced: true });
    const off = { ...preview, members: [{ ...preview.members[0]!, shareCents: 1 }] };
    expect(poolSummary(off).balanced).toBe(false);
    expect(poolSummary({ ...preview, members: [] })).toEqual({ total: '$100.01', people: 0, balanced: true });
  });

  it('skippedShownWithReason', () => {
    expect(preview.skipped.map((s) => `${s.displayName}: ${s.reason}`)).toEqual(['Cy: holds a manager or supervisor job here']);
  });

  it('dayUsesStoreZone', () => {
    // 03:00 UTC on the 17th is still the 16th in New York but already the 17th in Berlin.
    const now = new Date('2026-11-17T03:00:00Z');
    expect(tipDay(now, 'America/New_York')).toEqual({ today: '2026-11-16', yesterday: '2026-11-15' });
    expect(tipDay(now, 'Europe/Berlin')).toEqual({ today: '2026-11-17', yesterday: '2026-11-16' });
    expect(tipDay(new Date('2026-03-01T12:00:00Z'), 'America/New_York')).toEqual({ today: '2026-03-01', yesterday: '2026-02-28' });
  });
});

describe('Tips audit', () => {
  it('a saved rule keeps only jobs the page can show', () => {
    const rule = { id: 'p1', locationId: 'east', basis: 'POINTS' as const, jobs: [{ jobId: 'srv', name: 'Server', points: 3 }, { jobId: 'old', name: 'Old', points: 2 }] };
    expect(rulePicks(rule, [{ jobId: 'srv' }])).toEqual({ srv: '3' });
    expect(rulePicks(null, [{ jobId: 'srv' }])).toEqual({});
  });
});
