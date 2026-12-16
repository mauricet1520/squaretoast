// The admin session: an HttpOnly cookie the page never sees, plus a CSRF token the page sends on every non-GET.
// The server keeps only the token's hash, so it lives in this tab's sessionStorage; a new tab signs in again.

import { API, ApiError } from '../shared/api';

type FetchFn = (url: string, init?: RequestInit) => Promise<Response>;
type Store = { getItem(k: string): string | null; setItem(k: string, v: string): void; removeItem(k: string): void };

const CSRF_KEY = 'st.admin.csrf';

export class RateLimited extends Error {
  constructor(readonly retryAfterSeconds: number) {
    super(`rate limited for ${retryAfterSeconds}s`);
  }
}

export function retryMessage(e: RateLimited): string {
  const n = e.retryAfterSeconds;
  return `Too many tries. Try again in ${n} ${n === 1 ? 'second' : 'seconds'}.`;
}

export type SessionState = 'signedOut' | 'mfa' | 'enroll' | 'signedIn';

export class AdminApi {
  state: SessionState;
  onSignedOut: () => void = () => {};

  constructor(private readonly fetchFn: FetchFn, private readonly store: Store) {
    this.state = store.getItem(CSRF_KEY) === null ? 'signedOut' : 'signedIn';
  }

  /** Password step. Every admin needs a second step: the code, or first-time enrollment. */
  async login(email: string, password: string): Promise<'mfa' | 'enroll'> {
    const r = await this.raw('POST', '/admin/session', { email, password }, undefined, null);
    const body = r as { csrfToken: string; mfaEnrolled: boolean };
    this.store.setItem(CSRF_KEY, body.csrfToken);
    this.state = body.mfaEnrolled ? 'mfa' : 'enroll';
    return this.state as 'mfa' | 'enroll';
  }

  /** Code (or recovery code) step: a new session replaces the pending one, with a new CSRF token. */
  async verify(code: string, recovery = false): Promise<void> {
    const body = await this.request<{ csrfToken: string }>('POST', '/admin/session/mfa', recovery ? { recoveryCode: code } : { code });
    this.store.setItem(CSRF_KEY, body.csrfToken);
    this.state = 'signedIn';
  }

  async signOut(): Promise<void> {
    try {
      await this.request('DELETE', '/admin/session');
    } finally {
      this.lost();
    }
  }

  request<T = unknown>(method: string, path: string, body?: unknown, ifMatch?: string): Promise<T> {
    return this.raw(method, path, body, ifMatch, this.store.getItem(CSRF_KEY)) as Promise<T>;
  }

  private async raw(method: string, path: string, body: unknown, ifMatch: string | undefined, csrf: string | null): Promise<unknown> {
    const headers: Record<string, string> = { Accept: 'application/json' };
    if (body !== undefined) {
      headers['Content-Type'] = 'application/json';
    }
    if (method !== 'GET' && csrf !== null) {
      headers['X-CSRF-Token'] = csrf;
    }
    if (ifMatch !== undefined) {
      headers['If-Match'] = `"${ifMatch}"`;
    }
    const r = await this.fetchFn(API + path, {
      method,
      headers,
      body: body === undefined ? null : JSON.stringify(body),
      credentials: 'same-origin',
      referrerPolicy: 'no-referrer',
      cache: 'no-store',
    });
    const text = await r.text();
    if (r.status === 429) {
      throw new RateLimited(Math.max(1, Number.parseInt(r.headers.get('Retry-After') ?? '', 10) || 1));
    }
    if (!r.ok) {
      let code: string | null = null;
      try {
        const parsed = JSON.parse(text) as { error?: unknown };
        code = typeof parsed.error === 'string' ? parsed.error : null;
      } catch {
        // no JSON body
      }
      // A wrong password or a mistyped code can be tried again; any other 401 means the session is gone.
      const retry = (path === '/admin/session' && method === 'POST') || (path === '/admin/session/mfa' && code === 'invalid_code');
      if (r.status === 401 && !retry) {
        this.lost();
      }
      throw new ApiError(r.status, code);
    }
    return text === '' ? undefined : JSON.parse(text);
  }

  private lost(): void {
    this.store.removeItem(CSRF_KEY);
    const was = this.state;
    this.state = 'signedOut';
    if (was !== 'signedOut') {
      this.onSignedOut();
    }
  }
}
