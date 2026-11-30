import { describe, expect, it } from 'vitest';
import type { TicketLine } from './board';
import { lineStartsAt, lineWaiting, startsIn } from './prep';

const task = (station: string, state: 'WAITING' | 'COOKING' | 'DONE', startsAt: string | null = null) =>
  ({ stationId: 'id-' + station, station, state, startsAt });
const line = (tasks: ReturnType<typeof task>[]): TicketLine =>
  ({ lineId: 'l1', name: 'Salad', qty: 1, station: null, modifiers: [], tasks });

describe('lineStartsAt (K8: when a waiting item starts)', () => {
  it('is the waiting task time at this station, or the earliest one on expo', () => {
    const l = line([task('Cold', 'WAITING', '2026-11-30T18:06:00Z'), task('Pass', 'WAITING', '2026-11-30T18:04:00Z')]);
    expect(lineStartsAt(l, 'Cold')).toBe('2026-11-30T18:06:00Z');
    expect(lineStartsAt(l, null)).toBe('2026-11-30T18:04:00Z');
  });

  it('is null once cooking, with no start time, or for a station with no work on the line', () => {
    expect(lineStartsAt(line([task('Cold', 'COOKING')]), 'Cold')).toBeNull();
    expect(lineStartsAt(line([task('Cold', 'WAITING', null)]), 'Cold')).toBeNull();
    expect(lineStartsAt(line([task('Cold', 'WAITING', '2026-11-30T18:06:00Z')]), 'Grill')).toBeNull();
    expect(lineStartsAt({ lineId: 'l', name: 'x', qty: 1, station: null, modifiers: [] }, null)).toBeNull();
  });
});

// Audit: on expo a line with one station cooking and one still waiting is not "waiting" (it is being cooked).
describe('lineWaiting (dim the item only when nothing of it is cooking yet)', () => {
  it('at a station: its own task is waiting', () => {
    const l = line([task('Cold', 'WAITING', '2026-11-30T18:06:00Z'), task('Grill', 'COOKING')]);
    expect(lineWaiting(l, 'Cold')).toBe(true);
    expect(lineWaiting(l, 'Grill')).toBe(false);
  });

  it('on expo: only when every task is waiting', () => {
    expect(lineWaiting(line([task('Cold', 'WAITING', '2026-11-30T18:06:00Z'), task('Grill', 'COOKING')]), null)).toBe(false);
    expect(lineWaiting(line([task('Cold', 'WAITING', '2026-11-30T18:06:00Z'), task('Grill', 'WAITING', 'x')]), null)).toBe(true);
    expect(lineWaiting({ lineId: 'l', name: 'x', qty: 1, station: null, modifiers: [] }, null)).toBe(false);
  });
});

describe('startsIn (seconds left, on the server clock)', () => {
  const at = Date.parse('2026-11-30T18:06:00Z');
  it('counts down using the skew-corrected clock and never goes below zero', () => {
    expect(startsIn('2026-11-30T18:06:00Z', at - 130_000, 0)).toBe(130);
    expect(startsIn('2026-11-30T18:06:00Z', at - 130_000 + 5_000, 5_000)).toBe(130); // screen 5 s fast
    expect(startsIn('2026-11-30T18:06:00Z', at + 3_000, 0)).toBe(0);
  });

  it('rounds up so it never shows 0:00 while still waiting', () => {
    expect(startsIn('2026-11-30T18:06:00Z', at - 400, 0)).toBe(1);
  });
});
