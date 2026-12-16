import { describe, expect, it } from 'vitest';
import { AdminApi, RateLimited, retryMessage } from './session';

type Sent = { url: string; method: string; headers: Record<string, string>; credentials: string | undefined };

function fake(responses: Array<{ status: number; body?: unknown; headers?: Record<string, string> }>) {
  const sent: Sent[] = [];
  const memory = new Map<string, string>();
  const fetchFn = async (url: string, init: RequestInit = {}) => {
    sent.push({ url, method: init.method ?? 'GET', headers: { ...(init.headers as Record<string, string>) }, credentials: init.credentials });
    const r = responses.shift() ?? { status: 200, body: {} };
    return new Response(r.body === undefined ? '' : JSON.stringify(r.body), { status: r.status, headers: r.headers ?? {} });
  };
  const store = { getItem: (k: string) => memory.get(k) ?? null, setItem: (k: string, v: string) => void memory.set(k, v), removeItem: (k: string) => void memory.delete(k) };
  return { sent, memory, fetchFn, store };
}

describe('Session', () => {
  it('mfaStepRequiredBeforeShell', async () => {
    const f = fake([
      { status: 200, body: { userId: 'u', merchantId: 'm', csrfToken: 'pending-csrf', mfaRequired: true, mfaEnrolled: true } },
      { status: 200, body: { userId: 'u', merchantId: 'm', csrfToken: 'full-csrf' } },
    ]);
    const api = new AdminApi(f.fetchFn, f.store);
    expect(await api.login('a@b.co', 'pw')).toBe('mfa');
    expect(api.state).toBe('mfa');
    await api.verify('123456');
    expect(api.state).toBe('signedIn');
    expect(f.sent[1]?.headers['X-CSRF-Token']).toBe('pending-csrf');
    expect(f.memory.get('st.admin.csrf')).toBe('full-csrf');
  });

  it('asks a user without MFA to enroll first', async () => {
    const f = fake([{ status: 200, body: { userId: 'u', merchantId: 'm', csrfToken: 'c', mfaRequired: true, mfaEnrolled: false } }]);
    expect(await new AdminApi(f.fetchFn, f.store).login('a@b.co', 'pw')).toBe('enroll');
  });

  it('csrfHeaderSentOnEveryNonGet', async () => {
    const f = fake([{ status: 200, body: {} }, { status: 200, body: {} }, { status: 200, body: {} }, { status: 200, body: {} }]);
    f.memory.set('st.admin.csrf', 'tok');
    const api = new AdminApi(f.fetchFn, f.store);
    await api.request('GET', '/admin/catalog/items');
    await api.request('PATCH', '/admin/catalog/items/1', { name: 'x' }, '3');
    await api.request('POST', '/admin/catalog/publish', { locationIds: [] });
    await api.request('DELETE', '/admin/session');
    expect(f.sent.map((s) => s.headers['X-CSRF-Token'] ?? null)).toEqual([null, 'tok', 'tok', 'tok']);
    expect(f.sent[1]?.headers['If-Match']).toBe('"3"');
    expect(f.sent.every((s) => s.credentials === 'same-origin')).toBe(true);
    expect(f.sent[0]?.url).toBe('/api/v1/admin/catalog/items');
  });

  it('lost401ReturnsToSignIn', async () => {
    const f = fake([{ status: 401 }]);
    f.memory.set('st.admin.csrf', 'tok');
    const api = new AdminApi(f.fetchFn, f.store);
    let signedOut = 0;
    api.onSignedOut = () => signedOut++;
    await expect(api.request('GET', '/admin/reports/sales')).rejects.toThrow();
    expect(signedOut).toBe(1);
    expect(api.state).toBe('signedOut');
    expect(f.memory.has('st.admin.csrf')).toBe(false);
  });

  it('an expired cookie found on reload returns to sign-in', async () => {
    const f = fake([{ status: 401 }]);
    f.memory.set('st.admin.csrf', 'tok');
    const api = new AdminApi(f.fetchFn, f.store);
    let signedOut = 0;
    api.onSignedOut = () => signedOut++;
    await expect(api.request('GET', '/admin/session')).rejects.toThrow();
    expect(signedOut).toBe(1);
    expect(api.state).toBe('signedOut');
  });

  it('a code step that timed out returns to sign-in', async () => {
    const f = fake([
      { status: 200, body: { userId: 'u', merchantId: 'm', csrfToken: 'pending-csrf', mfaRequired: true, mfaEnrolled: true } },
      { status: 401 },
    ]);
    const api = new AdminApi(f.fetchFn, f.store);
    let signedOut = 0;
    api.onSignedOut = () => signedOut++;
    await api.login('a@b.co', 'pw');
    await expect(api.verify('123456')).rejects.toThrow();
    expect(signedOut).toBe(1);
    expect(api.state).toBe('signedOut');
  });

  it('a mistyped code stays on the code step, so the next try can work', async () => {
    const f = fake([
      { status: 200, body: { userId: 'u', merchantId: 'm', csrfToken: 'pending-csrf', mfaRequired: true, mfaEnrolled: true } },
      { status: 401, body: { error: 'invalid_code' } },
      { status: 200, body: { csrfToken: 'full-csrf' } },
    ]);
    const api = new AdminApi(f.fetchFn, f.store);
    let signedOut = 0;
    api.onSignedOut = () => signedOut++;
    await api.login('a@b.co', 'pw');
    await expect(api.verify('000000')).rejects.toMatchObject({ status: 401 });
    expect(signedOut).toBe(0);
    expect(api.state).toBe('mfa');
    await api.verify('123456');
    expect(f.sent[2]?.headers['X-CSRF-Token']).toBe('pending-csrf');
    expect(api.state).toBe('signedIn');
  });

  it('a wrong password does not count as losing a session', async () => {
    const f = fake([{ status: 401, body: { error: 'invalid_credentials' } }]);
    const api = new AdminApi(f.fetchFn, f.store);
    let signedOut = 0;
    api.onSignedOut = () => signedOut++;
    await expect(api.login('a@b.co', 'bad')).rejects.toThrow();
    expect(signedOut).toBe(0);
  });

  it('rateLimitShowsRetryAfter', async () => {
    const f = fake([{ status: 429, body: { error: 'INVALID_CREDENTIALS' }, headers: { 'Retry-After': '42' } }]);
    const api = new AdminApi(f.fetchFn, f.store);
    const err = await api.login('a@b.co', 'pw').catch((e: unknown) => e);
    expect(err).toBeInstanceOf(RateLimited);
    expect(retryMessage(err as RateLimited)).toBe('Too many tries. Try again in 42 seconds.');
    expect(retryMessage(new RateLimited(1))).toBe('Too many tries. Try again in 1 second.');
  });
});
