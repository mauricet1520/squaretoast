import { describe, expect, it } from 'vitest';
import type { Ticket } from './board';
import { PAGE_SIZE, afterBump, bumpFor, dropBump, keyCommand, onPage, pageFrom, pushBump, reselect, takeRecall, type BumpEntry } from './keys';

const plain = { tagName: 'BODY', isContentEditable: false };
const key = (k: string, mods: Partial<{ ctrlKey: boolean; altKey: boolean; metaKey: boolean }> = {}) =>
  ({ key: k, ctrlKey: false, altKey: false, metaKey: false, ...mods });

function ticket(id: string, state: Ticket['state'], tasks: { stationId: string; station: string; state: 'WAITING' | 'COOKING' | 'DONE' }[] = []): Ticket {
  return {
    courseId: id, orderId: `o-${id}`, table: 'T1', courseNo: 1, state, firedAt: null,
    lines: [{ lineId: `l-${id}`, name: 'Burger', qty: 1, station: 'Grill', modifiers: [], tasks }],
  };
}

describe('keyCommand (K6a default bump bar map)', () => {
  it('maps 1 to 9 to the nth ticket on the page', () => {
    expect(keyCommand(key('1'), plain)).toEqual({ kind: 'select', index: 0 });
    expect(keyCommand(key('9'), plain)).toEqual({ kind: 'select', index: 8 });
  });

  it('maps Enter and Space to bump, R to recall, S to served, arrows and Home to paging', () => {
    expect(keyCommand(key('Enter'), plain)).toEqual({ kind: 'bump' });
    expect(keyCommand(key(' '), plain)).toEqual({ kind: 'bump' });
    expect(keyCommand(key('r'), plain)).toEqual({ kind: 'recall' });
    expect(keyCommand(key('R'), plain)).toEqual({ kind: 'recall' });
    expect(keyCommand(key('s'), plain)).toEqual({ kind: 'serve' });
    expect(keyCommand(key('ArrowRight'), plain)).toEqual({ kind: 'page', delta: 1 });
    expect(keyCommand(key('ArrowLeft'), plain)).toEqual({ kind: 'page', delta: -1 });
    expect(keyCommand(key('Home'), plain)).toEqual({ kind: 'first' });
  });

  it('ignores 0, other keys and keys with Ctrl, Alt or Meta held', () => {
    expect(keyCommand(key('0'), plain)).toBeNull();
    expect(keyCommand(key('x'), plain)).toBeNull();
    expect(keyCommand(key('1', { ctrlKey: true }), plain)).toBeNull();
    expect(keyCommand(key('r', { metaKey: true }), plain)).toBeNull();
    expect(keyCommand(key('Enter', { altKey: true }), plain)).toBeNull();
  });

  it('ignores keys typed into a form field so the station picker and pairing code still work', () => {
    for (const tagName of ['INPUT', 'SELECT', 'TEXTAREA']) {
      expect(keyCommand(key('1'), { tagName, isContentEditable: false })).toBeNull();
      expect(keyCommand(key('Enter'), { tagName, isContentEditable: false })).toBeNull();
    }
    expect(keyCommand(key('r'), { tagName: 'DIV', isContentEditable: true })).toBeNull();
    expect(keyCommand(key('r'), null)).toEqual({ kind: 'recall' });
  });

  it('leaves Enter and Space to a focused button or link so keyboard and screen-reader users can press it', () => {
    const button = { tagName: 'BUTTON', isContentEditable: false };
    expect(keyCommand(key('Enter'), button)).toBeNull();
    expect(keyCommand(key(' '), button)).toBeNull();
    expect(keyCommand(key('Enter'), { tagName: 'A', isContentEditable: false })).toBeNull();
    expect(keyCommand(key('Enter'), { tagName: 'SUMMARY', isContentEditable: false })).toBeNull();
    expect(keyCommand(key(' '), { tagName: 'DIV', isContentEditable: false, role: 'button' })).toBeNull();
  });

  it('still handles the other bump bar keys while a button has focus', () => {
    const button = { tagName: 'BUTTON', isContentEditable: false };
    expect(keyCommand(key('2'), button)).toEqual({ kind: 'select', index: 1 });
    expect(keyCommand(key('r'), button)).toEqual({ kind: 'recall' });
    expect(keyCommand(key('ArrowRight'), button)).toEqual({ kind: 'page', delta: 1 });
  });

  it('ignores a held key repeating for bump, recall and served, so one press acts once', () => {
    const held = (k: string) => ({ ...key(k), repeat: true });
    expect(keyCommand(held('Enter'), plain)).toBeNull();
    expect(keyCommand(held('r'), plain)).toBeNull();
    expect(keyCommand(held('s'), plain)).toBeNull();
    expect(keyCommand(held('ArrowRight'), plain)).toEqual({ kind: 'page', delta: 1 });
  });
});

