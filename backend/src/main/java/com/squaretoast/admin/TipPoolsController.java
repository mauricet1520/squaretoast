package com.squaretoast.admin;

import com.squaretoast.admin.PaidTime.Brk;
import com.squaretoast.domain.labor.TipDistributor;
import com.squaretoast.domain.labor.TipShare;
import com.squaretoast.domain.money.CurrencyCode;
import com.squaretoast.domain.money.Money;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Slice B11: a store's tip-pool rule, and closing its tips for a business day.
 * <ul>
 *   <li>Changing the rule needs TIPS_MANAGE at the store; reading needs TIPS_MANAGE or REPORTS_LABOR. A store the caller
 *       has no grant over is 404.</li>
 *   <li>FLSA: a manager or supervisor job never receives. At a tip-credit store only tipped, front-of-house jobs may.</li>
 *   <li>A rule change is a new row, never an edit, so a closed pool keeps pointing at the rule it used. Audited.</li>
 *   <li>A day runs from local midnight to midnight at the store. Its tips are those on succeeded payments whose order was
 *       sold that day (guest orders: opened that day), not yet in a pool. Its hours are the paid seconds (B10 break rules)
 *       worked that day on the receiving jobs, clipped at midnight. A person barred by FLSA that day is skipped, with the
 *       reason.</li>
 *   <li>Preview and close run the same code. Close needs TIPS_MANAGE, the rule in force, a day that has ended and has no
 *       open or doubtful time, and locks the store's day so two closes never interleave. A closed pool never changes.</li>
 * </ul>
 */
@RestController
class TipPoolsController {

    static final int MAX_POINTS = 1000;

    record PolicyJob(@Nullable UUID jobId, @Nullable Integer points) {}

    record PolicyBody(@Nullable String basis, @Nullable List<PolicyJob> jobs) {}

    record JobView(UUID jobId, String name, int points) {}

    record PolicyView(UUID id, UUID locationId, String basis, List<JobView> jobs) {}

    record Close(@Nullable UUID locationId, @Nullable String date, @Nullable UUID policyId) {}

    record MemberView(UUID employeeId, String displayName, long seconds, long weight, long shareCents) {}

    record SkipView(UUID employeeId, String displayName, String reason) {}

    record PoolView(@Nullable UUID poolId, @Nullable Integer seq, UUID locationId, LocalDate date, UUID policyId, String basis,
                    String currency, long tipsCents, long refundedCents, List<MemberView> members, List<SkipView> skipped,
                    List<String> warnings) {}

    private record JobFacts(UUID merchantId, boolean tipped, boolean manager, boolean supervisor, boolean boh) {}

    private record Store(ZoneId zone, String currency, boolean tipCredit) {}

    private record Tip(UUID paymentId, long cents, String currency) {}

    private record Entry(UUID id, UUID employeeId, String displayName, UUID jobId, Instant in, @Nullable Instant out,
                         boolean needsReview) {}

    private record Person(boolean owner, boolean boss, boolean boh, String jobs) {}

    /**
     * One day's pool as it would close now, and what blocks closing it. For an adjustment pool, {@code first} is the day's
     * first pool, whose members and weights it reuses, and {@code refunds} are pooled tips refunded since.
     */
    private record Computed(PoolView view, List<Tip> tips, List<Tip> refunds, Map<UUID, Person> people, Instant start,
                            Instant end, List<String> blockers, @Nullable UUID first) {}

    private record First(UUID id, UUID policy, String basis, String currency, Instant start, Instant end, int lastSeq) {}

    private final JdbcClient db;
    private final AdminAccess access;
    private final AuditLog audit;

    TipPoolsController(JdbcClient db, AdminAccess access, AuditLog audit) {
        this.db = db;
        this.access = access;
        this.audit = audit;
    }

    // ------------------------------------------------------------------------------------------------ policy

