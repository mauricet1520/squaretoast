import { describe, expect, it } from 'vitest';
import { ageBand, ageSeconds, DEFAULT_TIMERS, formatAge, newlyLate, policyFor, skewMs, type KdsSettings } from './timers';

const settings: KdsSettings = {
  warnAfterSeconds: 300,
  lateAfterSeconds: 600,
  stations: [{ station: 'Grill', warnAfterSeconds: 120, lateAfterSeconds: 240 }],
};

describe('KDS ticket timers (K1)', () => {
  it('measures age from the server fire time, corrected by the clock skew', () => {
    const fired = '2026-11-27T20:00:00Z';
    const serverNow = Date.parse('2026-11-27T20:05:30Z');
    // The screen's clock runs 40 s fast.
    const skew = skewMs('2026-11-27T20:05:30Z', serverNow + 40_000);
    expect(skew).toBe(40_000);
    expect(ageSeconds(fired, serverNow + 40_000, skew)).toBe(330);
  });

  it('never shows a negative age and has no age without a fire time', () => {
    expect(ageSeconds('2026-11-27T20:00:10Z', Date.parse('2026-11-27T20:00:00Z'), 0)).toBe(0);
    expect(ageSeconds(null, Date.now(), 0)).toBeNull();
  });

  it('is ok before the warn time, warn from it, late from the late time', () => {
    const p = { warnAfterSeconds: 300, lateAfterSeconds: 600 };
    expect(ageBand(299, p)).toBe('ok');
    expect(ageBand(300, p)).toBe('warn');
    expect(ageBand(599, p)).toBe('warn');
    expect(ageBand(600, p)).toBe('late');
    expect(ageBand(null, p)).toBe('ok');
  });

  it("uses the station's own timers when the screen shows one station, else the location's", () => {
    expect(policyFor(settings, 'Grill')).toEqual({ warnAfterSeconds: 120, lateAfterSeconds: 240 });
    expect(policyFor(settings, 'Fryer')).toEqual({ warnAfterSeconds: 300, lateAfterSeconds: 600 });
    expect(policyFor(settings, null)).toEqual({ warnAfterSeconds: 300, lateAfterSeconds: 600 });
    expect(policyFor(null, null)).toEqual(DEFAULT_TIMERS);
    expect(DEFAULT_TIMERS).toEqual({ warnAfterSeconds: 480, lateAfterSeconds: 900 });
  });

  it('formats age as m:ss, and h:mm:ss past an hour', () => {
    expect(formatAge(0)).toBe('0:00');
    expect(formatAge(65)).toBe('1:05');
    expect(formatAge(3599)).toBe('59:59');
    expect(formatAge(3725)).toBe('1:02:05');
  });

  it('reports a ticket as newly late only once, when it crosses into late', () => {
    const before = new Map([['c1', 'warn'], ['c2', 'late'], ['c3', 'ok']] as const);
    const after = new Map([['c1', 'late'], ['c2', 'late'], ['c3', 'warn'], ['c4', 'late']] as const);
    // c4 is new to the board and already late (e.g. after a reconnect): the new-ticket bell covers it.
    expect(newlyLate(before, after)).toEqual(['c1']);
    expect(newlyLate(after, after)).toEqual([]);
  });
});
