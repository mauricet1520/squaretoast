// Ticket timers and colour bands (K1). Ages come from the server's fire time; the screen's clock is only
// trusted after correcting it by the skew measured against the server at snapshot time.

export type Timers = { warnAfterSeconds: number; lateAfterSeconds: number };
export type KdsSettings = Timers & { stations: (Timers & { station: string })[] };
export type AgeBand = 'ok' | 'warn' | 'late';

export const DEFAULT_TIMERS: Timers = { warnAfterSeconds: 480, lateAfterSeconds: 900 };

/** How far the screen's clock is ahead of the server's (negative when behind). */
export function skewMs(serverTimeIso: string, clientNowMs: number): number {
  return clientNowMs - Date.parse(serverTimeIso);
}

/** Whole seconds since the course was fired, never negative; null when it has no fire time. */
export function ageSeconds(firedAtIso: string | null, clientNowMs: number, skew: number): number | null {
  if (firedAtIso === null) {
    return null;
  }
  return Math.max(0, Math.floor((clientNowMs - skew - Date.parse(firedAtIso)) / 1000));
}

export function ageBand(age: number | null, t: Timers): AgeBand {
  if (age === null || age < t.warnAfterSeconds) {
    return 'ok';
  }
  return age < t.lateAfterSeconds ? 'warn' : 'late';
}

/** The station's own timers when the screen shows that station, else the location's. */
export function policyFor(settings: KdsSettings | null, station: string | null): Timers {
  if (settings === null) {
    return DEFAULT_TIMERS;
  }
  const own = station === null ? undefined : settings.stations.find((s) => s.station === station);
  const t = own ?? settings;
  return { warnAfterSeconds: t.warnAfterSeconds, lateAfterSeconds: t.lateAfterSeconds };
}

export function formatAge(seconds: number): string {
  const h = Math.floor(seconds / 3600);
  const m = Math.floor((seconds % 3600) / 60);
  const s = String(seconds % 60).padStart(2, '0');
  return h > 0 ? `${h}:${String(m).padStart(2, '0')}:${s}` : `${m}:${s}`;
}

/** Tickets that were on the board before and have just crossed into late. */
export function newlyLate(before: ReadonlyMap<string, AgeBand>, after: ReadonlyMap<string, AgeBand>): string[] {
  const out: string[] = [];
  for (const [id, band] of after) {
    const was = before.get(id);
    if (band === 'late' && was !== undefined && was !== 'late') {
      out.push(id);
    }
  }
  return out;
}
