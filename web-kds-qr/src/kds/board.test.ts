import { describe, expect, it } from 'vitest';
import { applyEvent, emptyBoard, fromSnapshot, sortForBoard, stationChips, stationWork, ticketsFor, type TaskState, type Ticket } from './board';
import type { AgeBand } from './timers';

const ticket = (courseId: string, state: Ticket['state'], stations: (string | null)[] = ['Grill']): Ticket => ({
  courseId,
  orderId: 'o-' + courseId,
  table: 'T4',
  courseNo: 1,
  state,
  firedAt: null,
  lines: stations.map((station, i) => ({ lineId: `${courseId}-${i}`, name: 'Burger', qty: 1, station, modifiers: [] })),
});

describe('KDS board', () => {
  it('applies events in seq order and ignores anything older than what it has', () => {
    let b = applyEvent(emptyBoard(), 5, ticket('c1', 'FIRED'));
    b = applyEvent(b, 6, ticket('c1', 'READY'));
    b = applyEvent(b, 4, ticket('c1', 'FIRED')); // late duplicate from a replay
    b = applyEvent(b, 6, ticket('c1', 'FIRED')); // same seq again
    expect(b.lastSeq).toBe(6);
    expect(ticketsFor(b, null).map((t) => t.state)).toEqual(['READY']);
  });

  it('reverses a bump with recall', () => {
    let b = applyEvent(emptyBoard(), 1, ticket('c1', 'FIRED'));
    b = applyEvent(b, 2, ticket('c1', 'READY'));
    b = applyEvent(b, 3, ticket('c1', 'FIRED'));
    expect(ticketsFor(b, null)[0]?.state).toBe('FIRED');
  });

  it('drops courses the kitchen is done with or has not been sent', () => {
    let b = applyEvent(emptyBoard(), 1, ticket('c1', 'FIRED'));
    b = applyEvent(b, 2, ticket('c2', 'FIRED'));
    b = applyEvent(b, 3, ticket('c1', 'SERVED'));
    b = applyEvent(b, 4, ticket('c2', 'HOLD')); // unfired
    expect(ticketsFor(b, null)).toEqual([]);
  });

  it('keeps tickets in the order they first reached the kitchen', () => {
    let b = applyEvent(emptyBoard(), 1, ticket('c1', 'FIRED'));
    b = applyEvent(b, 2, ticket('c2', 'FIRED'));
    b = applyEvent(b, 3, ticket('c1', 'READY'));
    expect(ticketsFor(b, null).map((t) => t.courseId)).toEqual(['c1', 'c2']);
  });

  it('filters by station, showing only that station\'s lines', () => {
    const b = fromSnapshot([ticket('c1', 'FIRED', ['Grill', 'Fry']), ticket('c2', 'FIRED', ['Fry']), ticket('c3', 'FIRED', [null])], 9);
    const grill = ticketsFor(b, 'Grill');
    expect(grill.map((t) => t.courseId)).toEqual(['c1']);
    expect(grill[0]?.lines.map((l) => l.station)).toEqual(['Grill']);
    expect(ticketsFor(b, null)).toHaveLength(3);
    expect(b.lastSeq).toBe(9);
  });
});

describe('held courses (K5b)', () => {
  it('keeps held courses apart from the tickets', () => {
    const b = fromSnapshot([ticket('c1', 'FIRED')], 3, [ticket('c2', 'HOLD'), ticket('c3', 'FIRED')]);
    expect(ticketsFor(b, null).map((t) => t.courseId)).toEqual(['c1']);
    expect([...b.held.keys()]).toEqual(['c2']); // only HOLD belongs in the held list
    expect(emptyBoard().held.size).toBe(0);
  });

  it('moves a course between held and the tickets as it is fired, held again, or served', () => {
    let b = applyEvent(emptyBoard(), 1, ticket('c1', 'HOLD'));
    expect(b.held.has('c1')).toBe(true);
    expect(ticketsFor(b, null)).toEqual([]);
    b = applyEvent(b, 2, ticket('c1', 'FIRED'));
    expect(b.held.has('c1')).toBe(false);
    expect(ticketsFor(b, null)).toHaveLength(1);
    b = applyEvent(b, 3, ticket('c1', 'HOLD')); // unfired
    expect(b.held.has('c1')).toBe(true);
    expect(ticketsFor(b, null)).toEqual([]);
    b = applyEvent(b, 4, ticket('c1', 'SERVED'));
    expect(b.held.size).toBe(0);
    b = applyEvent(b, 3, ticket('c9', 'HOLD')); // a replay changes nothing
    expect(b.held.size).toBe(0);
  });
});

