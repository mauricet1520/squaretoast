package com.squaretoast.admin;

import java.util.Locale;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Slice B1/B1b: one lock and one failure count for every way of proving who you are: a wrong password and a wrong
 * code count the same, and only a full login (password and code) resets the count. Call inside a transaction.
 */
@Component
class LoginGuard {

    /** Per account and address. */
    static final int MAX_EMAIL_FAILURES = 5;
    /** Per account, all addresses together. */
    static final int MAX_EMAIL_FAILURES_ALL = 100;
    static final int MAX_IP_FAILURES = 50;
    /** Wrong codes per account, all addresses together, not cleared by a good login. */
    static final int MAX_CODE_FAILURES_ALL = 10;
    static final int WINDOW_SECONDS = 15 * 60;

    private record Counts(long here, long everywhere) {}

    private final JdbcClient db;

    LoginGuard(JdbcClient db) {
        this.db = db;
    }

    static String key(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * One check per email at a time, so parallel guesses cannot slip past the failure count. A second one is turned
     * away at once rather than holding a pooled connection while it waits. Released when the transaction ends.
     */
    boolean tryLock(String key) {
        return db.sql("select pg_try_advisory_xact_lock(hashtext(?))").params(key).query(Boolean.class).single();
    }

    /** Seconds to wait, or 0 if this account may be tried from this address now. */
    int retryAfter(String key, String ip) {
        // Failures since the account's last good login: from this address (a guesser locks out only itself), and
        // from everywhere (an overall cap against guessing spread over many addresses).
        Counts c = db.sql("""
                select count(*) filter (where ip = ?) as here, count(*) as everywhere from admin_login_attempt
                where email_lower = ? and not ok and at > greatest(now() - make_interval(secs => ?),
                      coalesce((select max(at) from admin_login_attempt where email_lower = ? and ok), '-infinity'))""")
                .params(ip, key, WINDOW_SECONDS, key)
                .query((rs, n) -> new Counts(rs.getLong("here"), rs.getLong("everywhere"))).single();
        long ipFailures = db.sql("""
                select count(*) from admin_login_attempt where ip = ? and not ok and at > now() - make_interval(secs => ?)""")
                .params(ip, WINDOW_SECONDS).query(Long.class).single();
        // Code guesses by someone who already has the password, spread over many addresses: a tight account-wide
        // cap that a good login does not clear (else the owner's own logins would hand the guesser fresh tries).
        long codeFailures = db.sql("""
                select count(*) from admin_login_attempt
                where email_lower = ? and factor = 'code' and not ok and at > now() - make_interval(secs => ?)""")
                .params(key, WINDOW_SECONDS).query(Long.class).single();
        boolean limited = c.here() >= MAX_EMAIL_FAILURES || c.everywhere() >= MAX_EMAIL_FAILURES_ALL
                || ipFailures >= MAX_IP_FAILURES || codeFailures >= MAX_CODE_FAILURES_ALL;
        return limited ? WINDOW_SECONDS : 0;
    }

    void failed(String key, String ip) {
        db.sql("insert into admin_login_attempt(email_lower, ip, ok) values (?, ?, false)").params(key, ip).update();
    }

    /** A wrong second factor (TOTP or recovery code). */
    void codeFailed(String key, String ip) {
        db.sql("insert into admin_login_attempt(email_lower, ip, ok, factor) values (?, ?, false, 'code')").params(key, ip).update();
    }

    /** A full login: password and second factor both passed. */
    void succeeded(String key, String ip) {
        db.sql("insert into admin_login_attempt(email_lower, ip, ok) values (?, ?, true)").params(key, ip).update();
    }
}
