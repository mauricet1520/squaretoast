import { useEffect, useState } from 'preact/hooks';
import { message, type Ctx } from './common';
import { storesWith } from './nav';
import {
  canResetMfa,
  grantError,
  grantableRoles,
  resetError,
  resetMfa,
  revokeError,
  scopeLabel,
  type Role,
  type RoleGrant,
  type User,
} from './users';

type Scope = { kind: 'MERCHANT' | 'GROUP' | 'LOCATION'; id: string };

/** Places where the caller manages staff, so a role could be given there. */
function scopes(ctx: Ctx): Scope[] {
  const manage = ctx.me.grants.filter((g) => g.permissions.includes('STAFF_MANAGE'));
  const merchant = manage.some((g) => g.scopeKind === 'MERCHANT');
  const out: Scope[] = [];
  if (merchant) out.push({ kind: 'MERCHANT', id: ctx.me.merchantId });
  for (const gr of ctx.groups) {
    if (merchant || manage.some((g) => g.scopeKind === 'GROUP' && g.scopeId === gr.id)) out.push({ kind: 'GROUP', id: gr.id });
  }
  for (const s of storesWith('STAFF_MANAGE', ctx.me.grants, ctx.stores, ctx.groups)) out.push({ kind: 'LOCATION', id: s.id });
  return out;
}

export function UsersPage({ ctx }: { ctx: Ctx }) {
  const [users, setUsers] = useState<User[] | null>(null);
  const [grants, setGrants] = useState<RoleGrant[]>([]);
  const [roles, setRoles] = useState<Role[]>([]);
  const [error, setError] = useState<string | null>(null);
  const [ok, setOk] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [link, setLink] = useState<{ name: string; url: string } | null>(null);
  const places = scopes(ctx);
  const [pick, setPick] = useState({ userId: '', scope: 0, roleId: '' });

  const load = () => {
    let live = true;
    Promise.all([
      ctx.api.request<User[]>('GET', '/admin/users'),
      ctx.api.request<RoleGrant[]>('GET', '/admin/role-grants'),
      ctx.api.request<Role[]>('GET', '/admin/roles'),
    ]).then(([u, g, r]) => {
      if (!live) return;
      setUsers(u);
      setGrants(g);
      setRoles(r);
    }, (e: unknown) => live && setError(message(e)));
    return () => { live = false; };
  };
  useEffect(load, []);

  const place = places[pick.scope];
  const offered = place === undefined ? [] : grantableRoles(roles, ctx.me.grants, ctx.me.owner, ctx.groups, place.kind, place.id);
  const act = async (f: () => Promise<void>, onError: (e: unknown) => string) => {
    setBusy(true);
    setError(null);
    setOk(null);
    try {
      await f();
    } catch (e) {
      setError(onError(e));
    } finally {
      setBusy(false);
    }
  };
  const give = () => act(async () => {
    if (place === undefined || pick.userId === '' || pick.roleId === '') return;
    await ctx.api.request('POST', '/admin/role-grants', { userId: pick.userId, roleId: pick.roleId, scopeKind: place.kind, scopeId: place.id });
    setGrants(await ctx.api.request<RoleGrant[]>('GET', '/admin/role-grants'));
    setOk('Role given.');
  }, grantError);
  const remove = (g: RoleGrant, who: string) => {
    if (!window.confirm(`Remove ${g.role} (${scopeLabel(g, ctx.stores, ctx.groups)}) from ${who}?`)) return;
    void act(async () => {
      await ctx.api.request('DELETE', `/admin/role-grants/${encodeURIComponent(g.id)}`);
      setGrants((all) => all.filter((x) => x.id !== g.id));
      setOk('Role removed.');
    }, revokeError);
  };
  const reset = (u: User) => {
    if (!window.confirm(`Reset sign-in codes for ${u.displayName}? Their current codes stop working and they set up again from a new link.`)) return;
    void act(async () => {
      setLink({ name: u.displayName, url: await resetMfa(ctx.api, u.id) });
    }, resetError);
  };
  const mayRemove = (g: RoleGrant) => {
    const role = roles.find((r) => r.id === g.roleId);
    return role !== undefined && grantableRoles([role], ctx.me.grants, ctx.me.owner, ctx.groups, g.scopeKind, g.scopeId).length === 1;
  };

  return (
    <>
      <h1>Users and roles</h1>
      {error && <p class="error" role="alert">{error}</p>}
      {ok && <p class="ok" role="status">{ok}</p>}
      {link && (
        <div class="notice" role="dialog" aria-label="New setup link">
          <p>Send this link to {link.name}. It works once, for 24 hours, and is not shown again.</p>
          <p><code>{link.url}</code></p>
          <button type="button" class="link" onClick={() => void navigator.clipboard?.writeText(link.url)}>Copy</button>
          <button type="button" class="link" onClick={() => setLink(null)}>Done</button>
        </div>
      )}
      {users === null && !error ? <p class="muted">Loading…</p> : (
        <table>
          <thead><tr><th>Name</th><th>Email</th><th>Roles</th><th /></tr></thead>
          <tbody>
            {(users ?? []).map((u) => (
              <tr key={u.id}>
                <td>{u.displayName} {u.disabled && <span class="muted">(disabled)</span>}</td>
                <td>{u.email}</td>
                <td>
                  {grants.filter((g) => g.userId === u.id).map((g) => (
                    <div key={g.id}>
                      {g.role} · {scopeLabel(g, ctx.stores, ctx.groups)}
                      {mayRemove(g) && <button type="button" class="link" disabled={busy} onClick={() => remove(g, u.displayName)}>Remove</button>}
                    </div>
                  ))}
                </td>
                <td>{canResetMfa(ctx.me, u.id) && <button type="button" class="link" disabled={busy} onClick={() => reset(u)}>Reset sign-in codes</button>}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {users !== null && places.length > 0 && (
        <>
          <h2>Give a role</h2>
          <form onSubmit={(e) => { e.preventDefault(); void give(); }}>
            <fieldset disabled={busy}>
              <label>Person
                <select value={pick.userId} onChange={(e) => setPick({ ...pick, userId: e.currentTarget.value })}>
                  <option value="">Choose…</option>
                  {users.filter((u) => !u.disabled).map((u) => <option key={u.id} value={u.id}>{u.displayName} ({u.email})</option>)}
                </select>
              </label>
              <label>Where
                <select value={pick.scope} onChange={(e) => setPick({ ...pick, scope: Number(e.currentTarget.value), roleId: '' })}>
                  {places.map((p, i) => <option key={`${p.kind}:${p.id}`} value={i}>{scopeLabel({ scopeKind: p.kind, scopeId: p.id }, ctx.stores, ctx.groups)}</option>)}
                </select>
              </label>
              <label>Role
                <select value={pick.roleId} onChange={(e) => setPick({ ...pick, roleId: e.currentTarget.value })}>
                  <option value="">Choose…</option>
                  {offered.map((r) => <option key={r.id} value={r.id}>{r.name}</option>)}
                </select>
              </label>
              <button type="submit" class="primary" disabled={pick.userId === '' || pick.roleId === ''}>Give role</button>
            </fieldset>
          </form>
        </>
      )}
      <details>
        <summary>What each role can do</summary>
        <ul>
          {roles.map((r) => <li key={r.id}><strong>{r.name}</strong>: {r.permissions.length === 0 ? 'nothing in the back office' : r.permissions.join(', ')}</li>)}
        </ul>
      </details>
    </>
  );
}