describe('onPage (Enter and S act only on a ticket the cook can see)', () => {
  const ids = Array.from({ length: 12 }, (_, i) => `t${i}`);

  it('is true only for a selected ticket inside the current page', () => {
    expect(onPage(ids, 't2', 0)).toBe(true);
    expect(onPage(ids, 't2', 9)).toBe(false);
    expect(onPage(ids, 't9', 9)).toBe(true);
    expect(onPage(ids, null, 0)).toBe(false);
    expect(onPage(ids, 'gone', 0)).toBe(false);
  });
});

describe('dropBump (the Recall button takes its bump off the R stack)', () => {
  it('removes that course and station only', () => {
    const a: BumpEntry = { courseId: 'a', stationId: null };
    const b: BumpEntry = { courseId: 'a', stationId: 's1' };
    expect(dropBump([a, b], { courseId: 'a', stationId: 's1' })).toEqual([a]);
    expect(dropBump([a, b], { courseId: 'x', stationId: null })).toEqual([a, b]);
  });
});

describe('reselect (selection follows the ticket, not the position)', () => {
  it('keeps the same ticket when one is inserted before it', () => {
    expect(reselect(['a', 'b', 'c'], ['x', 'a', 'b', 'c'], 'b')).toBe('b');
  });

  it('moves to the ticket now at the same position when the selected one leaves', () => {
    expect(reselect(['a', 'b', 'c'], ['a', 'c'], 'b')).toBe('c');
  });

  it('moves to the new last ticket when the last one leaves, and to nothing when the board empties', () => {
    expect(reselect(['a', 'b'], ['a'], 'b')).toBe('a');
    expect(reselect(['a'], [], 'a')).toBeNull();
  });

  it('stays empty when nothing was selected', () => {
    expect(reselect(['a'], ['a', 'b'], null)).toBeNull();
  });

  // Browser check: a bumped ticket turns READY and sorts to the end, off the page; a second Enter then did nothing.
  const twelve = Array.from({ length: 12 }, (_, i) => `c${i + 1}`);
  const c3ToEnd = [...twelve.filter((id) => id !== 'c3'), 'c3'];

  it('hands the selection to the ticket now in its place when its ticket moves off the page', () => {
    expect(reselect(twelve, c3ToEnd, 'c3', 0)).toBe('c4');
  });

  it('keeps the ticket when it moves but stays on the page', () => {
    expect(reselect(['a', 'b', 'c'], ['b', 'c', 'a'], 'a', 0)).toBe('a');
    expect(reselect(twelve, [...twelve.filter((id) => id !== 'c10'), 'c10'], 'c10', 9)).toBe('c10');
  });

  it('keeps the ticket when it was not on the page to begin with', () => {
    expect(reselect(twelve, c3ToEnd, 'c3', 9)).toBe('c3');
  });
});