    @GetMapping(path = "/admin/tip-policy", version = "1")
    PolicyView policy(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @RequestParam UUID location) {
        requireReader(admin, location);
        UUID id = currentPolicy(location);
        if (id == null) {
            throw AdminDenied.notFound();
        }
        return view(id);
    }

    @PutMapping(path = "/admin/tip-policy", version = "1")
    @Transactional
    ResponseEntity<PolicyView> setPolicy(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin,
                                         @RequestParam UUID location, @RequestBody PolicyBody body) {
        if (!access.atVisibleStore(admin, location).contains(Permission.TIPS_MANAGE)) {
            throw AdminDenied.forbidden();
        }
        String basis = body.basis();
        List<PolicyJob> jobs = body.jobs();
        if (basis == null || !(basis.equals("HOURS") || basis.equals("POINTS")) || jobs == null || jobs.isEmpty()) {
            throw AdminDenied.unprocessable();
        }
        // the store row FOR UPDATE: two changes at once, or a change racing a switch to tip credit, run one at a time
        boolean tipCredit = db.sql("select uses_tip_credit from location where id = ? for update").params(location)
                .query(Boolean.class).single();
        Set<UUID> seen = new HashSet<>();
        for (PolicyJob j : jobs) {
            UUID jobId = j.jobId();
            Integer points = j.points();
            if (jobId == null || points == null || points < 1 || points > MAX_POINTS || !seen.add(jobId)) {
                throw AdminDenied.unprocessable();
            }
            JobFacts f = db.sql("select merchant_id, tipped, is_manager, is_supervisor, boh from job where id = ?").params(jobId)
                    .query((rs, n) -> new JobFacts(rs.getObject(1, UUID.class), rs.getBoolean(2), rs.getBoolean(3),
                            rs.getBoolean(4), rs.getBoolean(5)))
                    .optional().orElseThrow(AdminDenied::unprocessable);
            if (!f.merchantId().equals(admin.merchantId()) || f.manager() || f.supervisor()
                    || (tipCredit && (f.boh() || !f.tipped()))) {
                throw AdminDenied.unprocessable();
            }
        }
        UUID before = currentPolicy(location);
        UUID id = UUID.randomUUID();
        // clock_timestamp, taken after the store lock: the newest rule by time is also the last one committed
        db.sql("insert into tip_policy(id, location_id, basis, created_by, created_at) values (?, ?, ?, ?, clock_timestamp())")
                .params(id, location, basis, admin.userId()).update();
        for (PolicyJob j : jobs) {
            db.sql("insert into tip_policy_job(policy_id, job_id, points) values (?, ?, ?)")
                    .params(Arrays.asList(id, j.jobId(), j.points())).update();
        }
        PolicyView after = view(id);
        audit.record(new AuditLog.Entry(admin.merchantId(), location, AuditLog.Actor.user(admin.userId()), null,
                "TIP_POLICY_CHANGED", "tip_policy", id, before == null ? null : fields(view(before)), fields(after)));
        return ResponseEntity.ok(after);
    }

    // ------------------------------------------------------------------------------------------------ pools

    @GetMapping(path = "/admin/tip-pools/preview", version = "1")
    @Transactional(readOnly = true)
    PoolView preview(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @RequestParam UUID location,
                     @RequestParam String date) {
        requireReader(admin, location);
        LocalDate day = date(date);
        First first = first(location, day);
        if (first != null) {
            return adjustment(location, day, first).view();
        }
        UUID policy = currentPolicy(location);
        if (policy == null) {
            throw AdminDenied.conflict();
        }
        return compute(location, day, policy).view();
    }

