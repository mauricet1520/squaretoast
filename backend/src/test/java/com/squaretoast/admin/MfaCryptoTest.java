package com.squaretoast.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Base64;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Slice B1b: TOTP secrets are sealed with AES-256-GCM, bound to their owner by associated data. */
class MfaCryptoTest {

    private static final String KEY = Base64.getEncoder().encodeToString(new byte[32]);
    private final MfaCrypto crypto = new MfaCrypto(KEY, "k1", false);

    @Test
    void roundTripsAndUsesAFreshNonce() {
        UUID user = UUID.randomUUID();
        byte[] secret = Totp.newSecret();
        byte[] a = crypto.seal(secret, MfaCrypto.forUser(user));
        byte[] b = crypto.seal(secret, MfaCrypto.forUser(user));

        assertThat(a).isNotEqualTo(b);
        assertThat(crypto.open(a, MfaCrypto.forUser(user))).isEqualTo(secret);
        assertThat(crypto.keyId()).isEqualTo("k1");
    }

    @Test
    void tamperedCiphertextIsRejected() {
        UUID user = UUID.randomUUID();
        byte[] sealed = crypto.seal(Totp.newSecret(), MfaCrypto.forUser(user));
        sealed[sealed.length - 1] ^= 1;

        assertThatThrownBy(() -> crypto.open(sealed, MfaCrypto.forUser(user))).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void ciphertextMovedToAnotherUserIsRejected() {
        byte[] sealed = crypto.seal(Totp.newSecret(), MfaCrypto.forUser(UUID.randomUUID()));

        assertThatThrownBy(() -> crypto.open(sealed, MfaCrypto.forUser(UUID.randomUUID())))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void withoutAKeyItIsUnavailableAndRequiredKeyStopsStartup() {
        MfaCrypto none = new MfaCrypto("", "k1", false);
        assertThat(none.available()).isFalse();
        assertThatThrownBy(() -> none.seal(new byte[20], MfaCrypto.forUser(UUID.randomUUID())))
                .isInstanceOf(MfaCrypto.Unavailable.class);

        assertThatThrownBy(() -> new MfaCrypto("", "k1", true)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new MfaCrypto(Base64.getEncoder().encodeToString(new byte[16]), "k1", false))
                .as("AES-256 only").isInstanceOf(IllegalStateException.class);
    }
}