// Browser check: a fast Enter, Enter hit the same ticket twice (409) before its event arrived.
describe('afterBump (Enter moves the selection on at once)', () => {
  it('selects the next ticket, or the one before when the last is bumped', () => {
    expect(afterBump(['a', 'b', 'c'], 'b')).toBe('c');
    expect(afterBump(['a', 'b', 'c'], 'c')).toBe('b');
  });

  it('selects nothing when the bumped ticket was the only one or is not listed', () => {
    expect(afterBump(['a'], 'a')).toBeNull();
    expect(afterBump(['a', 'b'], 'x')).toBeNull();
  });
});

describe('pageFrom (paging clamps at both ends)', () => {
  it('moves by a page and stops at the first and last page', () => {
    expect(PAGE_SIZE).toBe(9);
    expect(pageFrom(0, 1, 20)).toBe(9);
    expect(pageFrom(9, 1, 20)).toBe(18);
    expect(pageFrom(18, 1, 20)).toBe(18);
    expect(pageFrom(0, -1, 20)).toBe(0);
    expect(pageFrom(9, -1, 20)).toBe(0);
  });

  it('pulls the start back when tickets leave and the page is past the end', () => {
    expect(pageFrom(18, 0, 10)).toBe(9);
    expect(pageFrom(9, 0, 9)).toBe(0);
    expect(pageFrom(9, 0, 0)).toBe(0);
  });
});

describe('bumpFor (Enter does what the ticket\'s Bump button does)', () => {
  it('bumps the course on expo and on a screen whose station has no task here', () => {
    expect(bumpFor(ticket('a', 'FIRED'), null, true)).toEqual({ courseId: 'a', stationId: null });
    expect(bumpFor(ticket('a', 'FIRED', [{ stationId: 's1', station: 'Grill', state: 'WAITING' }]), 'Grill', true))
      .toEqual({ courseId: 'a', stationId: null });
  });

  it('bumps only this station\'s part when it is cooking (cloud)', () => {
    const t = ticket('a', 'FIRED', [{ stationId: 's1', station: 'Grill', state: 'COOKING' }]);
    expect(bumpFor(t, 'Grill', true)).toEqual({ courseId: 'a', stationId: 's1' });
  });

  it('bumps the course on the hub, which has no station tasks', () => {
    const t = ticket('a', 'FIRED', [{ stationId: 's1', station: 'Grill', state: 'COOKING' }]);
    expect(bumpFor(t, 'Grill', false)).toEqual({ courseId: 'a', stationId: null });
  });

  it('does nothing for a ready course or a station that already finished its part', () => {
    expect(bumpFor(ticket('a', 'READY'), null, true)).toBeNull();
    expect(bumpFor(ticket('a', 'FIRED', [{ stationId: 's1', station: 'Grill', state: 'DONE' }]), 'Grill', true)).toBeNull();
  });
});

describe('recall stack (R undoes this screen\'s bumps, newest first)', () => {
  const a: BumpEntry = { courseId: 'a', stationId: null };
  const b: BumpEntry = { courseId: 'b', stationId: 's1' };

  it('recalls two bumps in reverse order', () => {
    const stack = pushBump(pushBump([], a), b);
    const first = takeRecall(stack, () => true);
    expect(first.entry).toEqual(b);
    const second = takeRecall(first.rest, () => true);
    expect(second.entry).toEqual(a);
    expect(second.rest).toEqual([]);
  });

  it('does nothing on an empty stack', () => {
    expect(takeRecall([], () => true)).toEqual({ entry: null, rest: [] });
  });

  it('skips bumps whose course has left the board (served or voided)', () => {
    const stack = pushBump(pushBump([], a), b);
    expect(takeRecall(stack, (id) => id === 'a')).toEqual({ entry: a, rest: [] });
  });

  it('keeps only the last 10 bumps, and one entry per course and station', () => {
    let stack: BumpEntry[] = [];
    for (let i = 0; i < 12; i++) stack = pushBump(stack, { courseId: `c${i}`, stationId: null });
    expect(stack).toHaveLength(10);
    expect(stack[0]?.courseId).toBe('c2');
    expect(pushBump(pushBump([a, b], a), a)).toEqual([b, a]);
  });
});
