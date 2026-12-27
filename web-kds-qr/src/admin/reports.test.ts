import { describe, expect, it } from 'vitest';
import { publishRows, salesRollupRows, shownReport } from './reports';

describe('PublishStatus', () => {
  it('showsResultPerLocation', () => {
    const stores = [
      { id: 'east', name: 'East' },
      { id: 'west', name: 'West' },
    ];
    const result = {
      runs: [
        { locationId: 'east', runId: 'r1', added: 2, changed: 1, deactivated: 0, menuVersion: 9 },
        { locationId: 'west', runId: 'r2', added: 0, changed: 0, deactivated: 0, menuVersion: 4 },
      ],
    };
    expect(publishRows(stores, result)).toEqual([
      { name: 'East', status: 'Published', detail: '2 added, 1 changed, 0 removed' },
      { name: 'West', status: 'Unchanged', detail: 'Nothing to update' },
    ]);
  });
});

describe('SalesReport', () => {
  it('rollupPerCurrencyNeverMixed', () => {
    const report = {
      from: '2026-12-01',
      to: '2026-12-01',
      stores: [],
      rollups: [
        { currency: 'USD', total: { netCents: 123456, taxCents: 1000, tipsCents: 250, collectedCents: 124706, orders: 10 } },
        { currency: 'CAD', total: { netCents: 5000, taxCents: 650, tipsCents: 0, collectedCents: 5650, orders: 1 } },
      ],
    };
    expect(salesRollupRows(report)).toEqual([
      { currency: 'USD', net: '$1,234.56', tax: '$10.00', tips: '$2.50', collected: '$1,247.06', orders: 10 },
      { currency: 'CAD', net: 'CA$50.00', tax: 'CA$6.50', tips: 'CA$0.00', collected: 'CA$56.50', orders: 1 },
    ]);
  });

  it('totalsShowOnlyForTheDatesAndStoresPicked', () => {
    const total = { netCents: 100, taxCents: 0, tipsCents: 0, collectedCents: 100, orders: 1 };
    const report = { from: '2026-12-01', to: '2026-12-02', stores: [{ locationId: 'east', name: 'East', currency: 'USD', total }], rollups: [] };
    expect(shownReport(report, '2026-12-01', '2026-12-02', new Set(['east']))).toBe(report);
    expect(shownReport(report, '2026-12-02', '2026-12-02', new Set(['east']))).toBeNull();
    expect(shownReport(report, '2026-12-01', '2026-12-03', new Set(['east']))).toBeNull();
    expect(shownReport(report, '2026-12-01', '2026-12-02', new Set(['west']))).toBeNull();
    expect(shownReport(report, '2026-12-01', '2026-12-02', new Set(['east', 'west']))).toBeNull();
    expect(shownReport(null, '2026-12-01', '2026-12-02', new Set(['east']))).toBeNull();
  });
});
