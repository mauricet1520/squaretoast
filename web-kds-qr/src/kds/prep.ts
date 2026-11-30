import type { TicketLine } from './board';

/**
 * K8: when a waiting item on this screen starts by prep time: its task at this station, or on expo (station null)
 * the earliest of its waiting tasks. Null once it is cooking, or when it has no start time.
 */
export function lineStartsAt(l: TicketLine, station: string | null): string | null {
  const times = (l.tasks ?? [])
    .filter((k) => k.state === 'WAITING' && k.startsAt != null && (station === null || k.station === station))
    .map((k) => k.startsAt as string)
    .sort((a, b) => Date.parse(a) - Date.parse(b));
  return times[0] ?? null;
}

/**
 * K8: whether to dim the item as not started. At a station: its own task is waiting. On expo: every task is
 * waiting; one station already cooking means the item is under way.
 */
export function lineWaiting(l: TicketLine, station: string | null): boolean {
  const mine = (l.tasks ?? []).filter((k) => station === null || k.station === station);
  return mine.length > 0 && mine.every((k) => k.state === 'WAITING');
}

/** Whole seconds until {@code startsAtIso} on the server's clock, rounded up (never 0 while still waiting), floored at 0. */
export function startsIn(startsAtIso: string, clientNowMs: number, skew: number): number {
  return Math.max(0, Math.ceil((Date.parse(startsAtIso) - (clientNowMs - skew)) / 1000));
}
