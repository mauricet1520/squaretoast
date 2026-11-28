import type { CourseState } from '../shared/course';

export type TaskState = 'WAITING' | 'COOKING' | 'DONE';

/** K3: a line's work at one station. The cloud sends these; the LAN hub does not yet (K2b). */
export type StationTask = { stationId: string; station: string; state: TaskState };

export type TicketLine = {
  lineId: string;
  name: string;
  qty: number;
  station: string | null;
  modifiers: string[];
  tasks?: StationTask[];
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
};

export type Board = { lastSeq: number; tickets: ReadonlyMap<string, Ticket> };

const ON_BOARD: ReadonlySet<CourseState> = new Set(['FIRED', 'READY']);

export function emptyBoard(): Board {
  return { lastSeq: 0, tickets: new Map() };
}

export function fromSnapshot(tickets: readonly Ticket[], seq: number): Board {
  return { lastSeq: seq, tickets: new Map(tickets.filter((t) => ON_BOARD.has(t.state)).map((t) => [t.courseId, t])) };
}

/** Applies a stream event. Replays and duplicates (seq at or below what the board has) change nothing. */
export function applyEvent(board: Board, seq: number, ticket: Ticket): Board {
  if (seq <= board.lastSeq) {
    return board;
  }
  const tickets = new Map(board.tickets); // a Map keeps first-insertion order when a key is updated
  if (ON_BOARD.has(ticket.state)) {
    tickets.set(ticket.courseId, ticket);
  } else {
    tickets.delete(ticket.courseId);
  }
  return { lastSeq: seq, tickets };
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

/** Expo's view: one chip per station with work on the ticket, in the order the server lists them. */
export function stationChips(t: Ticket): { station: string; done: boolean }[] {
  const done = new Map<string, boolean>();
  for (const k of t.lines.flatMap((l) => l.tasks ?? [])) {
    done.set(k.station, (done.get(k.station) ?? true) && k.state === 'DONE');
  }
  return [...done].map(([station, d]) => ({ station, done: d }));
}
