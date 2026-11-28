import { describe, expect, it } from 'vitest';
import { applyEvent, emptyBoard, ticketsFor } from './board';
import { fromHubEvent, firstFire } from './hub';

// What the Android LAN hub sends on its `course` stream (K2a): the cloud ticket plus hubSeq and the hub's time.
const event = {
  hubSeq: 7,
  at: '2026-11-27T20:05:00Z',
  courseId: 'course-1',
  orderId: 'order-1',
  table: 'T4',
  courseNo: 2,
  state: 'FIRED',
  firedAt: '2026-11-27T20:00:00Z',
  lines: [{ lineId: 'line-1', name: 'Hanger steak', qty: 2, station: null, modifiers: ['Medium rare'] }],
};

describe('LAN hub tickets (K2a)', () => {
  it('turns a hub event into a full kitchen ticket', () => {
    const { ticket, hubTime } = fromHubEvent(event);
    expect(ticket).toEqual({
      courseId: 'course-1',
      orderId: 'order-1',
      table: 'T4',
      courseNo: 2,
      state: 'FIRED',
      firedAt: '2026-11-27T20:00:00Z',
      lines: [{ lineId: 'line-1', name: 'Hanger steak', qty: 2, station: null, modifiers: ['Medium rare'] }],
    });
    expect(hubTime).toBe('2026-11-27T20:05:00Z');
  });

  it('shows the lines on the board, not a blank ticket', () => {
    const b = applyEvent(emptyBoard(), 1, fromHubEvent(event).ticket);
    expect(ticketsFor(b, null)[0]?.lines.map((l) => l.name)).toEqual(['Hanger steak']);
  });

  it('rings for a fired ticket once per screen session, not again when a reconnect replays it', () => {
    const rung = new Set<string>();
    const fired = fromHubEvent(event).ticket;
    expect(firstFire(rung, fired)).toBe(true);
    expect(firstFire(rung, fired)).toBe(false); // the snapshot after a reconnect
    expect(firstFire(rung, { ...fired, courseId: 'course-2', state: 'HOLD' })).toBe(false);
    expect(firstFire(rung, { ...fired, courseId: 'course-2' })).toBe(true);
  });

  it('copes with an older hub that sends only the course state', () => {
    const { ticket, hubTime } = fromHubEvent({ hubSeq: 1, courseId: 'course-9', state: 'FIRED' });
    expect(ticket).toEqual({ courseId: 'course-9', orderId: '', table: null, courseNo: 0, state: 'FIRED', firedAt: null, lines: [] });
    expect(hubTime).toBeNull();
  });
});
