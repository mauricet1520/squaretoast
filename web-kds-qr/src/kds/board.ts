import type { CourseState } from '../shared/course';
import type { AgeBand } from './timers';

export type TaskState = 'WAITING' | 'COOKING' | 'DONE';

/** K3: a line's work at one station. The cloud sends these; the LAN hub does not yet (K2b). */
export type StationTask = {
  stationId: string; station: string; state: TaskState;
  /** K8: when a WAITING task starts by prep time (server ISO time); absent from older servers and the hub. */
  startsAt?: string | null;
};

/** K4: one of the seeded allergens (code is stable, label is for people). */
export type Allergen = { code: string; label: string };
export type Highlight = 'NONE' | 'BOLD' | 'RED' | 'BLUE';
export type LineOption = { name: string; highlight: Highlight };
export type Priority = 'NORMAL' | 'RUSH' | 'VIP';

export type TicketLine = {
  lineId: string;
  name: string;
  qty: number;
  station: string | null;
  modifiers: string[];
  tasks?: StationTask[];
  /** K4 fields; the LAN hub does not send them yet (K2b). */
  note?: string | null;
  allergens?: Allergen[];
  options?: LineOption[];
};

/** One fired course as the kitchen sees it; every `course` event carries the whole ticket. */
export type Ticket = {
  courseId: string;
  orderId: string;
  table: string | null;
  courseNo: number;
  state: CourseState;
  /** Server time the course first reached the kitchen (ISO-8601); null when unknown, e.g. on the LAN hub. */
  firedAt: string | null;
  lines: TicketLine[];
  /** K3: stations with work on this course, and how many have finished it. */
  stationsDone?: number;
  stationsTotal?: number;
  /** K4: rush/VIP, and every allergen on the course (kept when station filtering drops lines). */
  priority?: Priority;
  allergens?: Allergen[];
};

/** K5b: `held` keeps HOLD courses apart; they never render as tickets, only in the all-day counts. */
export type Board = { lastSeq: number; tickets: ReadonlyMap<string, Ticket>; held: ReadonlyMap<string, Ticket> };

const ON_BOARD: ReadonlySet<CourseState> = new Set(['FIRED', 'READY']);

export function emptyBoard(): Board {
  return { lastSeq: 0, tickets: new Map(), held: new Map() };
}

export function fromSnapshot(tickets: readonly Ticket[], seq: number, held: readonly Ticket[] = []): Board {
  return {
    lastSeq: seq,
    tickets: new Map(tickets.filter((t) => ON_BOARD.has(t.state)).map((t) => [t.courseId, t])),
    held: new Map(held.filter((t) => t.state === 'HOLD').map((t) => [t.courseId, t])),
  };
}

/** Applies a stream event. Replays and duplicates (seq at or below what the board has) change nothing. */
export function applyEvent(board: Board, seq: number, ticket: Ticket): Board {
  if (seq <= board.lastSeq) {
    return board;
  }
  const tickets = new Map(board.tickets); // a Map keeps first-insertion order when a key is updated
  const held = new Map(board.held);
  if (ON_BOARD.has(ticket.state)) {
    tickets.set(ticket.courseId, ticket);
  } else {
    tickets.delete(ticket.courseId);
  }
  if (ticket.state === 'HOLD') {
    held.set(ticket.courseId, ticket);
  } else {
    held.delete(ticket.courseId);
  }
  return { lastSeq: seq, tickets, held };
}

/** Tickets for one station (only that station's lines), or every ticket when station is null. */
export function ticketsFor(board: Board, station: string | null): Ticket[] {
  const all = [...board.tickets.values()];
  if (station === null) {
    return all;
  }
  return all
    .map((t) => ({ ...t, lines: t.lines.filter((l) => l.station === station || (l.tasks ?? []).some((k) => k.station === station)) }))
    .filter((t) => t.lines.length > 0);
}

function tasksAt(t: Ticket, station: string): StationTask[] {
  return t.lines.flatMap((l) => (l.tasks ?? []).filter((k) => k.station === station));
}

/**
 * What a station screen can do with this ticket: Bump while any of its work is cooking, Recall once all of it is
 * done. Null when the station has nothing here, the course is held, or the screen is expo (station null).
 */
export function stationWork(t: Ticket, station: string | null): { stationId: string; action: 'BUMP' | 'RECALL' } | null {
  if (station === null) {
    return null;
  }
  const mine = tasksAt(t, station);
  const first = mine[0];
  if (first === undefined) {
    return null;
  }
  if (mine.some((k) => k.state === 'COOKING')) {
    return { stationId: first.stationId, action: 'BUMP' };
  }
  return mine.every((k) => k.state === 'DONE') ? { stationId: first.stationId, action: 'RECALL' } : null;
}

const BAND_RANK: Record<AgeBand, number> = { late: 0, warn: 1, ok: 2 };

/**
 * K4: late tickets first, then warn, then ok; within a band RUSH and VIP before NORMAL; otherwise the order the
 * board already has (first fired first). Returns a new array.
 */
export function sortForBoard(tickets: readonly Ticket[], band: (t: Ticket) => AgeBand): Ticket[] {
  const urgent = (t: Ticket): number => (t.priority === 'RUSH' || t.priority === 'VIP' ? 0 : 1);
  return tickets
    .map((t, i) => ({ t, i, b: BAND_RANK[band(t)], u: urgent(t) }))
    .sort((x, y) => x.b - y.b || x.u - y.u || x.i - y.i)
    .map((x) => x.t);
}

/** Expo's view: one chip per station with work on the ticket, in the order the server lists them. */
export function stationChips(t: Ticket): { station: string; done: boolean }[] {
  const done = new Map<string, boolean>();
  for (const k of t.lines.flatMap((l) => l.tasks ?? [])) {
    done.set(k.station, (done.get(k.station) ?? true) && k.state === 'DONE');
  }
  return [...done].map(([station, d]) => ({ station, done: d }));
}
