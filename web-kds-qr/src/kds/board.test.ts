import { describe, expect, it } from 'vitest';
import { applyEvent, emptyBoard, fromSnapshot, stationChips, stationWork, ticketsFor, type TaskState, type Ticket } from './board';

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