    @PostMapping(path = "/admin/tip-pools/close", version = "1")
    @Transactional
    ResponseEntity<PoolView> close(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @RequestBody Close body) {
        UUID location = body.locationId();
        UUID policy = body.policyId();
        if (location == null || policy == null) {
            throw AdminDenied.unprocessable();
        }
        if (!access.atVisibleStore(admin, location).contains(Permission.TIPS_MANAGE)) {
            throw AdminDenied.forbidden();
        }
        LocalDate day = date(body.date());
        // Lock order: the would-be members' person rows (FOR SHARE), then the store's day (FOR UPDATE). Time edits and
        // punches lock the person, then the day, so neither side can hold what the other waits for.
        First guess = first(location, day);
        if (!policy.equals(guess == null ? currentPolicy(location) : guess.policy())) {
            throw AdminDenied.conflict();
        }
        Set<UUID> locked = lockPeople(guess == null ? memberIds(compute(location, day, policy).view())
                : db.sql("select employee_id from tip_pool_member where pool_id = ?").params(guess.id()).query(UUID.class).list());
        db.sql("insert into tip_pool_day(location_id, business_date) values (?, ?) on conflict do nothing").params(location, day)
                .update();
        db.sql("select location_id from tip_pool_day where location_id = ? and business_date = ? for update").params(location, day)
                .query(UUID.class).single();
        First first = first(location, day);
        Computed c;
        if (first == null) {
            if (!policy.equals(currentPolicy(location))) {
                throw AdminDenied.conflict();
            }
            c = compute(location, day, policy);
            if (!c.blockers().isEmpty() || c.view().members().isEmpty() || c.view().tipsCents() == 0) {
                throw AdminDenied.conflict();
            }
        } else {
            // an adjustment: the same rule and weights as the day's first pool; only new tips or refunds to record
            c = adjustment(location, day, first);
            if (!policy.equals(first.policy()) || !c.blockers().isEmpty()
                    || (c.view().tipsCents() == 0 && c.refunds().isEmpty())) {
                throw AdminDenied.conflict();
            }
        }
        PoolView v = c.view();
        if (!locked.containsAll(memberIds(v))) {
            throw AdminDenied.conflict(); // someone joined the day while we waited for the lock: preview again
        }
        UUID poolId = UUID.randomUUID();
        int seq = first == null ? 1 : first.lastSeq() + 1;
        db.sql("""
                insert into tip_pool(id, location_id, period_start, period_end, distribution_basis, merchant_id, policy_id,
                                     business_date, seq, tips_cents, refunded_cents, currency)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(poolId, location, Timestamp.from(c.start()), Timestamp.from(c.end()), v.basis(), admin.merchantId(), policy,
                        day, seq, v.tipsCents(), v.refundedCents(), v.currency())
                .update();
        UUID firstId = c.first();
        for (MemberView m : v.members()) {
            if (firstId != null) {
                db.sql("""
                        insert into tip_pool_member(pool_id, employee_id, role_snapshot, is_manager_snapshot, is_supervisor_snapshot,
                          owner_equity_bps_snapshot, owner_active_mgmt_snapshot, boh_snapshot, hours_x100, seconds, weight,
                          share_cents)
                        select ?, employee_id, role_snapshot, false, false, owner_equity_bps_snapshot, owner_active_mgmt_snapshot,
                               boh_snapshot, hours_x100, seconds, weight, ?
                        from tip_pool_member where pool_id = ? and employee_id = ?""")
                        .params(poolId, m.shareCents(), firstId, m.employeeId()).update();
                continue;
            }
            Person p = c.people().get(m.employeeId());
            db.sql("""
                    insert into tip_pool_member(pool_id, employee_id, role_snapshot, is_manager_snapshot, is_supervisor_snapshot,
                      owner_equity_bps_snapshot, owner_active_mgmt_snapshot, boh_snapshot, hours_x100, seconds, weight, share_cents)
                    select ?, e.id, ?, false, false, e.owner_equity_bps, e.owner_active_mgmt, ?, ?, ?, ?, ?
                    from employee e where e.id = ?""")
                    .params(poolId, p == null ? "" : p.jobs(), p != null && p.boh(), Math.toIntExact(m.seconds() / 36), m.seconds(),
                            m.weight(), m.shareCents(), m.employeeId())
                    .update();
        }
        for (Tip t : c.tips()) {
            db.sql("insert into tip_pool_payment(pool_id, payment_id, tip_cents) values (?, ?, ?)")
                    .params(poolId, t.paymentId(), t.cents()).update();
        }
        for (Tip t : c.refunds()) {
            db.sql("insert into tip_pool_refund(pool_id, payment_id, tip_cents) values (?, ?, ?)")
                    .params(poolId, t.paymentId(), t.cents()).update();
        }
        db.sql("update tip_pool set closed_at = now(), closed_by = ? where id = ?").params(admin.userId(), poolId).update();
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("date", day.toString());
        after.put("seq", seq);
        after.put("tipsCents", v.tipsCents());
        after.put("refundedCents", v.refundedCents());
        after.put("currency", v.currency());
        after.put("shares", v.members().stream()
                .map(m -> Map.of("employeeId", m.employeeId().toString(), "shareCents", m.shareCents())).toList());
        audit.record(new AuditLog.Entry(admin.merchantId(), location, AuditLog.Actor.user(admin.userId()), null, "TIP_POOL_CLOSED",
                "tip_pool", poolId, null, after));
        return ResponseEntity.status(HttpStatus.CREATED).body(new PoolView(poolId, seq, location, day, policy, v.basis(),
                v.currency(), v.tipsCents(), v.refundedCents(), v.members(), v.skipped(), v.warnings()));
    }

    @GetMapping(path = "/admin/tip-pools", version = "1")
    @Transactional(readOnly = true)
    List<PoolView> pools(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @RequestParam UUID location,
                         @RequestParam String from, @RequestParam String to) {
        requireReader(admin, location);
        record Head(UUID id, int seq, LocalDate date, UUID policy, String basis, String currency, long tips, long refunded) {}
        List<Head> heads = db.sql("""
                select id, seq, business_date, policy_id, distribution_basis, currency, tips_cents, refunded_cents from tip_pool
                where location_id = ? and business_date between ? and ? and closed_at is not null
                order by business_date, seq""")
                .params(location, date(from), date(to))
                .query((rs, n) -> new Head(rs.getObject(1, UUID.class), rs.getInt(2), rs.getObject(3, LocalDate.class),
                        rs.getObject(4, UUID.class), rs.getString(5), rs.getString(6), rs.getLong(7), rs.getLong(8)))
                .list();
        List<PoolView> out = new ArrayList<>();
        for (Head h : heads) {
            List<MemberView> members = db.sql("""
                    select m.employee_id, e.display_name, m.seconds, m.weight, m.share_cents from tip_pool_member m
                    join employee e on e.id = m.employee_id where m.pool_id = ? order by e.display_name, m.employee_id""")
                    .params(h.id())
                    .query((rs, n) -> new MemberView(rs.getObject(1, UUID.class), rs.getString(2), rs.getLong(3), rs.getLong(4),
                            rs.getLong(5)))
                    .list();
            out.add(new PoolView(h.id(), h.seq(), location, h.date(), h.policy(), h.basis(), h.currency(), h.tips(), h.refunded(),
                    members,
                    List.of(), List.of()));
        }
        return out;
    }

    // ------------------------------------------------------------------------------------------------ the day's pool

    private Computed compute(UUID location, LocalDate day, UUID policy) {
        Store store = db.sql("select timezone, currency, uses_tip_credit from location where id = ?").params(location)
                .query((rs, n) -> new Store(ZoneId.of(rs.getString(1)), rs.getString(2), rs.getBoolean(3))).single();
        Instant start = day.atStartOfDay(store.zone()).toInstant();
        Instant end = day.plusDays(1).atStartOfDay(store.zone()).toInstant();
        Instant now = now();

        // the rule must still hold today: the store may have started taking a tip credit since it was set
        String basis = db.sql("select basis from tip_policy where id = ?").params(policy).query(String.class).single();
        Map<UUID, Integer> points = new HashMap<>();
        record PolicyRow(UUID job, int points, boolean tipped, boolean boss, boolean boh) {}
        List<PolicyRow> rows = db.sql("""
                select p.job_id, p.points, j.tipped, j.is_manager or j.is_supervisor, j.boh from tip_policy_job p
                join job j on j.id = p.job_id where p.policy_id = ?""").params(policy)
                .query((rs, n) -> new PolicyRow(rs.getObject(1, UUID.class), rs.getInt(2), rs.getBoolean(3), rs.getBoolean(4),
                        rs.getBoolean(5)))
                .list();
        for (PolicyRow r : rows) {
            if (r.boss() || (store.tipCredit() && (r.boh() || !r.tipped()))) {
                throw AdminDenied.conflict();
            }
            points.put(r.job(), basis.equals("POINTS") ? r.points() : 1);
        }

        List<Tip> tips = changes(location, day, store.currency()).stream().filter(t -> t.cents() > 0).toList();
        long tipsCents = sum(tips);

        List<Entry> entries = db.sql("""
                select t.id, t.employee_id, e.display_name, a.job_id, t.clock_in, t.clock_out, t.needs_review
                from time_entry t join employee e on e.id = t.employee_id join employee_job a on a.id = t.employee_job_id
                where t.location_id = ? and t.voided_at is null and t.clock_in < ? and coalesce(t.clock_out, 'infinity') > ?
                order by t.clock_in, t.id""")
                .params(location, Timestamp.from(end), Timestamp.from(start))
                .query((rs, n) -> {
                    Timestamp out = rs.getTimestamp(6);
                    return new Entry(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
                            rs.getObject(4, UUID.class), rs.getTimestamp(5).toInstant(), out == null ? null : out.toInstant(),
                            rs.getBoolean(7));
                })
                .list();
        Map<UUID, List<Brk>> breaks = PaidTime.breaksOf(db, entries.stream().map(Entry::id).toList());

        List<String> blockers = new ArrayList<>();
        if (now.isBefore(end)) {
            blockers.add("the day has not ended");
        }
        // an unplaced punch may be a missing shift, and no shift can be added to the day once it is closed
        db.sql("""
                select distinct e.display_name, e.id from punch p join employee e on e.id = p.employee_id
                where p.location_id = ? and p.needs_review and p.resolved_at is null and not p.applied and p.at >= ? and p.at < ?
                order by e.display_name, e.id""")
                .params(location, Timestamp.from(start), Timestamp.from(end)).query((rs, n) -> rs.getString(1)).list()
                .forEach(name -> blockers.add(name + " has an offline punch to review"));
        Map<UUID, long[]> secondsAndWeight = new TreeMap<>(Comparator.comparing(UUID::toString));
        Map<UUID, String> names = new HashMap<>();
        for (Entry e : entries) {
            List<Brk> bs = breaks.getOrDefault(e.id(), List.of());
            Instant clockOut = e.out();
            if (clockOut == null) {
                blockers.add(e.displayName() + " is still clocked in");
            } else if (e.needsReview() || bs.stream().anyMatch(Brk::doubtful)) {
                blockers.add(e.displayName() + " has time that needs review");
            }
            Integer pts = points.get(e.jobId());
            if (pts == null) {
                continue;
            }
            Instant out = clockOut == null ? now : clockOut;
            Instant from = e.in().isAfter(start) ? e.in() : start;
            Instant until = out.isBefore(end) ? out : end;
            if (!until.isAfter(from)) {
                continue;
            }
            long secs = Math.max(0, PaidTime.paidSeconds(from, until, bs));
            long[] sw = secondsAndWeight.computeIfAbsent(e.employeeId(), k -> new long[2]);
            sw[0] = Math.addExact(sw[0], secs);
            sw[1] = Math.addExact(sw[1], Math.multiplyExact(secs, pts.longValue()));
            names.put(e.employeeId(), e.displayName());
        }

        Map<UUID, Person> people = people(location, secondsAndWeight.keySet(), start, end);
        List<SkipView> skipped = new ArrayList<>();
        List<TipShare> shares = new ArrayList<>();
        Map<UUID, long[]> kept = new LinkedHashMap<>();
        for (Map.Entry<UUID, long[]> sw : secondsAndWeight.entrySet()) {
            UUID id = sw.getKey();
            Person p = people.get(id);
            String name = names.getOrDefault(id, "");
            if (p == null) {
                continue;
            }
            if (p.owner()) {
                skipped.add(new SkipView(id, name, "owner of 20% or more in active management"));
            } else if (p.boss()) {
                skipped.add(new SkipView(id, name, "holds a manager or supervisor job at this store"));
            } else if (p.boh() && store.tipCredit()) {
                skipped.add(new SkipView(id, name, "back-of-house job at a tip-credit store"));
            } else if (sw.getValue()[1] > 0) {
                kept.put(id, sw.getValue());
                shares.add(new TipShare(id, sw.getValue()[1]));
            }
        }
        Map<UUID, Money> split = shares.isEmpty() || tipsCents == 0 ? Map.of()
                : TipDistributor.distribute(Money.ofCents(tipsCents, CurrencyCode.of(store.currency())), shares);
        List<MemberView> members = new ArrayList<>();
        kept.forEach((id, sw) -> {
            Money share = split.get(id);
            members.add(new MemberView(id, names.getOrDefault(id, ""), sw[0], sw[1], share == null ? 0 : share.cents()));
        });
        members.sort(Comparator.comparing(MemberView::displayName).thenComparing(m -> m.employeeId().toString()));
        skipped.sort(Comparator.comparing(SkipView::displayName).thenComparing(k -> k.employeeId().toString()));
        PoolView view = new PoolView(null, null, location, day, policy, basis, store.currency(), tipsCents, 0, members, skipped,
                List.copyOf(blockers));
        return new Computed(view, tips, List.of(), people, start, end, blockers, null);
    }

    /** The day's first closed pool and the day's last sequence number, or null when none is closed yet. */
    private @Nullable First first(UUID location, LocalDate day) {
        return db.sql("""
                select p.id, p.policy_id, p.distribution_basis, p.currency, p.period_start, p.period_end,
                       (select max(seq) from tip_pool where location_id = p.location_id and business_date = p.business_date)
                from tip_pool p where p.location_id = ? and p.business_date = ? and p.seq = 1 and p.closed_at is not null""")
                .params(location, day)
                .query((rs, n) -> new First(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
                        rs.getString(4), rs.getTimestamp(5).toInstant(), rs.getTimestamp(6).toInstant(), rs.getInt(7)))
                .optional().orElse(null);
    }

    /**
     * Tips for a closed day that came in or rose since, split by its first pool's frozen weights; and tips refunded or cut
     * since. Someone barred by FLSA since the close (say, now a 20% owner in active management) is skipped and the rest
     * share their part, since the database will not seat them in a new pool.
     */
    private Computed adjustment(UUID location, LocalDate day, First first) {
        List<Tip> changes = changes(location, day, first.currency());
        List<Tip> tips = changes.stream().filter(t -> t.cents() > 0).toList();
        List<Tip> refunds = changes.stream().filter(t -> t.cents() < 0)
                .map(t -> new Tip(t.paymentId(), -t.cents(), t.currency())).toList();
        long tipsCents = sum(tips);
        long refunded = sum(refunds);
        boolean tipCredit = db.sql("select uses_tip_credit from location where id = ?").params(location).query(Boolean.class).single();
        record Frozen(UUID id, String name, long seconds, long weight) {}
        List<Frozen> frozen = db.sql("""
                select m.employee_id, e.display_name, m.seconds, m.weight from tip_pool_member m
                join employee e on e.id = m.employee_id where m.pool_id = ? order by e.display_name, m.employee_id""")
                .params(first.id())
                .query((rs, n) -> new Frozen(rs.getObject(1, UUID.class), rs.getString(2), rs.getLong(3), rs.getLong(4))).list();
        Map<UUID, Person> people = people(location, frozen.stream().map(Frozen::id).collect(java.util.stream.Collectors.toSet()),
                first.start(), first.end());
        List<SkipView> skipped = new ArrayList<>();
        List<Frozen> kept = new ArrayList<>();
        for (Frozen f : frozen) {
            Person p = people.get(f.id());
            if (p == null) {
                skipped.add(new SkipView(f.id(), f.name(), "no longer on record at this store for that day"));
            } else if (p.owner()) {
                skipped.add(new SkipView(f.id(), f.name(), "owner of 20% or more in active management"));
            } else if (p.boss()) {
                skipped.add(new SkipView(f.id(), f.name(), "holds a manager or supervisor job at this store"));
            } else if (p.boh() && tipCredit) {
                skipped.add(new SkipView(f.id(), f.name(), "back-of-house job at a tip-credit store"));
            } else {
                kept.add(f);
            }
        }
        List<TipShare> shares = kept.stream().filter(f -> f.weight() > 0).map(f -> new TipShare(f.id(), f.weight())).toList();
        Map<UUID, Money> split = shares.isEmpty() || tipsCents == 0 ? Map.of()
                : TipDistributor.distribute(Money.ofCents(tipsCents, CurrencyCode.of(first.currency())), shares);
        List<MemberView> members = new ArrayList<>();
        for (Frozen f : kept) {
            Money share = split.get(f.id());
            members.add(new MemberView(f.id(), f.name(), f.seconds(), f.weight(), share == null ? 0 : share.cents()));
        }
        List<String> warnings = new ArrayList<>();
        warnings.add("the day is closed: new tips are split by its frozen hours");
        if (refunded > 0) {
            warnings.add("refunded or cut after close: " + refunded + " cents, recorded and not taken back from shares");
        }
        List<String> blockers = new ArrayList<>();
        if (tipsCents > 0 && shares.isEmpty()) {
            blockers.add("nobody from the closed pool may receive these tips");
        }
        PoolView view = new PoolView(null, null, location, day, first.policy(), first.basis(), first.currency(), tipsCents,
                refunded, members, skipped, List.copyOf(warnings));
        return new Computed(view, tips, refunds, people, first.start(), first.end(), blockers, first.id());
    }

    /**
     * Per payment on orders sold that day at the store: what it should have in pools now (its tip if it succeeded, else
     * nothing) less what is already pooled. Positive is a new or raised tip, negative a refund or cut; zero rows are left
     * out. 409 if one is in another currency.
     */
    private List<Tip> changes(UUID location, LocalDate day, String currency) {
        List<Tip> out = db.sql("""
                select p.id, p.currency,
                       (case when p.status = 'SUCCEEDED' then p.tip_cents else 0 end)
                       - coalesce((select sum(t.tip_cents) from tip_pool_payment t where t.payment_id = p.id), 0)
                       + coalesce((select sum(r.tip_cents) from tip_pool_refund r where r.payment_id = p.id), 0)
                from payment p
                join guest_check g on g.id = coalesce(p.check_id, p.claim_check_id)
                join orders o on o.id = g.order_id join location l on l.id = o.location_id
                where o.location_id = ? and coalesce(o.sold_on, cast(o.opened_at at time zone l.timezone as date)) = ?
                order by p.id""")
                .params(location, day)
                .query((rs, n) -> new Tip(rs.getObject(1, UUID.class), rs.getLong(3), rs.getString(2))).list()
                .stream().filter(t -> t.cents() != 0).toList();
        for (Tip t : out) {
            if (!t.currency().equals(currency)) {
                throw AdminDenied.conflict();
            }
        }
        return out;
    }

    private static List<UUID> memberIds(PoolView v) {
        return v.members().stream().map(MemberView::employeeId).toList();
    }

    /** Takes the people's rows FOR SHARE in id order, the first lock a close takes; returns the ids locked. */
    private Set<UUID> lockPeople(List<UUID> ids) {
        if (ids.isEmpty()) {
            return Set.of();
        }
        return new HashSet<>(db.sql("select id from employee where id = any(?::uuid[]) order by id for share")
                .params((Object) ids.stream().map(UUID::toString).toArray(String[]::new)).query(UUID.class).list());
    }

    private static long sum(List<Tip> tips) {
        long total = 0;
        for (Tip t : tips) {
            total = Math.addExact(total, t.cents());
        }
        return total;
    }

    /** FLSA facts per person for the day: jobs held at the store then (or with time worked there then), and owner status. */
    private Map<UUID, Person> people(UUID location, Set<UUID> ids, Instant start, Instant end) {
        Map<UUID, Person> out = new HashMap<>();
        if (ids.isEmpty()) {
            return out;
        }
        db.sql("""
                select e.id, e.owner_equity_bps >= 2000 and e.owner_active_mgmt, bool_or(j.is_manager or j.is_supervisor),
                       bool_or(j.boh), string_agg(j.name, ', ' order by j.name)
                from employee e join employee_job a on a.employee_id = e.id and a.location_id = ? join job j on j.id = a.job_id
                where e.id = any(?::uuid[])
                  and ((a.started_at < ? and (a.ended_at is null or a.ended_at > ?))
                       or exists (select 1 from time_entry t where t.employee_job_id = a.id and t.voided_at is null
                                  and t.clock_in < ? and coalesce(t.clock_out, 'infinity') > ?))
                group by e.id, e.owner_equity_bps, e.owner_active_mgmt""")
                .params(location, ids.stream().map(UUID::toString).toArray(String[]::new), Timestamp.from(end),
                        Timestamp.from(start), Timestamp.from(end), Timestamp.from(start))
                .query((rs, n) -> new Object[] {rs.getObject(1, UUID.class),
                        new Person(rs.getBoolean(2), rs.getBoolean(3), rs.getBoolean(4), rs.getString(5))})
                .list()
                .forEach(r -> out.put((UUID) r[0], (Person) r[1]));
        return out;
    }

    // ------------------------------------------------------------------------------------------------ helpers

    private void requireReader(AdminPrincipal admin, UUID location) {
        Set<Permission> held = access.atVisibleStore(admin, location);
        if (!held.contains(Permission.TIPS_MANAGE) && !held.contains(Permission.REPORTS_LABOR)) {
            throw AdminDenied.forbidden();
        }
    }

    private @Nullable UUID currentPolicy(UUID location) {
        return db.sql("select id from tip_policy where location_id = ? order by created_at desc, id desc limit 1")
                .params(location).query(UUID.class).optional().orElse(null);
    }

    private PolicyView view(UUID id) {
        record Head(UUID location, String basis) {}
        Head h = db.sql("select location_id, basis from tip_policy where id = ?").params(id)
                .query((rs, n) -> new Head(rs.getObject(1, UUID.class), rs.getString(2))).single();
        List<JobView> jobs = db.sql("""
                select p.job_id, j.name, p.points from tip_policy_job p join job j on j.id = p.job_id
                where p.policy_id = ? order by j.name, p.job_id""").params(id)
                .query((rs, n) -> new JobView(rs.getObject(1, UUID.class), rs.getString(2), rs.getInt(3))).list();
        return new PolicyView(id, h.location(), h.basis(), jobs);
    }

    private static Map<String, Object> fields(PolicyView v) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("basis", v.basis());
        m.put("jobs", v.jobs().stream().map(j -> Map.of("jobId", j.jobId().toString(), "points", j.points())).toList());
        return m;
    }

    private Instant now() {
        return db.sql("select now()").query(Timestamp.class).single().toInstant();
    }

    private static LocalDate date(@Nullable String raw) {
        if (raw == null) {
            throw AdminDenied.badRequest();
        }
        try {
            return LocalDate.parse(raw);
        } catch (DateTimeParseException e) {
            throw AdminDenied.badRequest();
        }
    }
}