describe('stations and expo (K3)', () => {
  const burger = (grill: TaskState, pass: TaskState): Ticket => ({
    courseId: 'c1', orderId: 'o1', table: 'T4', courseNo: 1, state: 'FIRED', firedAt: null,
    stationsDone: [grill, pass].filter((s) => s === 'DONE').length, stationsTotal: 2,
    lines: [
      { lineId: 'l1', name: 'Burger', qty: 1, station: 'Grill', modifiers: [],
        tasks: [{ stationId: 's-grill', station: 'Grill', state: grill }, { stationId: 's-pass', station: 'Pass', state: pass }] },
      { lineId: 'l2', name: 'Fries', qty: 1, station: null, modifiers: [], tasks: [] },
    ],
  });

  it('shows a line on every station it has work at, not only its first station', () => {
    const b = fromSnapshot([burger('COOKING', 'COOKING')], 1);
    expect(ticketsFor(b, 'Pass')[0]?.lines.map((l) => l.name)).toEqual(['Burger']);
    expect(ticketsFor(b, 'Grill')[0]?.lines.map((l) => l.name)).toEqual(['Burger']);
    expect(ticketsFor(b, null)[0]?.lines).toHaveLength(2); // expo sees every line
  });

  it("knows the screen's station: its id, and whether to offer Bump or Recall", () => {
    expect(stationWork(burger('COOKING', 'DONE'), 'Grill')).toEqual({ stationId: 's-grill', action: 'BUMP' });
    expect(stationWork(burger('COOKING', 'DONE'), 'Pass')).toEqual({ stationId: 's-pass', action: 'RECALL' });
    expect(stationWork(burger('WAITING', 'WAITING'), 'Grill')).toBeNull(); // held: nothing to do yet
    expect(stationWork(burger('COOKING', 'COOKING'), 'Fry')).toBeNull();
    expect(stationWork(burger('COOKING', 'COOKING'), null)).toBeNull(); // expo uses the course buttons
  });

  it('gives expo one chip per station with work on the ticket, done or not', () => {
    expect(stationChips(burger('DONE', 'COOKING'))).toEqual([
      { station: 'Grill', done: true },
      { station: 'Pass', done: false },
    ]);
    expect(stationChips({ ...burger('DONE', 'DONE'), lines: [] })).toEqual([]);
  });
});

describe('allergens and priority (K4)', () => {
  const sesame = { code: 'SESAME', label: 'Sesame' };
  const flagged = (courseId: string, priority: 'NORMAL' | 'RUSH' | 'VIP'): Ticket => ({
    ...ticket(courseId, 'FIRED', ['Grill', 'Cold']),
    priority,
    allergens: [sesame],
  });

  it('keeps the ticket allergens on a station screen even when the allergic line is another station\'s', () => {
    const t = flagged('c1', 'NORMAL');
    const withAllergyOnCold: Ticket = {
      ...t,
      lines: t.lines.map((l) => (l.station === 'Cold' ? { ...l, allergens: [sesame], note: 'no seeds at all' } : l)),
    };
    const grill = ticketsFor(fromSnapshot([withAllergyOnCold], 1), 'Grill')[0];
    expect(grill?.lines.map((l) => l.station)).toEqual(['Grill']);
    expect(grill?.allergens).toEqual([sesame]);
    const cold = ticketsFor(fromSnapshot([withAllergyOnCold], 1), 'Cold')[0];
    expect(cold?.lines[0]?.allergens).toEqual([sesame]);
    expect(cold?.lines[0]?.note).toBe('no seeds at all');
  });

  it('puts RUSH and VIP first within an age band, keeps late first, and otherwise keeps fire order', () => {
    const tickets = [flagged('ok-normal', 'NORMAL'), flagged('ok-vip', 'VIP'), flagged('late-normal', 'NORMAL'),
      flagged('warn-rush', 'RUSH'), flagged('ok-rush', 'RUSH'), flagged('warn-normal', 'NORMAL'), ticket('ok-old', 'FIRED')];
    const band = (t: Ticket): AgeBand => (t.courseId.startsWith('late') ? 'late' : t.courseId.startsWith('warn') ? 'warn' : 'ok');
    expect(sortForBoard(tickets, band).map((t) => t.courseId)).toEqual(
      ['late-normal', 'warn-rush', 'warn-normal', 'ok-vip', 'ok-rush', 'ok-normal', 'ok-old']);
    expect(tickets[0]?.courseId).toBe('ok-normal'); // the input is not reordered in place
  });
});
