// Jobs are merchant-wide: any staff manager may list them, only a merchant-wide STAFF_MANAGE may change them.

import type { Grant } from './nav';
import { wageField } from './staff';

export function canEditJobs(grants: readonly Grant[]): boolean {
  return grants.some((g) => g.scopeKind === 'MERCHANT' && g.permissions.includes('STAFF_MANAGE'));
}

export type JobForm = { name: string; tipped: boolean; isManager: boolean; isSupervisor: boolean; boh: boolean; wage: string; currency: string };

export function jobBody(f: JobForm): { body: Record<string, unknown> } | { error: string } {
  const name = f.name.trim();
  if (name === '') {
    return { error: 'Enter a job name' };
  }
  const wage = wageField(f.wage);
  if ('error' in wage) {
    return wage;
  }
  return {
    body: { name, tipped: f.tipped, isManager: f.isManager, isSupervisor: f.isSupervisor, boh: f.boh, defaultWageCents: wage.cents, defaultWageCurrency: f.currency },
  };
}
