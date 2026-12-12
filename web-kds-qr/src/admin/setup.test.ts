import { describe, expect, it } from 'vitest';
import { ApiError } from '../shared/api';
import { SetupFlow, setupError, takeSetupToken } from './setup';

type Sent = { url: string; method: string; headers: Record<string, string>; body: unknown };

function fake(responses: Array<{ status: number; body?: unknown }>) {
  const sent: Sent[] = [];
  const fetchFn = async (url: string, init: RequestInit = {}) => {
    sent.push({ url, method: init.method ?? 'GET', headers: { ...(init.headers as Record<string, string>) }, body: init.body ? JSON.parse(String(init.body)) : undefined });
    const r = responses.shift() ?? { status: 200, body: {} };
    return new Response(r.body === undefined ? '' : JSON.stringify(r.body), { status: r.status });
  };
  return { sent, fetchFn };
}

const TOKEN = 'AbC_123-xyz';

describe('Setup', () => {
  it('readsTokenFromFragmentNotQuery', () => {
    const replaced: string[] = [];
    const history = { replaceState: (_s: unknown, _t: string, url: string) => void replaced.push(url) };
    expect(takeSetupToken({ pathname: '/admin/setup', search: '?t=evil', hash: `#t=${TOKEN}` }, history)).toBe(TOKEN);
    // The token leaves the address bar at once, so it is not left in history or shown over a shoulder.
    expect(replaced).toEqual(['/admin/setup']);

    expect(takeSetupToken({ pathname: '/admin/setup', search: `?t=${TOKEN}`, hash: '' }, history)).toBeNull();
    expect(takeSetupToken({ pathname: '/admin/setup', search: '', hash: '#t=bad token<>' }, history)).toBeNull();
  });

  it('sends the token only in the body, never in the URL', async () => {
    const f = fake([{ status: 200, body: { email: 'a@b.co', kind: 'OWNER', secret: 'JBSWY3DP', otpauthUri: 'otpauth://totp/x?secret=JBSWY3DP' } }]);
    const flow = new SetupFlow(f.fetchFn, TOKEN);
    await flow.start();
    expect(flow.step).toBe('form');
    expect(flow.started?.email).toBe('a@b.co');
    expect(f.sent[0]).toMatchObject({ url: '/api/v1/admin/setup/start', method: 'POST', body: { token: TOKEN } });
    expect(f.sent[0]?.url).not.toContain(TOKEN);
    expect(f.sent[0]?.headers['X-CSRF-Token']).toBeUndefined();
  });

  it('recoveryCodesShownOnceThenSignIn', async () => {
    const f = fake([
      { status: 200, body: { email: 'a@b.co', kind: 'OWNER', secret: 'S', otpauthUri: 'otpauth://totp/x' } },
      { status: 200, body: { recoveryCodes: ['aaaa-bbbb', 'cccc-dddd'] } },
    ]);
    const flow = new SetupFlow(f.fetchFn, TOKEN);
    await flow.start();
    await flow.finish('Ana Owner', 'correct horse battery', '123456');
    expect(f.sent[1]).toMatchObject({
      url: '/api/v1/admin/setup/finish',
      body: { token: TOKEN, displayName: 'Ana Owner', password: 'correct horse battery', code: '123456' },
    });
    expect(flow.step).toBe('codes');
    expect(flow.recoveryCodes).toEqual(['aaaa-bbbb', 'cccc-dddd']);

    expect(flow.acknowledge()).toBe('/admin');
    expect(flow.step).toBe('done');
    expect(flow.recoveryCodes).toEqual([]);
    expect(flow.started).toBeNull();
  });

  it('expiredLinkShowsAskForNew', async () => {
    const f = fake([{ status: 404 }]);
    const flow = new SetupFlow(f.fetchFn, TOKEN);
    await expect(flow.start()).rejects.toBeInstanceOf(ApiError);
    expect(setupError(new ApiError(404, null))).toBe('This link has expired or was already used. Ask an owner for a new one.');
    expect(setupError(new ApiError(401, null))).toBe('The code or password did not match. Check them and try again.');
    expect(setupError(new ApiError(400, null))).toBe('Use a password of at least 12 characters and a name of 100 characters or less.');
    expect(setupError(new ApiError(409, null))).toBe('This link could not be finished. Open the link again and start over.');
  });
});
