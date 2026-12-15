// The one-time setup link an owner sends (B1c): /admin/setup#t=<token>. The token is the credential, so it is read
// from the fragment (never sent to servers or Referer), cleared from the address bar at once, and sent only in a body.

import { API, ApiError } from '../shared/api';

type FetchFn = (url: string, init?: RequestInit) => Promise<Response>;

const TOKEN = /^[A-Za-z0-9_-]{8,128}$/;

export function takeSetupToken(
  loc: { pathname: string; search: string; hash: string },
  history: { replaceState(state: unknown, title: string, url: string): void },
): string | null {
  const t = new URLSearchParams(loc.hash.replace(/^#/, '')).get('t');
  if (loc.hash !== '') {
    history.replaceState(null, '', loc.pathname);
  }
  return t !== null && TOKEN.test(t) ? t : null;
}

export function setupError(e: unknown): string {
  if (e instanceof ApiError) {
    if (e.status === 404) return 'This link has expired or was already used. Ask an owner for a new one.';
    if (e.status === 401) return 'The code or password did not match. Check them and try again.';
    if (e.status === 400) return 'Use a password of at least 12 characters and a name of 100 characters or less.';
    if (e.status === 409) return 'This link could not be finished. Open the link again and start over.';
    if (e.status === 429) return 'Too many tries. Wait a minute and try again.';
    return `Something went wrong (${e.status}). Try again.`;
  }
  return 'Could not reach the server. Check your connection and try again.';
}

export type Started = { email: string; kind: 'OWNER' | 'ENROLL'; secret: string; otpauthUri: string };

export class SetupFlow {
  step: 'start' | 'form' | 'codes' | 'done' = 'start';
  started: Started | null = null;
  recoveryCodes: string[] = [];
  private token: string | null;

  constructor(private readonly fetchFn: FetchFn, token: string) {
    this.token = token;
  }

  async start(): Promise<void> {
    this.started = await this.post<Started>('/admin/setup/start', { token: this.token });
    this.step = 'form';
  }

  /** An owner link sets a new password and name; an enrollment link proves the account's existing password. */
  async finish(displayName: string, password: string, code: string): Promise<void> {
    const r = await this.post<{ recoveryCodes: string[] }>('/admin/setup/finish', { token: this.token, displayName, password, code });
    this.recoveryCodes = r.recoveryCodes;
    this.step = 'codes';
  }

  /** The user saved the codes: forget them, the secret and the token, and go to sign in. */
  acknowledge(): string {
    this.recoveryCodes = [];
    this.started = null;
    this.token = null;
    this.step = 'done';
    return '/admin';
  }

  private async post<T>(path: string, body: unknown): Promise<T> {
    const r = await this.fetchFn(API + path, {
      method: 'POST',
      headers: { Accept: 'application/json', 'Content-Type': 'application/json' },
      body: JSON.stringify(body),
      credentials: 'omit',
      referrerPolicy: 'no-referrer',
      cache: 'no-store',
    });
    const text = await r.text();
    if (!r.ok) {
      throw new ApiError(r.status, null);
    }
    return JSON.parse(text) as T;
  }
}
