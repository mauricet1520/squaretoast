import { describe, expect, it } from 'vitest';
import { allDay } from './allday';
import { applyEvent, emptyBoard, fromSnapshot, type TaskState, type Ticket, type TicketLine } from './board';

let n = 0;
const line = (name: string, qty: number, station: string | null, opts: { modifiers?: string[]; task?: TaskState } = {}): TicketLine => ({
  lineId: `l${++n}`,
  name,
  qty,
  station,
  modifiers: opts.modifiers ?? [],
  ...(opts.task !== undefined && station !== null ? { tasks: [{ stationId: `s-${station}`, station, state: opts.task }] } : {}),
});

const ticket = (courseId: string, state: Ticket['state'], lines: TicketLine[]): Ticket => ({
  courseId, orderId: 'o-' + courseId, table: 'T1', courseNo: 1, state, firedAt: null, lines,
});

const counts = (rows: { name: string; modifiers: string[]; qty: number }[]) =>
  rows.map((r) => `${r.qty} ${r.name}${r.modifiers.length > 0 ? ' (' + r.modifiers.join(', ') + ')' : ''}`);

describe('K5 all-day counts', () => {
  it('adds up what is still cooking, most first, and leaves out ready courses', () => {
    const b = fromSnapshot([
      ticket('c1', 'FIRED', [line('Burger', 2, 'Grill'), line('Fries', 1, 'Fry')]),
      ticket('c2', 'FIRED', [line('Burger', 1, 'Grill'), line('Fries', 2, 'Fry'), line('Salad', 1, 'Cold')]),
      ticket('c3', 'READY', [line('Burger', 5, 'Grill')]),
    ], 1);
    expect(counts(allDay(b, null, 'item'))).toEqual(['3 Burger', '3 Fries', '1 Salad']);
  });

  it('on a station screen counts only that station, and not the work it already bumped', () => {
    const b = fromSnapshot([
      ticket('c1', 'FIRED', [line('Burger', 2, 'Grill', { task: 'DONE' }), line('Fries', 1, 'Fry', { task: 'COOKING' })]),
      ticket('c2', 'FIRED', [line('Burger', 1, 'Grill', { task: 'COOKING' }), line('Fries', 4, 'Fry', { task: 'COOKING' })]),
    ], 1);
    expect(counts(allDay(b, 'Grill', 'item'))).toEqual(['1 Burger']);
    expect(counts(allDay(b, 'Fry', 'item'))).toEqual(['5 Fries']);
  });

  it('on expo leaves out lines every station has finished, but keeps lines with no station work', () => {
    const b = fromSnapshot([
      ticket('c1', 'FIRED', [line('Burger', 2, 'Grill', { task: 'DONE' }), line('Soup', 1, null), line('Fries', 1, 'Fry', { task: 'WAITING' })]),
    ], 1);
    expect(counts(allDay(b, null, 'item'))).toEqual(['1 Fries', '1 Soup']);
  });

  it('can split by modifiers, whatever order they were picked in', () => {
    const b = fromSnapshot([
      ticket('c1', 'FIRED', [line('Burger', 1, 'Grill', { modifiers: ['No bun', 'Rare'] }), line('Burger', 2, 'Grill')]),
      ticket('c2', 'FIRED', [line('Burger', 1, 'Grill', { modifiers: ['Rare', 'No bun'] })]),
    ], 1);
    expect(counts(allDay(b, null, 'item'))).toEqual(['4 Burger']);
    expect(counts(allDay(b, null, 'itemModifiers'))).toEqual(['2 Burger', '2 Burger (No bun, Rare)']);
  });

  it('follows the stream: a served course drops out without a refetch', () => {
    let b = applyEvent(emptyBoard(), 1, ticket('c1', 'FIRED', [line('Burger', 2, 'Grill')]));
    b = applyEvent(b, 2, ticket('c2', 'FIRED', [line('Burger', 1, 'Grill')]));
    expect(counts(allDay(b, null, 'item'))).toEqual(['3 Burger']);
    b = applyEvent(b, 3, ticket('c1', 'SERVED', [line('Burger', 2, 'Grill')]));
    expect(counts(allDay(b, null, 'item'))).toEqual(['1 Burger']);
  });

  it('is empty for an empty board', () => {
    expect(allDay(emptyBoard(), null, 'item')).toEqual([]);
  });
});
