import type { Board, TicketLine } from './board';

export type AllDayGroup = 'item' | 'itemModifiers';
/** `qty` is fired and still cooking; `held` (K5b) is on held courses, coming next. */
export type AllDayRow = { key: string; name: string; modifiers: string[]; qty: number; held: number };

/** Whether this line is still work for the screen: its station's task, or any station's on expo, is not done. */
function stillCooking(l: TicketLine, station: string | null): boolean {
  const tasks = l.tasks ?? [];
  if (station === null) {
    return tasks.length === 0 || tasks.some((k) => k.state !== 'DONE');
  }
  const mine = tasks.filter((k) => k.station === station);
  if (mine.length > 0) {
    return mine.some((k) => k.state !== 'DONE');
  }
  return l.station === station;
}

/**
 * K5a: how many of each item are fired and still to cook, for one station (or expo when null). A pure function of
 * the board, so every stream event updates it. Most first, then by name, then plain before modified.
 */
export function allDay(board: Board, station: string | null, groupBy: AllDayGroup): AllDayRow[] {
  const rows = new Map<string, AllDayRow>();
  const add = (l: TicketLine, field: 'qty' | 'held') => {
    if (l.qty <= 0 || !stillCooking(l, station)) return;
    const modifiers = groupBy === 'itemModifiers' ? [...l.modifiers].sort() : [];
    const key = JSON.stringify([l.name, modifiers]);
    let row = rows.get(key);
    if (row === undefined) {
      row = { key, name: l.name, modifiers, qty: 0, held: 0 };
      rows.set(key, row);
    }
    row[field] += l.qty;
  };
  for (const t of board.tickets.values()) {
    if (t.state === 'FIRED') t.lines.forEach((l) => add(l, 'qty'));
  }
  for (const t of board.held.values()) {
    t.lines.forEach((l) => add(l, 'held'));
  }
  return [...rows.values()].sort((a, b) => b.qty - a.qty || b.held - a.held || a.name.localeCompare(b.name)
    || a.modifiers.join('\u0000').localeCompare(b.modifiers.join('\u0000')));
}
