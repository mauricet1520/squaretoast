// Turns publish results and the B14 sales report into display rows. Money is formatted from integer cents, and
// totals are only ever shown per currency: the server rolls up per currency and nothing here adds across them.

import { formatCents } from '../shared/money';

export type Run = { locationId: string; runId: string; added: number; changed: number; deactivated: number; menuVersion: number };
export type PublishRow = { name: string; status: 'Published' | 'Unchanged'; detail: string };

export function publishRows(stores: readonly { id: string; name: string }[], result: { runs: readonly Run[] }): PublishRow[] {
  return result.runs.map((r) => {
    const name = stores.find((s) => s.id === r.locationId)?.name ?? r.locationId;
    return r.added + r.changed + r.deactivated === 0
      ? { name, status: 'Unchanged', detail: 'Nothing to update' }
      : { name, status: 'Published', detail: `${r.added} added, ${r.changed} changed, ${r.deactivated} removed` };
  });
}

export type Totals = { netCents: number; taxCents: number; tipsCents: number; collectedCents: number; orders: number };
export type SalesReport = {
  from: string;
  to: string;
  stores: readonly { locationId: string; name: string; currency: string; total: Totals }[];
  rollups: readonly { currency: string; total: Totals }[];
};
export type SalesRow = { currency: string; net: string; tax: string; tips: string; collected: string; orders: number };

export function salesRow(currency: string, t: Totals): SalesRow {
  return {
    currency,
    net: formatCents(t.netCents, currency),
    tax: formatCents(t.taxCents, currency),
    tips: formatCents(t.tipsCents, currency),
    collected: formatCents(t.collectedCents, currency),
    orders: t.orders,
  };
}

/** The report, only while the dates and stores picked are the ones it was run for, so totals never sit under other dates. */
export function shownReport(report: SalesReport | null, from: string, to: string, picked: ReadonlySet<string>): SalesReport | null {
  if (report === null || report.from !== from || report.to !== to) return null;
  return report.stores.length === picked.size && report.stores.every((s) => picked.has(s.locationId)) ? report : null;
}

export function salesRollupRows(report: SalesReport): SalesRow[] {
  return report.rollups.map((r) => salesRow(r.currency, r.total));
}
