import type { CourseState } from '../shared/course';
import type { Ticket, TicketLine } from './board';

/** A `course` event from the Android LAN hub: the cloud ticket shape plus hubSeq and the hub's clock (K2a). */
export type HubEvent = {
  hubSeq: number;
  at?: string;
  courseId: string;
  orderId?: string;
  table?: string | null;
  courseNo?: number;
  /** Parsed JSON, so any string; an unknown state is treated as HOLD, which keeps it off the board. */
  state: string;
  firedAt?: string | null;
  lines?: { lineId: string; name: string; qty: number; station?: string | null; modifiers?: string[] }[];
};

/**
 * True the first time this screen sees a course fired. A reconnect replays every ticket (the hub sends a snapshot,
 * and the board is rebuilt), so "not on the board yet" would ring the bell for the whole line again.
 */
export function firstFire(rung: Set<string>, t: Ticket): boolean {
  if (t.state !== 'FIRED' || rung.has(t.courseId)) {
    return false;
  }
  rung.add(t.courseId);
  return true;
}

const STATES: ReadonlySet<string> = new Set<CourseState>(['HOLD', 'FIRED', 'READY', 'SERVED']);

/** The ticket to show, and the hub's time for clock skew. Fields an older hub leaves out get safe defaults. */
export function fromHubEvent(e: HubEvent): { ticket: Ticket; hubTime: string | null } {
  const lines: TicketLine[] = (e.lines ?? []).map((l) => ({
    lineId: l.lineId,
    name: l.name,
    qty: l.qty,
    station: l.station ?? null,
    modifiers: l.modifiers ?? [],
  }));
  return {
    ticket: {
      courseId: e.courseId,
      orderId: e.orderId ?? '',
      table: e.table ?? null,
      courseNo: e.courseNo ?? 0,
      state: STATES.has(e.state) ? (e.state as CourseState) : 'HOLD',
      firedAt: e.firedAt ?? null,
      lines,
    },
    hubTime: e.at ?? null,
  };
}
