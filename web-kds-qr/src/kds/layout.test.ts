import { describe, expect, it } from 'vitest';
import type { TicketLine } from './board';
import { DEFAULT_DISPLAY, lineRows, parseDisplay, railRows, splitTicket } from './layout';

const line = (id: string, extra: Partial<TicketLine> = {}): TicketLine =>
  ({ lineId: id, name: id, qty: 1, station: null, modifiers: [], ...extra });
const ids = (parts: TicketLine[][]) => parts.map((p) => p.map((l) => l.lineId));

describe('lineRows (how tall a line is on the rail)', () => {
  it('counts the name, then one row each for modifiers, note and allergens', () => {
    expect(lineRows(line('a'))).toBe(1);
    expect(lineRows(line('a', { modifiers: ['No onion'] }))).toBe(2);
    expect(lineRows(line('a', { note: 'well done', allergens: [{ code: 'NUT', label: 'Nuts' }] }))).toBe(3);
    expect(lineRows(line('a', { note: null, allergens: [] }))).toBe(1);
  });
});

describe('splitTicket (a tall ticket continues in the next rail column)', () => {
  it('keeps a short ticket in one part', () => {
    expect(ids(splitTicket({ lines: [line('a'), line('b')] }, 5))).toEqual([['a', 'b']]);
  });

  it('starts a new part when the next line does not fit', () => {
    const lines = [line('a'), line('b'), line('c'), line('d'), line('e')];
    expect(ids(splitTicket({ lines }, 2))).toEqual([['a', 'b'], ['c', 'd'], ['e']]);
  });

  it('never splits one line: its modifiers and note stay with its name', () => {
    const lines = [line('a'), line('b', { modifiers: ['x'], note: 'n' })];
    expect(ids(splitTicket({ lines }, 3))).toEqual([['a'], ['b']]);
  });

  it('keeps the ticket allergen row in the first part, so it takes a row there', () => {
    const allergens = [{ code: 'NUT', label: 'Nuts' }];
    expect(ids(splitTicket({ allergens, lines: [line('a'), line('b'), line('c')] }, 2))).toEqual([['a'], ['b', 'c']]);
  });

  it('gives a line taller than a whole column a part of its own instead of looping', () => {
    const tall = line('t', { modifiers: ['x'], note: 'n', allergens: [{ code: 'NUT', label: 'Nuts' }] });
    expect(ids(splitTicket({ lines: [line('a'), tall, line('b')] }, 2))).toEqual([['a'], ['t'], ['b']]);
  });

  // Audit: the allergen row alone used to make an empty first card, with the line pushed to a second column.
  it('never leaves the first part empty when its first line is tall', () => {
    const allergens = [{ code: 'NUT', label: 'Nuts' }];
    const tall = line('t', { modifiers: ['x'], note: 'n' });
    expect(ids(splitTicket({ allergens, lines: [tall, line('b')] }, 3))).toEqual([['t'], ['b']]);
  });

  it('gives an empty ticket one empty part, so its header and Bump still show', () => {
    expect(splitTicket({ lines: [] }, 4)).toEqual([[]]);
  });
});

describe('railRows (rows that fit a rail column)', () => {
  it('fits fewer rows as density grows and never fewer than 3', () => {
    expect(railRows(1080, 'S')).toBeGreaterThan(railRows(1080, 'M'));
    expect(railRows(1080, 'M')).toBeGreaterThan(railRows(1080, 'L'));
    expect(railRows(2160, 'M')).toBeGreaterThan(railRows(1080, 'M'));
    expect(railRows(100, 'L')).toBe(3);
  });
});

describe('parseDisplay (server settings, read defensively)', () => {
  it('takes known values and falls back to the defaults for anything else', () => {
    expect(parseDisplay({ layout: 'RAIL', density: 'L', highContrast: true, version: 3 }))
      .toEqual({ layout: 'RAIL', density: 'L', highContrast: true, version: 3 });
    expect(parseDisplay({ layout: 'TILES', density: 9, highContrast: 'yes' })).toEqual(DEFAULT_DISPLAY);
    expect(parseDisplay(null)).toEqual(DEFAULT_DISPLAY);
  });
});
