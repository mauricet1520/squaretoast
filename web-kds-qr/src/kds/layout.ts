import type { Allergen, TicketLine } from './board';

/** K6b: how one kitchen screen looks. Stored on the server per device, so a swapped tablet keeps it. */
export type Layout = 'GRID' | 'RAIL';
export type Density = 'S' | 'M' | 'L';
export type Display = { layout: Layout; density: Density; highContrast: boolean; version: number };

export const DEFAULT_DISPLAY: Display = { layout: 'GRID', density: 'M', highContrast: false, version: 0 };

const LAYOUTS: readonly Layout[] = ['GRID', 'RAIL'];
const DENSITIES: readonly Density[] = ['S', 'M', 'L'];

/** The server's answer, trusting nothing: anything unknown falls back to the defaults. */
export function parseDisplay(raw: unknown): Display {
  if (typeof raw !== 'object' || raw === null) return DEFAULT_DISPLAY;
  const r = raw as Record<string, unknown>;
  const layout = LAYOUTS.find((l) => l === r.layout);
  const density = DENSITIES.find((d) => d === r.density);
  const version = typeof r.version === 'number' && Number.isSafeInteger(r.version) && r.version >= 0 ? r.version : 0;
  if (layout === undefined || density === undefined || typeof r.highContrast !== 'boolean') return DEFAULT_DISPLAY;
  return { layout, density, highContrast: r.highContrast, version };
}

/** Rows a line takes: its name, then one each for modifiers, a note and allergens. */
export function lineRows(l: TicketLine): number {
  const mods = (l.options ?? l.modifiers).length > 0 ? 1 : 0;
  const note = l.note != null ? 1 : 0;
  const allergens = (l.allergens?.length ?? 0) > 0 ? 1 : 0;
  return 1 + mods + note + allergens;
}

/**
 * The parts of a ticket, one per rail column. A line is never split, so its modifiers and note stay with it; the
 * ticket's allergen row sits in the first part and takes a row there. A line taller than a column gets its own part.
 */
export function splitTicket(t: { lines: readonly TicketLine[]; allergens?: readonly Allergen[] }, rowsPerColumn: number): TicketLine[][] {
  const parts: TicketLine[][] = [[]];
  let used = (t.allergens?.length ?? 0) > 0 ? 1 : 0;
  for (const l of t.lines) {
    const rows = lineRows(l);
    // A column with no line yet always takes the line, however tall; otherwise the line moves on when it does not fit.
    if (parts[parts.length - 1]!.length > 0 && used + rows > rowsPerColumn) {
      parts.push([l]);
      used = rows;
    } else {
      parts[parts.length - 1]!.push(l);
      used += rows;
    }
  }
  return parts;
}

/** Pixels per line row at each density (also the CSS --row height). */
export const ROW_PX: Record<Density, number> = { S: 28, M: 36, L: 48 };
/** App bar, ticket header, Bump row and padding in a rail column. */
const RAIL_CHROME_PX = 216;

/** Line rows that fit a rail column on a screen this tall. */
export function railRows(viewportPx: number, density: Density): number {
  return Math.max(3, Math.floor((viewportPx - RAIL_CHROME_PX) / ROW_PX[density]));
}
