// Shared types and small pieces for the admin pages.

import { ApiError } from '../shared/api';
import type { Grant } from './nav';
import { RateLimited, retryMessage, type AdminApi } from './session';

export type Me = { userId: string; merchantId: string; email: string; displayName: string; pending: boolean; grants: Grant[]; owner: boolean };
export type Store = { id: string; name: string; currency: string; timezone: string };
export type Group = { id: string; name?: string; locationIds: string[] };
export type Ctx = { api: AdminApi; me: Me; stores: Store[]; groups: Group[]; go: (path: string) => void };

export function message(e: unknown): string {
  if (e instanceof RateLimited) {
    return retryMessage(e);
  }
  if (e instanceof ApiError) {
    if (e.status === 401) return 'That did not work. Check what you typed and try again.';
    if (e.status === 403) return 'You do not have permission to do that.';
    if (e.status === 404) return 'Not found. It may have been removed.';
    if (e.status === 409) return 'That clashes with something already saved. Reload and try again.';
    return `Something went wrong (${e.status}). Try again.`;
  }
  return 'Could not reach the server. Check your connection and try again.';
}

export function centsText(cents: number): string {
  return `${Math.trunc(cents / 100)}.${String(cents % 100).padStart(2, '0')}`;
}

export type NoteValue = { kind: 'ok' | 'error' | 'conflict'; text: string } | null;

export function Note({ note, onReload }: { note: NoteValue; onReload?: () => void }) {
  if (note === null) return null;
  return (
    <p class={note.kind === 'ok' ? 'ok' : 'error'} role={note.kind === 'ok' ? 'status' : 'alert'}>
      {note.text} {note.kind === 'conflict' && onReload && <button type="button" class="link" onClick={onReload}>Reload</button>}
    </p>
  );
}

export function Back({ ctx, to, label }: { ctx: Ctx; to: string; label: string }) {
  return <p><a href={to} onClick={(e) => { e.preventDefault(); ctx.go(to); }}>← {label}</a></p>;
}

export function storeName(ctx: Ctx, id: string): string {
  return ctx.stores.find((s) => s.id === id)?.name ?? 'Another store';
}
