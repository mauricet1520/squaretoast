package com.squaretoast.payment;

import com.squaretoast.domain.money.CurrencyCode;
import com.squaretoast.domain.money.Money;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * What a guest check still owes, computed only from server data: its part of the order from {@link OrderTotals} (its
 * share of each line, of the order's discounts and comps, of service charges, and tax on what it carries), minus
 * payments already made or in flight. The tip is never part of the balance and is never taxed.
 */
@Component
class CheckBalance {

    record Owed(Money subtotal, Money discounts, Money comps, Money serviceCharges, Money tax, Money alreadyPaid, Money due,
                List<LineShare> lines) {

        /** What the check costs before any payment: subtotal less discounts and comps, plus charges and tax. */
        Money total() {
            return subtotal.minus(discounts).minus(comps).plus(serviceCharges).plus(tax);
        }
    }

    /** This check's exact cents of one order line. */
    record LineShare(UUID lineId, long cents) {}

    private record Target(UUID order, UUID location) {}

    private final JdbcClient db;
    private final OrderTotals totals;

    CheckBalance(JdbcClient db, OrderTotals totals) {
        this.db = db;
        this.totals = totals;
    }

    /** Throws {@link PaymentException.NotFound} unless the check belongs to {@code location}. */
    Owed owed(UUID checkId, UUID location, UUID excludingIdempotencyKey) {
        Target t = db.sql("select g.order_id, o.location_id from guest_check g join orders o on o.id = g.order_id where g.id = ?")
                .params(checkId)
                .query((rs, n) -> new Target(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)))
                .optional()
                .filter(x -> x.location().equals(location))
                .orElseThrow(PaymentException.NotFound::new);
        OrderTotals.Totals order = totals.of(t.order());
        CurrencyCode currency = order.currency();
        OrderTotals.Part part = order.part(checkId);

        long paid = db.sql("""
                select coalesce(sum(amount_cents - tip_cents), 0) from payment
                where (check_id = ? or claim_check_id = ?) and (status = 'SUCCEEDED'
                   or (status in ('PENDING', 'REQUIRES_ACTION') and idempotency_key <> ?))""")
                .params(checkId, checkId, excludingIdempotencyKey).query(Long.class).single();

        Money alreadyPaid = Money.ofCents(paid, currency);
        Money subtotal = Money.ofCents(part.subtotal(), currency);
        Money discountMoney = Money.ofCents(part.discounts(), currency);
        Money compMoney = Money.ofCents(part.comps(), currency);
        Money chargeMoney = Money.ofCents(part.serviceCharges(), currency);
        Money tax = Money.ofCents(part.tax(), currency);
        Money due = subtotal.minus(discountMoney).minus(compMoney).plus(chargeMoney).plus(tax).minus(alreadyPaid);
        List<LineShare> shares = part.lines().stream().map(s -> new LineShare(s.lineId(), s.cents())).toList();
        return new Owed(subtotal, discountMoney, compMoney, chargeMoney, tax, alreadyPaid, due, shares);
    }
}
