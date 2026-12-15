package com.squaretoast.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Base64;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * Slice B9: a POS PIN is stored as an HMAC under a key derived per merchant from a server secret. A 6-digit PIN has
 * only a million values, so the secret key, not the hash, is what stops an offline guess.
 */
class PinTest {

    private static final String KEY = Base64.getEncoder().encodeToString(new byte[32]);
    private static final String OTHER_KEY = Base64.getEncoder().encodeToString(new byte[] {
            1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32});

    @Test
    void pinHmacNeedsKeyAndDiffersByMerchant() {
        assertThatThrownBy(() -> new Pins("", "k1", true)).as("production refuses to start without a key")
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new Pins(Base64.getEncoder().encodeToString(new byte[16]), "k1", false))
                .as("the key is 32 bytes").isInstanceOf(IllegalStateException.class);
        Pins none = new Pins("", "k1", false);
        assertThat(none.available()).isFalse();
        assertThatThrownBy(() -> none.hmac(UUID.randomUUID(), "123456")).isInstanceOf(Pins.Unavailable.class);

        Pins pins = new Pins(KEY, "k1", false);
        UUID m1 = UUID.randomUUID();
        UUID m2 = UUID.randomUUID();
        assertThat(pins.keyId()).isEqualTo("k1");
        assertThat(pins.hmac(m1, "123456")).hasSize(32).isEqualTo(pins.hmac(m1, "123456"));
        assertThat(pins.hmac(m1, "123456")).as("per-merchant key").isNotEqualTo(pins.hmac(m2, "123456"));
        assertThat(pins.hmac(m1, "123456")).isNotEqualTo(pins.hmac(m1, "123457"));
        assertThat(new Pins(OTHER_KEY, "k2", false).hmac(m1, "123456")).as("the server secret matters")
                .isNotEqualTo(pins.hmac(m1, "123456"));
    }

    @Test
    void generatedPinIsSixDigits() {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 1000; i++) {
            String pin = Pins.generate();
            assertThat(pin).matches("[0-9]{6}");
            seen.add(pin);
        }
        assertThat(seen).as("random, not a counter or a constant").hasSizeGreaterThan(990);
    }
}
