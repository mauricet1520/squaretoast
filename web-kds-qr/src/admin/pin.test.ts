import { afterEach, describe, expect, it } from 'vitest';
import { ApiError } from '../shared/api';
import { PinReveal } from './pin';

afterEach(() => {
  localStorage.clear();
  sessionStorage.clear();
});

describe('Pin', () => {
  it('pinShownOnceAndClearedOnClose', async () => {
    const calls: Array<{ method: string; path: string; body: unknown }> = [];
    const api = {
      async request(method: string, path: string, body?: unknown) {
        calls.push({ method, path, body });
        return { pin: '482913' };
      },
    };
    let changes = 0;
    const reveal = new PinReveal(api, () => changes++);
    await reveal.reset('e1');
    expect(reveal.pin).toBe('482913');
    expect(calls).toEqual([{ method: 'POST', path: '/admin/employees/e1/pin', body: undefined }]);
    reveal.close();
    expect(reveal.pin).toBeNull();
    expect(changes).toBeGreaterThanOrEqual(2);
  });

  it('pinNeverInUrlOrStorage', async () => {
    const paths: string[] = [];
    const api = {
      async request(_m: string, path: string) {
        paths.push(path);
        return { pin: '771204' };
      },
    };
    const before = window.location.href;
    const reveal = new PinReveal(api, () => {});
    await reveal.reset('e1');
    expect(window.location.href).toBe(before);
    expect(paths.join()).not.toContain('771204');
    expect(localStorage.length).toBe(0);
    expect(sessionStorage.length).toBe(0);
  });

  it('a PIN clash says try again and shows no PIN', async () => {
    const api = { request: async () => { throw new ApiError(409, null); } };
    const reveal = new PinReveal(api, () => {});
    await reveal.reset('e1');
    expect(reveal.pin).toBeNull();
    expect(reveal.error).toBe('That did not go through. Try again.');
  });
});
