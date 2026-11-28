package com.squaretoast.admin;

import java.io.PrintStream;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/**
 * Slice B1c: the one-off command that makes a merchant's first owner link. Run once, without the web server:
 * <pre>java -jar backend.jar --squaretoast.bootstrap.owner-email=pat@example.com --squaretoast.bootstrap.merchant=UUID</pre>
 * The link goes to stdout exactly once and never through the logger, so it is not kept in log files.
 */
@Component
class OwnerBootstrap implements ApplicationRunner {

    static final String EMAIL_ARG = "squaretoast.bootstrap.owner-email";

    private final OwnerInvites invites;
    private final String email;
    private final String merchant;

    OwnerBootstrap(OwnerInvites invites, @Value("${" + EMAIL_ARG + ":}") String email,
                   @Value("${squaretoast.bootstrap.merchant:}") String merchant) {
        this.invites = invites;
        this.email = email;
        this.merchant = merchant;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (email.isBlank()) {
            return;
        }
        @SuppressWarnings("SystemOut") // on purpose: the operator copies the link from the terminal, not from a log
        PrintStream out = System.out;
        run(UUID.fromString(merchant), email, out);
    }

    void run(UUID merchantId, String ownerEmail, PrintStream out) {
        out.println(invites.inviteOwner(merchantId, ownerEmail).link());
        out.flush();
    }
}
