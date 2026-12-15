import { describe, expect, it } from 'vitest';
import type { Grant } from './nav';
import { canEditJobs, jobBody } from './jobs';

const g = (scopeKind: Grant['scopeKind'], scopeId: string, ...permissions: string[]): Grant => ({ scopeKind, scopeId, permissions });

describe('Jobs', () => {
  it('editHiddenWithoutMerchantStaffManage', () => {
    expect(canEditJobs([g('LOCATION', 'east', 'STAFF_MANAGE')])).toBe(false);
    expect(canEditJobs([g('GROUP', 'coast', 'STAFF_MANAGE')])).toBe(false);
    expect(canEditJobs([g('MERCHANT', 'm', 'MENU_EDIT')])).toBe(false);
    expect(canEditJobs([g('MERCHANT', 'm', 'STAFF_MANAGE')])).toBe(true);
  });

  it('builds a job body with the default wage in cents', () => {
    expect(jobBody({ name: ' Server ', tipped: true, isManager: false, isSupervisor: false, boh: false, wage: '2.13', currency: 'USD' }))
      .toEqual({ body: { name: 'Server', tipped: true, isManager: false, isSupervisor: false, boh: false, defaultWageCents: 213, defaultWageCurrency: 'USD' } });
    expect(jobBody({ name: '', tipped: false, isManager: false, isSupervisor: false, boh: false, wage: '10', currency: 'USD' }))
      .toEqual({ error: 'Enter a job name' });
    expect(jobBody({ name: 'Cook', tipped: false, isManager: false, isSupervisor: false, boh: true, wage: '10.999', currency: 'USD' }))
      .toEqual({ error: 'Enter a wage like 15.50' });
  });
});
