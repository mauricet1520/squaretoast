import { stationWork, type Ticket } from './board';

/**
 * K6a: keyboard and bump bar control. USB bump bars are HID keyboards, so they send these keys with no driver.
 * Digits pick a ticket on the current page, which is why a page holds nine.
 */
export const PAGE_SIZE = 9;

/** Bumps remembered for R; older ones fall off. */
const RECALL_DEPTH = 10;

export type KeyCommand =
  | { kind: 'select'; index: number }
  | { kind: 'bump' }
  | { kind: 'recall' }
  | { kind: 'serve' }
  | { kind: 'page'; delta: 1 | -1 }
  | { kind: 'first' };

type KeyLike = { key: string; ctrlKey: boolean; altKey: boolean; metaKey: boolean; repeat?: boolean };
type TargetLike = { tagName: string; isContentEditable: boolean; role?: string | null } | null;

const FORM_FIELDS = new Set(['INPUT', 'SELECT', 'TEXTAREA']);
/** Things Enter or Space press: the browser's own action wins there, so keyboard users can still use them. */
const PRESSABLE = new Set(['BUTTON', 'A', 'SUMMARY']);

/** The command for a key press, or null when the screen should leave the key alone. */
export function keyCommand(e: KeyLike, target: TargetLike): KeyCommand | null {
  if (e.ctrlKey || e.altKey || e.metaKey) return null;
  if (target !== null && (target.isContentEditable || FORM_FIELDS.has(target.tagName))) return null;
  if (e.key.length === 1 && e.key >= '1' && e.key <= '9') return { kind: 'select', index: Number(e.key) - 1 };
  const once = e.repeat !== true; // a held key must not bump ticket after ticket
  switch (e.key) {
    case 'Enter':
    case ' ': {
      const pressable = target !== null && (PRESSABLE.has(target.tagName) || target.role === 'button');
      return once && !pressable ? { kind: 'bump' } : null;
    }
    case 'r':
    case 'R':
      return once ? { kind: 'recall' } : null;
    case 's':
    case 'S':
      return once ? { kind: 'serve' } : null;
    case 'ArrowRight':
      return { kind: 'page', delta: 1 };
    case 'ArrowLeft':
      return { kind: 'page', delta: -1 };
    case 'Home':
      return { kind: 'first' };
    default:
      return null;
  }
}

/**
 * The selection after the board changed: the same ticket if it is still there, else the ticket now at its old
 * position (or the new last one), so a bump never sends the cursor back to the first ticket. With the page's
 * {@code start}, a ticket that moves off the page (bumped to READY, it sorts to the end) also hands the selection
 * to the ticket now in its place, so Enter, Enter bumps one ticket after another.
 */
export function reselect(before: readonly string[], after: readonly string[], selected: string | null, start?: number): string | null {
  if (selected === null) return null;
  const leftPage = start !== undefined && onPage(before, selected, start) && !onPage(after, selected, start);
  if (after.includes(selected) && !leftPage) return selected;
  if (after.length === 0) return null;
  const was = before.indexOf(selected);
  return after[Math.min(Math.max(was, 0), after.length - 1)] ?? null;
}

/**
 * The selection right after Enter bumps {@code bumped}: the next ticket (or the one before, when it was last).
 * Moving at once means a fast second Enter bumps the next ticket, not the same one again.
 */
export function afterBump(ids: readonly string[], bumped: string): string | null {
  const i = ids.indexOf(bumped);
  if (i < 0) return null;
  return ids[i + 1] ?? ids[i - 1] ?? null;
}

/** First ticket of the page after moving by {@code delta} pages (0 just re-clamps), kept inside the board. */
export function pageFrom(start: number, delta: number, total: number): number {
  const last = total === 0 ? 0 : Math.floor((total - 1) / PAGE_SIZE) * PAGE_SIZE;
  return Math.min(Math.max(start + delta * PAGE_SIZE, 0), last);
}

/** True when {@code selected} is one of the tickets on the page starting at {@code start}. */
export function onPage(ids: readonly string[], selected: string | null, start: number): boolean {
  if (selected === null) return false;
  const i = ids.indexOf(selected);
  return i >= start && i < start + PAGE_SIZE;
}

/** One bump this screen made: the whole course (stationId null) or one station's part of it. */
export type BumpEntry = { courseId: string; stationId: string | null };

/** What Enter bumps on this ticket: the same thing its Bump button does, or null when it has no Bump button. */
export function bumpFor(t: Ticket, station: string | null, cloud: boolean): BumpEntry | null {
  const work = cloud ? stationWork(t, station) : null;
  if (work !== null) return work.action === 'BUMP' ? { courseId: t.courseId, stationId: work.stationId } : null;
  return t.state === 'FIRED' ? { courseId: t.courseId, stationId: null } : null;
}

export function pushBump(stack: readonly BumpEntry[], e: BumpEntry): BumpEntry[] {
  return [...dropBump(stack, e), e].slice(-RECALL_DEPTH);
}

/** The stack without {@code e}: used when the Recall button already undid that bump. */
export function dropBump(stack: readonly BumpEntry[], e: BumpEntry): BumpEntry[] {
  return stack.filter((x) => x.courseId !== e.courseId || x.stationId !== e.stationId);
}

/** The newest bump whose course is still on the board; bumps of courses that left are dropped on the way. */
export function takeRecall(stack: readonly BumpEntry[], onBoard: (courseId: string) => boolean): { entry: BumpEntry | null; rest: BumpEntry[] } {
  const rest = [...stack];
  for (let e = rest.pop(); e !== undefined; e = rest.pop()) {
    if (onBoard(e.courseId)) return { entry: e, rest };
  }
  return { entry: null, rest };
}
