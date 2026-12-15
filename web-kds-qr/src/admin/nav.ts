// Which admin sections a user sees, and which stores a picker offers. Only for showing and hiding: the server checks
// every call again, so nothing here is a security wall.

export type Grant = { scopeKind: 'MERCHANT' | 'GROUP' | 'LOCATION'; scopeId: string; permissions: string[] };
export type SectionKey = 'catalog' | 'prices' | 'discounts' | 'publish' | 'staff' | 'jobs' | 'users' | 'time' | 'tips' | 'sales' | 'audit';
export type Section = { key: SectionKey; label: string; anyOf: string[] };

export const SECTIONS: readonly Section[] = [
  { key: 'catalog', label: 'Menu items', anyOf: ['MENU_EDIT', 'PRICE_EDIT'] },
  { key: 'prices', label: 'Price levels', anyOf: ['PRICE_EDIT'] },
  { key: 'discounts', label: 'Discounts', anyOf: ['MENU_EDIT'] },
  { key: 'publish', label: 'Publish', anyOf: ['MENU_PUBLISH'] },
  { key: 'staff', label: 'Staff', anyOf: ['STAFF_MANAGE'] },
  { key: 'jobs', label: 'Jobs', anyOf: ['STAFF_MANAGE'] },
  { key: 'users', label: 'Users', anyOf: ['STAFF_MANAGE'] },
  { key: 'time', label: 'Time', anyOf: ['TIME_EDIT', 'REPORTS_LABOR'] },
  { key: 'tips', label: 'Tips', anyOf: ['TIPS_MANAGE', 'REPORTS_LABOR'] },
  { key: 'sales', label: 'Sales', anyOf: ['REPORTS_SALES'] },
  { key: 'audit', label: 'Audit log', anyOf: ['AUDIT_READ'] },
];

export function visibleSections(grants: readonly Grant[]): Section[] {
  const held = new Set(grants.flatMap((g) => g.permissions));
  return SECTIONS.filter((s) => s.anyOf.some((p) => held.has(p)));
}

/** Stores where the user holds {@code permission}: a merchant grant covers all, a group grant its members. */
export function storesWith<S extends { id: string }>(
  permission: string,
  grants: readonly Grant[],
  stores: readonly S[],
  groups: readonly { id: string; locationIds: readonly string[] }[],
): S[] {
  const relevant = grants.filter((g) => g.permissions.includes(permission));
  if (relevant.some((g) => g.scopeKind === 'MERCHANT')) {
    return [...stores];
  }
  const ids = new Set<string>();
  for (const g of relevant) {
    if (g.scopeKind === 'LOCATION') {
      ids.add(g.scopeId);
    } else if (g.scopeKind === 'GROUP') {
      groups.find((x) => x.id === g.scopeId)?.locationIds.forEach((id) => ids.add(id));
    }
  }
  return stores.filter((s) => ids.has(s.id));
}

export type Route = { kind: 'home' } | { kind: 'notFound' } | { kind: 'setup' } | { kind: 'section'; key: SectionKey; id?: string };

export function route(path: string): Route {
  const m = /^\/admin(?:\/([a-z]+)(?:\/([A-Za-z0-9-]{1,64}))?)?\/?$/.exec(path);
  if (m === null) {
    return { kind: 'notFound' };
  }
  if (m[1] === undefined) {
    return { kind: 'home' };
  }
  if (m[1] === 'setup' && m[2] === undefined) {
    return { kind: 'setup' };
  }
  const section = SECTIONS.find((s) => s.key === m[1]);
  if (section === undefined) {
    return { kind: 'notFound' };
  }
  return m[2] === undefined ? { kind: 'section', key: section.key } : { kind: 'section', key: section.key, id: m[2] };
}
