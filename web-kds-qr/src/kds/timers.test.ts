import { describe, expect, it } from 'vitest';
import { ageBand, ageSeconds, DEFAULT_TIMERS, formatAge, lateBell, newlyLate, policyFor, skewMs, timersKey, type KdsSettings } from './timers';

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

  describe('late bell', () => {
    const warn = new Map([['c1', 'warn']] as const);
    const late = new Map([['c1', 'late']] as const);
    const defaults = timersKey(null, null);

    it('rings when time passing makes a ticket late under the same timers', () => {
      expect(lateBell({ key: defaults, bands: warn }, { key: defaults, bands: late })).toBe(true);
      expect(lateBell({ key: defaults, bands: late }, { key: defaults, bands: late })).toBe(false);
    });

    it('stays quiet when the location timers arrive and make a ticket late at once', () => {
      const loaded = timersKey(settings, null);
      expect(loaded).not.toBe(defaults);
      expect(lateBell({ key: defaults, bands: warn }, { key: loaded, bands: late })).toBe(false);
    });

    it('stays quiet when the screen switches to a station with shorter timers', () => {
      expect(lateBell({ key: timersKey(settings, null), bands: warn }, { key: timersKey(settings, 'Grill'), bands: late })).toBe(false);
    });

    it('treats two stations with the same timers as different screens', () => {
      const same: KdsSettings = { ...settings, stations: [{ station: 'Fryer', warnAfterSeconds: 300, lateAfterSeconds: 600 }] };
      expect(timersKey(same, 'Fryer')).not.toBe(timersKey(same, null));
    });
  });
});
